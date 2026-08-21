package com.arflix.tv.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.arflix.tv.domain.model.PreshowItem
import com.arflix.tv.domain.model.PreshowOutcome
import com.arflix.tv.util.AppLogger
import com.arflix.tv.util.settingsDataStore
import com.google.gson.Gson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

data class PreshowTrailerFeedback(
    val tmdbId: Int = 0,
    val title: String = "",
    val genreIds: List<Int> = emptyList(),
    val timesShown: Int = 0,
    val timesWatched: Int = 0,
    val timesSkipped: Int = 0,
    val lastShownAtMs: Long = 0L,
    val sumWatchFraction: Double = 0.0
)

data class PreshowGenreStat(
    val shown: Int = 0,
    val watched: Int = 0
)

data class PreshowIntroStat(
    val timesShown: Int = 0,
    val lastShownAtMs: Long = 0L
)

data class PreshowState(
    val trailerFeedback: Map<String, PreshowTrailerFeedback> = emptyMap(),
    val genreStats: Map<String, PreshowGenreStat> = emptyMap(),
    val introStats: Map<String, PreshowIntroStat> = emptyMap(),
    val moviePreshowHistory: Map<String, Long> = emptyMap(),
    val lastSavedAt: Long = 0L
)

@Singleton
class PreshowFeedbackStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profileManager: ProfileManager,
    private val invalidationBus: CloudSyncInvalidationBus,
    private val authRepository: AuthRepository
) {
    private val gson = Gson()

    suspend fun getState(): PreshowState {
        return try {
            val prefs = context.settingsDataStore.data.first()
            val json = prefs[stateKey()] ?: return PreshowState()
            stateFromJson(json) ?: PreshowState()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.recordException(
                throwable = e,
                context = mapOf(
                    "error_area" to "PreshowFeedbackStore",
                    "phase" to "get_state"
                )
            )
            PreshowState()
        }
    }

    suspend fun recordTrailerResult(item: PreshowItem, outcome: PreshowOutcome, watchFraction: Double) {
        val tmdbId = item.tmdbId ?: return
        updateState { applyTrailerResult(it, tmdbId, item.title, item.genreIds, outcome, watchFraction, System.currentTimeMillis()) }
    }

    suspend fun recordIntroShown(introId: String) {
        if (introId.isBlank()) return
        updateState { applyIntroShown(it, introId, System.currentTimeMillis()) }
    }

    suspend fun recordMoviePreshow(movieTmdbId: Int) {
        updateState { applyMoviePreshow(it, movieTmdbId, System.currentTimeMillis()) }
    }

    suspend fun saveState(state: PreshowState) {
        writeState(state)
    }

    fun stateToJson(state: PreshowState): String = Companion.stateToJson(state)

    fun stateFromJson(json: String): PreshowState? = Companion.stateFromJson(json)

    suspend fun pushToCloud(): Result<Unit> {
        return runCatching {
            val state = getState()
            val itemsJson = "[${gson.toJson(mapOf(
                "scope" to SYNC_SCOPE,
                "profile_id" to profileManager.getProfileIdSync(),
                "entity_key" to ENTITY_KEY,
                "payload" to gson.toJsonTree(state),
                "deleted" to false
            ))}]"
            authRepository.pushAccountSyncItems(itemsJson).getOrThrow()
        }.map { Unit }
    }

    suspend fun pullFromCloud(): Result<Boolean> {
        return runCatching {
            val response = authRepository.pullAccountSyncItems(
                scope = SYNC_SCOPE,
                profileId = profileManager.getProfileIdSync()
            ).getOrThrow()
            val applied = RemoteSyncPayloadParser.extractStatePayload(response, ENTITY_KEY)?.let { payload ->
                val remote = stateFromJson(payload) ?: return@let false
                val local = getState()
                if (remote.lastSavedAt > local.lastSavedAt) {
                    saveState(remote)
                    true
                } else {
                    false
                }
            } ?: false
            applied
        }
    }

    private suspend fun updateState(transform: (PreshowState) -> PreshowState) {
        try {
            val updated = transform(getState())
            writeState(updated)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.recordException(
                throwable = e,
                context = mapOf(
                    "error_area" to "PreshowFeedbackStore",
                    "phase" to "update_state"
                )
            )
        }
    }

    private suspend fun writeState(state: PreshowState) {
        val stamped = state.copy(lastSavedAt = System.currentTimeMillis())
        context.settingsDataStore.edit { prefs ->
            prefs[stateKey()] = gson.toJson(stamped)
        }
        invalidationBus.markDirty(
            CloudSyncScope.PRESHOW,
            profileManager.getProfileIdSync(),
            "preshow feedback update"
        )
    }

    private fun stateKey() = profileManager.profileStringKey(STATE_KEY_NAME)

    companion object {
        const val STATE_KEY_NAME = "preshow_state_v1"
        const val SYNC_SCOPE = "preshow"
        const val ENTITY_KEY = "state_v1"
        const val MAX_TRAILER_ENTRIES = 400
        const val MOVIE_HISTORY_TTL_MS = 30L * 24 * 60 * 60 * 1000
        const val PARTIAL_WATCH_THRESHOLD = 0.75

        private val gson = Gson()

        fun stateToJson(state: PreshowState): String = gson.toJson(state)

        fun stateFromJson(json: String): PreshowState? = try {
            gson.fromJson(json, PreshowState::class.java)
        } catch (_: Exception) {
            null
        }

        fun applyTrailerResult(
            state: PreshowState,
            tmdbId: Int,
            title: String,
            genreIds: List<Int>,
            outcome: PreshowOutcome,
            watchFraction: Double,
            nowMs: Long
        ): PreshowState {
            val key = tmdbId.toString()
            val fraction = watchFraction.coerceIn(0.0, 1.0)
            val existing = state.trailerFeedback[key] ?: PreshowTrailerFeedback(
                tmdbId = tmdbId,
                title = title,
                genreIds = genreIds
            )
            val countedAsWatched = outcome == PreshowOutcome.WATCHED ||
                (outcome == PreshowOutcome.PARTIAL && fraction >= PARTIAL_WATCH_THRESHOLD)
            val updatedFeedback = existing.copy(
                title = title.ifBlank { existing.title },
                genreIds = genreIds.ifEmpty { existing.genreIds },
                timesShown = existing.timesShown + 1,
                timesWatched = existing.timesWatched + if (countedAsWatched) 1 else 0,
                timesSkipped = existing.timesSkipped + if (outcome == PreshowOutcome.SKIPPED) 1 else 0,
                lastShownAtMs = nowMs,
                sumWatchFraction = existing.sumWatchFraction + fraction
            )

            val updatedGenres = state.genreStats.toMutableMap()
            for (genreId in updatedFeedback.genreIds) {
                val gKey = genreId.toString()
                val stat = updatedGenres[gKey] ?: PreshowGenreStat()
                updatedGenres[gKey] = stat.copy(
                    shown = stat.shown + 1,
                    watched = stat.watched + if (countedAsWatched) 1 else 0
                )
            }

            return prune(
                state.copy(
                    trailerFeedback = state.trailerFeedback + (key to updatedFeedback),
                    genreStats = updatedGenres
                ),
                nowMs
            )
        }

        fun applyIntroShown(state: PreshowState, introId: String, nowMs: Long): PreshowState {
            val existing = state.introStats[introId] ?: PreshowIntroStat()
            return state.copy(
                introStats = state.introStats + (
                    introId to existing.copy(
                        timesShown = existing.timesShown + 1,
                        lastShownAtMs = nowMs
                    )
                    )
            )
        }

        fun applyMoviePreshow(state: PreshowState, movieTmdbId: Int, nowMs: Long): PreshowState {
            return prune(
                state.copy(
                    moviePreshowHistory = state.moviePreshowHistory +
                        (movieTmdbId.toString() to nowMs)
                ),
                nowMs
            )
        }

        fun prune(state: PreshowState, nowMs: Long): PreshowState {
            val prunedHistory = state.moviePreshowHistory.filterValues { shownAt ->
                nowMs - shownAt <= MOVIE_HISTORY_TTL_MS
            }
            val prunedTrailers = if (state.trailerFeedback.size <= MAX_TRAILER_ENTRIES) {
                state.trailerFeedback
            } else {
                state.trailerFeedback.entries
                    .sortedByDescending { it.value.lastShownAtMs }
                    .take(MAX_TRAILER_ENTRIES)
                    .associate { it.key to it.value }
            }
            return state.copy(
                trailerFeedback = prunedTrailers,
                moviePreshowHistory = prunedHistory
            )
        }
    }
}

internal object RemoteSyncPayloadParser {
    fun extractStatePayload(responseJson: String, entityKey: String): String? {
        return try {
            val array = com.google.gson.JsonParser.parseString(responseJson).asJsonArray
            for (element in array) {
                val obj = element.asJsonObject
                if (obj.get("entity_key")?.asString == entityKey &&
                    obj.has("payload") &&
                    !obj.get("payload").isJsonNull
                ) {
                    return obj.get("payload").toString()
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
