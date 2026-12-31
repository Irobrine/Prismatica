package desktop.player

import com.prism.music.data.model.Song

/**
 * Routes a song the player fell back to its music video's sound for (#93) to that video: the opener is handed
 * `song.copy(id = video)` so the stream resolver looks the video's stream up, while the queue keeps showing the song
 * itself (lyrics, likes, history). [soundFrom] is the live map (`AppContainer.soundFrom` / desktop SoundFrom.playbackMap).
 * Wraps the whole opener chain (outer) or just a direct [StreamTrackOpener]; `forget` routes the same way.
 */
class SoundFromOpener(
    private val inner: TrackOpener,
    private val soundFrom: () -> Map<String, String>,
) : TrackOpener {
    private fun videoOf(song: Song): String? =
        runCatching { soundFrom()[song.id] }.getOrNull()?.takeIf { it.isNotBlank() && it != song.id }

    private fun routed(song: Song): Song = videoOf(song)?.let { song.copy(id = it) } ?: song

    override fun open(song: Song, startMs: Long, key: Long): Track = inner.open(routed(song), startMs, key)

    override fun forget(song: Song, refused: Boolean, unavailable: Boolean) =
        inner.forget(routed(song), refused, unavailable)
}
