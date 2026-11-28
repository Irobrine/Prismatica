package com.prism.music.data

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song

/**
 * The music videos lists show as their song: video id → the song it's of, kept on this phone by "Update music videos"
 * (Settings → Downloads & storage → Music videos).
 *
 * Only that walk writes here. A song found while a row rests on screen or while a video plays gets the tap ready but
 * never changes a list by itself, so covers don't change under a scrolling finger; pressing "Update music videos" is
 * what puts them in the songs' place. Read in a composable, a pair that lands shows at once.
 */
class VideoListSongs(context: Context) {
    private val prefs = context.getSharedPreferences("video_list_songs", Context.MODE_PRIVATE)

    /** Compose state: the rows on screen change the moment an update lands. */
    private val songs = mutableStateMapOf<String, Song>().apply { putAll(read()) }

    /** Keeps a lookup's pair from landing beside another; a walk is one at a time, a removal never. */
    private val lock = Any()

    init { shared = this }

    /** The song video [videoId]'s lists show, if an update showed one. */
    fun of(videoId: String): Song? = songs[videoId]

    /** How many music videos lists show as their song now. */
    fun count(): Int = songs.size

    /** The pairs as they are now (video id → its song), for the downloads' own lookups. */
    fun pairs(): Map<String, Song> = songs.toMap()

    /** Lists show [song] in music video [videoId]'s place from now on, and after a restart. */
    fun put(videoId: String, song: Song) {
        val json = runCatching { InnerTube.json.encodeToString(Song.serializer(), song) }.getOrNull() ?: return
        synchronized(lock) {
            prefs.edit().putString(videoId, json).apply()
            songs[videoId] = song
        }
    }

    /** Puts every video back to showing as itself (the walk's pairs go; the videos' matches are kept elsewhere). */
    fun clear() = synchronized(lock) {
        prefs.edit().clear().apply()
        songs.clear()
    }

    private fun read(): Map<String, Song> = prefs.all.mapNotNull { (id, value) ->
        (value as? String)?.let { json ->
            runCatching { InnerTube.json.decodeFromString(Song.serializer(), json) }.getOrNull()?.let { id to it }
        }
    }.toMap()

    companion object {
        /** The phone's list songs, for what draws a row without the app's container at hand. */
        @Volatile var shared: VideoListSongs? = null
            internal set
    }
}
