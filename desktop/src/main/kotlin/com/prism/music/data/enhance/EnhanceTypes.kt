package com.prism.music.data.enhance

import kotlinx.serialization.Serializable

/** Desktop stand-ins for Android's `EnhanceStore.kt` alignment word/part records used by `LyricsUnits.kt`. */
@Serializable
data class AlignedWord(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val parts: List<AlignedPart>? = null,
)

@Serializable
data class AlignedPart(val startMs: Long, val endMs: Long, val length: Int)
