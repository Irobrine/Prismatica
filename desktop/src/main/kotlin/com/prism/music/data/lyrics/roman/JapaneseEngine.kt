package com.prism.music.data.lyrics.roman

import com.prism.music.data.ModelStore

/** Desktop stand-in for Android's `JapaneseEngine` setting enum (`Settings.kt`, `PlayerLyrics.kt`). */
enum class JapaneseEngine(val model: ModelStore.Model) {
    IPADIC(ModelStore.Model.JAPANESE),
    SUDACHI(ModelStore.Model.SUDACHI),
}
