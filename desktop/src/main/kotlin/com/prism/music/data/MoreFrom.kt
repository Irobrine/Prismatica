package com.prism.music.data

/** Desktop stand-in for `MoreFrom` enum referenced by `Settings.kt`. */
enum class MoreFrom(val artist: Boolean) {
    ARTIST(true), ALBUM(false);

    companion object {
        const val DEFAULT_COUNT = 3
        val COUNT_RANGE = 1..25
        fun clamp(count: Int): Int = count.coerceIn(COUNT_RANGE)
    }
}
