package desktop.offline

import android.content.SharedPreferences
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings

/**
 * Where a download waits in the queue, lower first (the phone's DownloadPriority): the song playing now, then the songs
 * after it in the order they'll play, then everything else.
 */
object DownloadPriority {
    /** The song (or video) streaming now: the next one to start. */
    const val PLAYING = 0
    /** The songs after it; [ahead] gives each its turn. */
    const val AHEAD = 1
    /** Anything else (a playlist's Download all, Smart Downloads, a like). */
    const val REST = Int.MAX_VALUE

    /** The rank of the [index]th song after the one playing (0 is the next song). */
    fun ahead(index: Int): Int = AHEAD + index.coerceAtLeast(0)
}

/**
 * Music video downloads as their song (the phone's Downloads.kt "downloadsAsSong" / swapsVideos / alsoGetSong):
 * with "Songs, not videos: Everywhere" on, a music video's download is its song, and a video kept as itself can also
 * queue its song ("Also download each music video's song"). The stand-ins (video id -> song id) are kept in
 * `prefs/download_standins.json`.
 */
object DownloadStandIns {
    const val PREFS = "download_standins"
    const val REMOVED_PREFS = "download_removed_by_you"

    /** "Songs, not videos: Everywhere" (#80): a music video in any list plays, and downloads, as its song. */
    fun swapsVideos(s: AppSettings?): Boolean = s != null && s.radioSongsOnly && s.songsEverywhere

    /** Whether [song] downloads as its song: a music video (not an upload, live stream or episode) with videos swapped. */
    fun downloadsAsSong(song: Song, s: AppSettings?): Boolean =
        s != null && song.isVideo && !song.isUpload && !song.isLive && !song.isEpisode && swapsVideos(s)

    /** The download stand-ins as kept since 1.8.1 (#315): video id -> the song id it came down as. */
    fun readStandIns(prefs: SharedPreferences): Map<String, String> =
        prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    /**
     * "Also download each music video's song" (Settings -> Scans -> Music videos): whether a music video's song is
     * queued for download. Only for a video downloaded (or being downloaded) as itself, and only while the song has no
     * download of any kind; a song the listener deleted or marked to skip stays away.
     */
    fun alsoGetSong(on: Boolean, videoKeptAsItself: Boolean, songState: DownloadState?, removedByYou: Boolean, skipped: Boolean): Boolean =
        on && videoKeptAsItself && songState == null && !removedByYou && !skipped
}
