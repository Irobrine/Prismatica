package desktop.offline

import android.content.FilePrefs
import java.io.File

/**
 * The music video whose sound stands in for a song (the phone's playback `soundFrom` and `downloadSoundOf`, #93/#408).
 *
 * - The download map is persisted in `prefs/download_sound_from.json` (the phone's `download_sound_from` shared
 *   preferences): a song download YouTube refused every way goes on from its music video's sound, and a stopped
 *   download resumes from the same recording.
 * - The playback map is for this run only (the phone's `AppContainer.soundFrom`): when a playing song won't play here,
 *   the player records the video whose sound it fell back to. DesktopPlayer/TrackOpener are not edited by this pass:
 *   wire `DesktopPlayer(soundFrom = { offline.soundFrom.playbackMap() })` and have the player call
 *   [setPlayback] / [removePlayback] (or [fallbackFor]) when it swaps a failed song for a video's sound.
 *   `linkIdFor(songId)` is the id a resolver/invalidation should use: the playback video, else the downloaded one, else
 *   the song itself.
 */
class SoundFrom(prefsFile: File) {
    private val prefs = FilePrefs(prefsFile)
    private val playback = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The video id a refused song download comes down from (null: its own sound). */
    fun downloadSoundOf(id: String): String? = prefs.getString(id, null)

    /** Remembers (or forgets, with null) the video id a song's download uses. */
    fun setDownloadSound(id: String, videoId: String?) {
        synchronized(this) {
            if (videoId == null) {
                if (prefs.all.containsKey(id)) prefs.edit().remove(id).apply()
            } else {
                prefs.edit().putString(id, videoId).apply()
            }
        }
        changed?.invoke()
    }

    /** Forgets a download's sound override (the download was removed or redone). */
    fun clearDownload(id: String) = setDownloadSound(id, null)

    /** Every persisted download sound override, song id -> video id. */
    fun downloadMap(): Map<String, String> = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    /** The video whose sound plays for [id] in this run (null: its own). */
    fun playbackSoundOf(id: String): String? = playback[id]

    /** The player fell back to [videoId]'s sound for [songId]. */
    fun setPlayback(songId: String, videoId: String) {
        playback[songId] = videoId
        changed?.invoke()
    }

    /** The player's fallback for [songId] is over. */
    fun removePlayback(songId: String) {
        if (playback.remove(songId) != null) changed?.invoke()
    }

    /** The player's fallback map for this run, as `DesktopPlayer(soundFrom = ...)` reads it. */
    fun playbackMap(): Map<String, String> = HashMap(playback)

    /** The id a stream lookup/invalidation for [songId] should use: playback video, else downloaded video, else itself. */
    fun linkIdFor(songId: String): String = playback[songId] ?: prefs.getString(songId, null) ?: songId

    /** All links known now (persisted downloads and this run's playback fallbacks), song id -> video id. */
    fun allLinks(): Map<String, String> = downloadMap() + playback

    /** Forgets [id] from both maps (a download removed, or a song played again after a fallback). */
    fun remove(id: String) {
        clearDownload(id)
        removePlayback(id)
    }

    /** Forgets everything kept for downloads (the prefs file stays, empty). */
    fun clearDownloads() {
        if (prefs.all.isNotEmpty()) synchronized(this) { prefs.edit().clear().apply() }
        changed?.invoke()
    }

    /** Forgets all playback fallbacks (this run). */
    fun clearPlayback() {
        if (playback.isNotEmpty()) { playback.clear(); changed?.invoke() }
    }

    /** Forgets both. */
    fun clear() {
        clearDownloads()
        clearPlayback()
    }

    /** Called when a stored link changes (the player can refresh its form/loudness index). */
    @Volatile var changed: (() -> Unit)? = null

    companion object {
        /** The phone's preferences name, kept under `<data>/prefs`. */
        const val PREFS = "download_sound_from"

        fun forDataDir(dataDir: File): SoundFrom = SoundFrom(File(File(dataDir, "prefs"), "$PREFS.json"))
    }
}
