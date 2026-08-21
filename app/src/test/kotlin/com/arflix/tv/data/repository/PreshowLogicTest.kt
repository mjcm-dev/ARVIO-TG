package com.arflix.tv.data.repository

import com.arflix.tv.domain.model.PreshowIntroDef
import com.arflix.tv.domain.model.PreshowItem
import com.arflix.tv.domain.model.PreshowItemKind
import com.arflix.tv.domain.model.PreshowOutcome
import com.arflix.tv.domain.model.PreshowRemoteConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PreshowScoringTest {

    private val now = 1_000_000_000_000L

    @Test
    fun `norm popularity is bounded between zero and one`() {
        assertTrue(PreshowScoring.normPopularity(0f) == 0.0)
        assertTrue(PreshowScoring.normPopularity(40f) == 0.5)
        val huge = PreshowScoring.normPopularity(100000f)
        assertTrue(huge > 0.99 && huge < 1.0)
    }

    @Test
    fun `genre affinity defaults to neutral prior for unknown genres`() {
        assertEquals(0.5, PreshowScoring.genreAffinity(listOf(28), emptyMap()), 1e-9)
        assertEquals(0.5, PreshowScoring.genreAffinity(emptyList(), emptyMap()), 1e-9)
    }

    @Test
    fun `genre affinity rewards watched genres and punishes skipped ones`() {
        val stats = mapOf(
            "28" to PreshowGenreStat(shown = 10, watched = 10),
            "35" to PreshowGenreStat(shown = 10, watched = 0)
        )
        val liked = PreshowScoring.genreAffinity(listOf(28), stats)
        val disliked = PreshowScoring.genreAffinity(listOf(35), stats)
        assertTrue(liked > 0.5)
        assertTrue(disliked < 0.5)
    }

    @Test
    fun `novelty penalizes recently shown trailers less than old ones`() {
        val never = PreshowScoring.novelty(null, now)
        val recent = PreshowScoring.novelty(now - 1000L, now)
        val old = PreshowScoring.novelty(now - PreshowScoring.RECENT_COOLDOWN_MS - 1000L, now)
        assertEquals(1.0, never, 1e-9)
        assertEquals(0.25, recent, 1e-9)
        assertEquals(0.6, old, 1e-9)
    }

    @Test
    fun `score combines weights additively`() {
        val score = PreshowScoring.score(
            popularity = 60f,
            genreIds = listOf(28),
            genreStats = mapOf("28" to PreshowGenreStat(shown = 2, watched = 2)),
            lastShownAtMs = null,
            nowMs = now
        )
        val expected = 0.4 * (60.0 / 100.0) + 0.4 * (3.0 / 4.0) + 0.2 * 1.0
        assertEquals(expected, score, 1e-9)
    }
}

class PreshowDiversitySelectionTest {

    private fun candidate(id: Int, score: Double, vararg genres: Int) = ScoredTrailerCandidate(
        tmdbId = id,
        title = "T$id",
        genreIds = genres.toList(),
        popularity = 0f,
        score = score,
        youtubeKey = "key$id"
    )

    @Test
    fun `selection avoids repeating the same primary genre when alternatives exist`() {
        val scored = listOf(
            candidate(1, 0.9, 28),
            candidate(2, 0.8, 28),
            candidate(3, 0.7, 35)
        )
        val selected = PreshowRecommender.selectWithDiversity(scored, 2)
        assertEquals(listOf(1, 3), selected.map { it.tmdbId })
    }

    @Test
    fun `selection falls back to deferred candidates when pool is exhausted`() {
        val scored = listOf(
            candidate(1, 0.9, 28),
            candidate(2, 0.8, 28),
            candidate(3, 0.7, 28)
        )
        val selected = PreshowRecommender.selectWithDiversity(scored, 2)
        assertEquals(listOf(1, 2), selected.map { it.tmdbId })
    }
}

class PreshowFeedbackStoreLogicTest {

    private val now = 1_700_000_000_000L

    private fun trailer(tmdbId: Int = 42, vararg genres: Int) = PreshowItem(
        kind = PreshowItemKind.TRAILER,
        title = "Trailer $tmdbId",
        tmdbId = tmdbId,
        youtubeKey = "k",
        videoUrl = "https://example.com/v.m3u8",
        genreIds = genres.toList()
    )

    @Test
    fun `watched outcome increments shown and watched counters`() {
        val updated = PreshowFeedbackStore.applyTrailerResult(
            PreshowState(), 42, "T", listOf(28), PreshowOutcome.WATCHED, 1.0, now
        )
        val feedback = updated.trailerFeedback["42"]!!
        assertEquals(1, feedback.timesShown)
        assertEquals(1, feedback.timesWatched)
        assertEquals(0, feedback.timesSkipped)
        assertEquals(1.0, feedback.sumWatchFraction, 1e-9)
    }

    @Test
    fun `skipped outcome increments skipped counter only`() {
        val updated = PreshowFeedbackStore.applyTrailerResult(
            PreshowState(), 42, "T", listOf(28), PreshowOutcome.SKIPPED, 0.05, now
        )
        val feedback = updated.trailerFeedback["42"]!!
        assertEquals(1, feedback.timesShown)
        assertEquals(0, feedback.timesWatched)
        assertEquals(1, feedback.timesSkipped)
    }

    @Test
    fun `partial outcome above threshold counts as watched`() {
        val highPartial = PreshowFeedbackStore.applyTrailerResult(
            PreshowState(), 42, "T", listOf(28), PreshowOutcome.PARTIAL, 0.9, now
        )
        val lowPartial = PreshowFeedbackStore.applyTrailerResult(
            PreshowState(), 43, "T", listOf(28), PreshowOutcome.PARTIAL, 0.2, now
        )
        assertEquals(1, highPartial.trailerFeedback["42"]!!.timesWatched)
        assertEquals(0, lowPartial.trailerFeedback["43"]!!.timesWatched)
    }

    @Test
    fun `genre stats accumulate per genre of the trailer`() {
        val updated = PreshowFeedbackStore.applyTrailerResult(
            PreshowState(), 42, "T", listOf(28, 12), PreshowOutcome.WATCHED, 1.0, now
        )
        assertEquals(PreshowGenreStat(shown = 1, watched = 1), updated.genreStats["28"])
        assertEquals(PreshowGenreStat(shown = 1, watched = 1), updated.genreStats["12"])
    }

    @Test
    fun `movie preshow history prunes entries older than ttl`() {
        val withOldEntry = PreshowState(
            moviePreshowHistory = mapOf(
                "1" to now - PreshowFeedbackStore.MOVIE_HISTORY_TTL_MS - 1,
                "2" to now
            )
        )
        val pruned = PreshowFeedbackStore.prune(withOldEntry, now)
        assertFalse(pruned.moviePreshowHistory.containsKey("1"))
        assertTrue(pruned.moviePreshowHistory.containsKey("2"))
    }

    @Test
    fun `trailer feedback is capped keeping most recent entries`() {
        var state = PreshowState()
        for (id in 1..(PreshowFeedbackStore.MAX_TRAILER_ENTRIES + 10)) {
            state = PreshowFeedbackStore.applyTrailerResult(
                state, id, "T$id", emptyList(), PreshowOutcome.WATCHED, 1.0, now + id
            )
        }
        assertEquals(PreshowFeedbackStore.MAX_TRAILER_ENTRIES, state.trailerFeedback.size)
        assertNotNull(state.trailerFeedback[(PreshowFeedbackStore.MAX_TRAILER_ENTRIES + 10).toString()])
        assertNull(state.trailerFeedback["1"])
    }

    @Test
    fun `state json round trip preserves data`() {
        val state = PreshowFeedbackStore.applyTrailerResult(
            PreshowState(), 7, "Seven", listOf(28), PreshowOutcome.WATCHED, 0.8, now
        )
        val json = PreshowFeedbackStore.stateToJson(state)
        val restored = PreshowFeedbackStore.stateFromJson(json)
        assertNotNull(restored)
        assertEquals(state, restored)
    }
}

class PreshowConfigParsingTest {

    @Test
    fun `parse config applies tolerant defaults`() {
        val config = PreshowConfigRepository.parseConfig("""{"version": 2}""")
        assertNotNull(config)
        assertEquals(2, config!!.version)
        assertTrue(config.enabled)
        assertEquals(2, config.defaultTrailerCount)
        assertTrue(config.intros.isEmpty())
    }

    @Test
    fun `parse config reads intros and clamps counts`() {
        val json = """
            {
              "version": 1,
              "enabled": false,
              "defaultTrailerCount": 9,
              "intros": [
                {"id": "a", "title": "A", "url": "https://x/a.mp4", "weight": 2.0},
                {"id": "", "title": "NoUrl", "url": ""},
                {"title": "Missing id", "url": "https://x/b.mp4"}
              ]
            }
        """.trimIndent()
        val config = PreshowConfigRepository.parseConfig(json)!!
        assertFalse(config.enabled)
        assertEquals(3, config.defaultTrailerCount)
        assertEquals(2, config.intros.size)
        assertEquals("a", config.intros[0].id)
        assertEquals(2.0, config.intros[0].weight, 1e-9)
        assertEquals("intro-2", config.intros[1].id)
    }

    @Test
    fun `parse config returns null on invalid json`() {
        assertNull(PreshowConfigRepository.parseConfig("not-json{"))
    }

    @Test
    fun `pick intro avoids repeating the last used intro when alternatives exist`() {
        val config = PreshowRemoteConfig(
            intros = listOf(
                PreshowIntroDef(id = "one", url = "https://x/1.mp4"),
                PreshowIntroDef(id = "two", url = "https://x/2.mp4")
            )
        )
        val picked = PreshowConfigRepository.pickIntro(config, "one", Random(1))
        assertEquals("two", picked!!.id)
    }

    @Test
    fun `pick intro falls back to full pool when exclusion empties it`() {
        val config = PreshowRemoteConfig(intros = listOf(PreshowIntroDef(id = "only", url = "https://x/1.mp4")))
        val picked = PreshowConfigRepository.pickIntro(config, "only", Random(1))
        assertEquals("only", picked!!.id)
    }

    @Test
    fun `pick intro returns null without intros`() {
        assertNull(PreshowConfigRepository.pickIntro(PreshowRemoteConfig(), null))
    }
}
