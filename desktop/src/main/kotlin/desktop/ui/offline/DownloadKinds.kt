package desktop.ui.offline

import com.prism.music.data.model.Song

/**
 * Downloads' chips All / Songs / Videos (#397, #537; desktop equivalent of the phone's ui/screens/DownloadKinds.kt).
 * A video is a music video row downloaded as itself, or a song whose music video was saved with it ([videoSaved]); such
 * a song is still a song, so it shows under Songs as well. Songs leaves out the music video rows.
 */
enum class DownloadKind {
    ALL, SONGS, VIDEOS;

    fun shows(song: Song, videoSaved: Boolean): Boolean = when (this) {
        ALL -> true
        SONGS -> !song.isVideo
        VIDEOS -> song.isVideo || videoSaved
    }

    companion object {
        /** The chips only show when there are both kinds: with only songs (or only videos) "All" is all there is. */
        fun worthShowing(songs: List<Song>, videoSaved: (Song) -> Boolean = { false }): Boolean =
            songs.any { VIDEOS.shows(it, videoSaved(it)) } && songs.any { SONGS.shows(it, videoSaved(it)) && !videoSaved(it) }
    }
}
