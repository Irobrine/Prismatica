package com.prism.music.data.dedup

/** Desktop stand-in for `DedupScope` referenced by `Settings.kt`. */
enum class DedupScope(val setting: String) {
    ALL("all"),
    LIKED("liked"),
    DOWNLOADS("downloads"),
    LOCAL("local"),
    PLAYLISTS("playlists"),
}
