package com.prism.music.data

import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Settings → Downloads & storage → Music videos → "Update music videos": finds the song of each music video in the
 * library, one at a time, and keeps it so lists show the video as that song ([VideoListSongs]).
 *
 * Nothing runs by itself and no other lookup writes a list: a song found while a row rests on screen or while a video
 * plays only gets a tap ready. So covers no longer change under a finger, and pressing this row is what puts songs in
 * their videos' place.
 *
 * [progress] is the walk's own count — videos looked at of videos to look at — so the notification and the row say the
 * work actually being done, not also how many of them had a song.
 */
class VideoMatchWalk(
    private val scope: CoroutineScope,
    /**
     * The song of one music video: the player's match (from this session or kept from before) or a fresh lookup; null
     * when it's of no separate song.
     */
    private val find: suspend (Song) -> Song?,
    /** Keeps a found pair for the lists. */
    private val apply: (videoId: String, song: Song) -> Unit,
) {
    /** Videos looked at of videos to look at, while a walk runs. Null when none is under way. */
    val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    val running = MutableStateFlow(false)

    private var job: Job? = null
    /** Which walk is the current one: a stopped walk's end is not its to show. */
    private var walk = 0

    /**
     * Walks [videos]. Music videos it already matched answer at once (the player keeps them), so a second press is
     * quick; a video with no separate song is remembered as such too.
     */
    fun start(videos: List<Song>) {
        val targets = videos
            .filter { it.isVideo && !it.isLive && !it.isEpisode && !it.isLocal && !it.isRss }
            .distinctBy { it.id }
        val mine = ++walk
        job?.cancel()
        // Set before launching, so a foreground service started by the same tap sees the walk as running at once.
        running.value = true
        progress.value = 0 to targets.size
        if (targets.isEmpty()) {
            running.value = false
            progress.value = null
            return
        }
        job = scope.launch(Dispatchers.IO) {
            var done = 0
            try {
                for (video in targets) {
                    if (!isActive) return@launch
                    // A failed lookup (no network) isn't a pair; the next press asks again.
                    val song = try {
                        find(video)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (song != null) apply(video.id, song)
                    done++
                    progress.value = done to targets.size
                }
            } finally {
                if (walk == mine) {
                    running.value = false
                    job = null
                }
            }
        }
    }

    /** Stops the walk; the pairs it already found stay (the next press carries on past them at once). */
    fun stop() {
        walk++
        job?.cancel()
        job = null
        running.value = false
        progress.value = null
    }
}
