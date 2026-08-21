package com.arflix.tv.data.repository

import com.arflix.tv.data.api.InAppYouTubeExtractor
import com.arflix.tv.data.api.TmdbApi
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.domain.model.PreshowItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

internal object PreshowScoring {
    const val RECENT_COOLDOWN_MS = 14L * 24 * 60 * 60 * 1000
    const val WEIGHT_POPULARITY = 0.4
    const val WEIGHT_GENRE_AFFINITY = 0.4
    const val WEIGHT_NOVELTY = 0.2

    fun normPopularity(popularity: Float): Double {
        val p = popularity.coerceAtLeast(0f).toDouble()
        return p / (p + 40.0)
    }

    fun genreAffinity(genreIds: List<Int>, genreStats: Map<String, PreshowGenreStat>): Double {
        if (genreIds.isEmpty()) return 0.5
        return genreIds.map { id ->
            val stat = genreStats[id.toString()] ?: return@map 0.5
            (stat.watched + 1.0) / (stat.shown + 2.0)
        }.average()
    }

    fun novelty(lastShownAtMs: Long?, nowMs: Long): Double {
        if (lastShownAtMs == null || lastShownAtMs <= 0L) return 1.0
        return if (nowMs - lastShownAtMs < RECENT_COOLDOWN_MS) 0.25 else 0.6
    }

    fun score(
        popularity: Float,
        genreIds: List<Int>,
        genreStats: Map<String, PreshowGenreStat>,
        lastShownAtMs: Long?,
        nowMs: Long
    ): Double {
        return WEIGHT_POPULARITY * normPopularity(popularity) +
            WEIGHT_GENRE_AFFINITY * genreAffinity(genreIds, genreStats) +
            WEIGHT_NOVELTY * novelty(lastShownAtMs, nowMs)
    }
}

internal data class ScoredTrailerCandidate(
    val tmdbId: Int,
    val title: String,
    val genreIds: List<Int>,
    val popularity: Float,
    val score: Double,
    val youtubeKey: String?
)

@Singleton
class PreshowRecommender @Inject constructor(
    private val tmdbApi: TmdbApi,
    private val mediaRepository: MediaRepository,
    private val youTubeExtractor: InAppYouTubeExtractor,
    private val feedbackStore: PreshowFeedbackStore,
    private val traktRepository: TraktRepository
) {
    private val apiKey = com.arflix.tv.util.Constants.TMDB_API_KEY
    private val trailerKeyCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String?>>()

    suspend fun recommend(movieTmdbId: Int, count: Int): List<PreshowItem> {
        if (count <= 0) return emptyList()
        return withContext(Dispatchers.IO) {
            val state = feedbackStore.getState()
            val now = System.currentTimeMillis()
            val watched = try {
                traktRepository.getWatchedMoviesFromCache()
            } catch (_: Exception) {
                emptySet<Int>()
            }

            val candidates = fetchCandidates(movieTmdbId)
                .filter { it.id != movieTmdbId && it.id > 0 }
                .filter { it.mediaType == null || it.mediaType == "movie" }
                .filter { !watched.contains(it.id) }
                .distinctBy { it.id }
            if (candidates.isEmpty()) return@withContext emptyList()

            val scored = candidates.map { item ->
                val feedback = state.trailerFeedback[item.id.toString()]
                ScoredTrailerCandidate(
                    tmdbId = item.id,
                    title = item.title.orEmpty().ifBlank { item.name.orEmpty() },
                    genreIds = item.genreIds,
                    popularity = item.popularity,
                    score = PreshowScoring.score(item.popularity, item.genreIds, state.genreStats, feedback?.lastShownAtMs, now),
                    youtubeKey = null
                )
            }.sortedByDescending { it.score }

            val selected = selectWithDiversity(scored, count * RESOLVE_POOL_MULTIPLIER)
            if (selected.isEmpty()) return@withContext emptyList()

            val withKeys = resolveTrailerKeys(selected)
            if (withKeys.isEmpty()) return@withContext emptyList()

            resolvePlaybackSources(withKeys, count)
        }
    }

    internal fun selectWithDiversity(scored: List<ScoredTrailerCandidate>, count: Int): List<ScoredTrailerCandidate> =
        Companion.selectWithDiversity(scored, count)

    private suspend fun fetchCandidates(movieTmdbId: Int): List<com.arflix.tv.data.api.TmdbMediaItem> {
        return coroutineScope {
            val recommendations = async { runCatching { tmdbApi.getRecommendations("movie", movieTmdbId, apiKey) }.getOrNull() }
            val similar = async { runCatching { tmdbApi.getSimilar("movie", movieTmdbId, apiKey) }.getOrNull() }
            (recommendations.await()?.results ?: emptyList()) +
                (similar.await()?.results ?: emptyList())
        }
    }

    private suspend fun resolveTrailerKeys(candidates: List<ScoredTrailerCandidate>): List<ScoredTrailerCandidate> {
        val semaphore = Semaphore(KEY_FETCH_CONCURRENCY)
        return coroutineScope {
            candidates.map { candidate ->
                async {
                    val key = cachedTrailerKey(candidate.tmdbId) {
                        semaphore.withPermit {
                            mediaRepository.getTrailerKey(MediaType.MOVIE, candidate.tmdbId)
                        }
                    }
                    if (key.isNullOrBlank()) null else candidate.copy(youtubeKey = key)
                }
            }.mapNotNull { it.await() }
        }
    }

    private suspend fun cachedTrailerKey(tmdbId: Int, fetch: suspend () -> String?): String? {
        val cacheKey = tmdbId.toString()
        val now = System.currentTimeMillis()
        trailerKeyCache[cacheKey]?.let { (at, key) ->
            if (now - at < KEY_CACHE_TTL_MS) return key
            trailerKeyCache.remove(cacheKey)
        }
        val key = try {
            fetch()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (trailerKeyCache.size > KEY_CACHE_MAX_ENTRIES) {
            val oldest = trailerKeyCache.entries.minByOrNull { it.value.first }
            oldest?.let { trailerKeyCache.remove(it.key) }
        }
        trailerKeyCache[cacheKey] = now to key
        return key
    }

    private suspend fun resolvePlaybackSources(candidates: List<ScoredTrailerCandidate>, count: Int): List<PreshowItem> {
        val semaphore = Semaphore(EXTRACT_CONCURRENCY)
        val limit = min(candidates.size, count + EXTRACT_SPARES)
        val items = coroutineScope {
            candidates.take(limit).map { candidate ->
                async {
                    semaphore.withPermit {
                        try {
                            val source = youTubeExtractor.extractPlaybackSource(
                                "https://www.youtube.com/watch?v=${candidate.youtubeKey}"
                            ) ?: return@async null
                            PreshowItem(
                                kind = com.arflix.tv.domain.model.PreshowItemKind.TRAILER,
                                title = candidate.title,
                                tmdbId = candidate.tmdbId,
                                youtubeKey = candidate.youtubeKey,
                                videoUrl = source.videoUrl,
                                audioUrl = source.audioUrl,
                                genreIds = candidate.genreIds
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            }.mapNotNull { it.await() }
        }
        return items.take(count)
    }

    companion object {
        const val KEY_FETCH_CONCURRENCY = 4
        const val EXTRACT_CONCURRENCY = 3
        const val EXTRACT_SPARES = 2
        const val RESOLVE_POOL_MULTIPLIER = 3
        const val KEY_CACHE_TTL_MS = 30L * 24 * 60 * 60 * 1000
        const val KEY_CACHE_MAX_ENTRIES = 200

        internal fun selectWithDiversity(scored: List<ScoredTrailerCandidate>, count: Int): List<ScoredTrailerCandidate> {
            if (scored.size <= count) return scored
            val selected = mutableListOf<ScoredTrailerCandidate>()
            val deferred = mutableListOf<ScoredTrailerCandidate>()
            val usedPrimaryGenres = mutableSetOf<Int>()
            for (candidate in scored) {
                if (selected.size >= count) break
                val primaryGenre = candidate.genreIds.firstOrNull()
                if (primaryGenre != null && usedPrimaryGenres.contains(primaryGenre)) {
                    deferred.add(candidate)
                } else {
                    primaryGenre?.let { usedPrimaryGenres.add(it) }
                    selected.add(candidate)
                }
            }
            for (candidate in deferred) {
                if (selected.size >= count) break
                selected.add(candidate)
            }
            return selected.take(count)
        }
    }
}
