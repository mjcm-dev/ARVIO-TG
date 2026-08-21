package com.arflix.tv.domain.model

enum class PreshowItemKind { INTRO, TRAILER }

enum class PreshowOutcome { WATCHED, SKIPPED, PARTIAL }

data class PreshowItem(
    val kind: PreshowItemKind,
    val title: String,
    val tmdbId: Int? = null,
    val youtubeKey: String? = null,
    val videoUrl: String? = null,
    val audioUrl: String? = null,
    val genreIds: List<Int> = emptyList(),
    val durationHintMs: Long? = null
)

data class PreshowQueue(
    val items: List<PreshowItem>,
    val movieTmdbId: Int,
    val builtAtMs: Long = System.currentTimeMillis()
)

data class PreshowIntroDef(
    val id: String = "",
    val title: String = "",
    val url: String = "",
    val weight: Double = 1.0
)

data class PreshowRemoteConfig(
    val version: Int = 1,
    val enabled: Boolean = true,
    val defaultTrailerCount: Int = 2,
    val intros: List<PreshowIntroDef> = emptyList()
)

data class PreshowUserSettings(
    val enabled: Boolean = true,
    val introEnabled: Boolean = true,
    val trailerCount: Int = 0
)
