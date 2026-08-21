package com.arflix.tv.player.preshow

import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.CloudSyncRepository
import com.arflix.tv.data.repository.PreshowConfigRepository
import com.arflix.tv.data.repository.PreshowFeedbackStore
import com.arflix.tv.data.repository.PreshowRecommender
import com.arflix.tv.domain.model.PreshowItem
import com.arflix.tv.domain.model.PreshowItemKind
import com.arflix.tv.domain.model.PreshowOutcome
import com.arflix.tv.domain.model.PreshowQueue
import com.arflix.tv.util.AppLogger
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds and drives the PreShow queue for movies: N trailers first, then the
 * cinema intro (only when the remote config defines one). Every gate from the
 * spec lives here so the player only has to ask "is there a queue?".
 */
@Singleton
class PreshowController @Inject constructor(
    private val configRepository: PreshowConfigRepository,
    private val recommender: PreshowRecommender,
    private val feedbackStore: PreshowFeedbackStore,
    private val cloudSyncRepository: CloudSyncRepository
) {

    /**
     * Returns a queue to play before the movie, or null when PreShow must be
     * skipped entirely (wrong media type, already watched, resuming, disabled
     * by user/remote, cooldown active, or nothing could be resolved).
     */
    suspend fun tryBuild(
        mediaType: MediaType,
        movieTmdbId: Int,
        startPositionMs: Long,
        isWatched: Boolean
    ): PreshowQueue? {
        if (mediaType != MediaType.MOVIE) return null
        if (movieTmdbId <= 0) return null
        if (startPositionMs > START_POSITION_MAX_MS) return null
        if (isWatched) return null

        val settings = try {
            cloudSyncRepository.readPreshowSettings()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (!settings.enabled) return null

        val remote = withTimeoutOrNull(CONFIG_TIMEOUT_MS) { configRepository.getConfig() }
            ?: return null
        if (!remote.enabled) return null

        val state = feedbackStore.getState()
        val now = System.currentTimeMillis()
        val lastShown = state.moviePreshowHistory[movieTmdbId.toString()]
        if (lastShown != null && now - lastShown < MOVIE_COOLDOWN_MS) return null

        val trailerCount = if (settings.trailerCount > 0) {
            settings.trailerCount
        } else {
            remote.defaultTrailerCount.coerceAtLeast(0)
        }

        val trailers = if (trailerCount > 0) {
            withTimeoutOrNull(TRAILER_BUILD_TIMEOUT_MS) {
                recommender.recommend(movieTmdbId, trailerCount)
            }.orEmpty()
        } else {
            emptyList()
        }

        val intro = if (settings.introEnabled) {
            val lastUsedIntroId = state.introStats.entries
                .maxByOrNull { it.value.lastShownAtMs }
                ?.key
            configRepository.pickIntro(remote, lastUsedIntroId)
        } else {
            null
        }

        val items = buildList {
            addAll(trailers.filter { !it.videoUrl.isNullOrBlank() })
            intro?.let {
                add(
                    PreshowItem(
                        kind = PreshowItemKind.INTRO,
                        title = it.title.ifBlank { "PreShow" },
                        videoUrl = it.url
                    )
                )
            }
        }
        if (items.isEmpty()) return null

        runCatching { feedbackStore.recordMoviePreshow(movieTmdbId) }
        AppLogger.breadcrumb(
            tag = TAG,
            message = "queue_built trailers=${trailers.size} intro=${intro != null} movie=$movieTmdbId"
        )
        return PreshowQueue(items = items, movieTmdbId = movieTmdbId)
    }

    /**
     * Records the outcome of the item at [index] and returns the next index to
     * play, or -1 when the queue is exhausted. Pure bookkeeping — the caller
     * updates playback state.
     */
    suspend fun advance(
        queue: PreshowQueue,
        index: Int,
        outcome: PreshowOutcome,
        watchFraction: Double
    ): Int {
        val item = queue.items.getOrNull(index) ?: return -1
        runCatching {
            when (item.kind) {
                PreshowItemKind.TRAILER ->
                    feedbackStore.recordTrailerResult(item, outcome, watchFraction)
                PreshowItemKind.INTRO -> if (outcome != PreshowOutcome.SKIPPED) {
                    feedbackStore.recordIntroShown(item.title.ifBlank { "intro" })
                }
            }
        }
        val next = index + 1
        return if (next < queue.items.size) next else -1
    }

    /** Records SKIPPED for every remaining item (Skip All / session teardown). */
    suspend fun skipRemaining(queue: PreshowQueue, fromIndex: Int) {
        for (i in fromIndex until queue.items.size) {
            val item = queue.items[i] ?: continue
            runCatching {
                when (item.kind) {
                    PreshowItemKind.TRAILER ->
                        feedbackStore.recordTrailerResult(item, PreshowOutcome.SKIPPED, 0.0)
                    PreshowItemKind.INTRO -> {}
                }
            }
        }
    }

    companion object {
        private const val TAG = "Preshow"
        const val START_POSITION_MAX_MS = 30_000L
        const val MOVIE_COOLDOWN_MS = 12L * 60 * 60 * 1000
        const val CONFIG_TIMEOUT_MS = 6_000L
        const val TRAILER_BUILD_TIMEOUT_MS = 20_000L
    }
}
