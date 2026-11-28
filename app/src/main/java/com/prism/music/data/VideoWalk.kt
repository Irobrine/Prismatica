package com.prism.music.data

import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * A walk over the music videos of a catalogue, one at a time: what "Update music videos" runs (Settings → Downloads &
 * storage → Music videos), the same shape as [com.prism.music.data.MeasureSongs]: it runs only when asked, a press
 * starts a walk over the set that was picked, a tap while it runs stops it with its count kept, and the next tap carries
 * on from there.
 *
 * [progress] is the walk's own count — videos looked at of videos to look at — so the row and the notification say the
 * work actually being done. [look] does one video's work: find its song (kept for the lists, which also happens as songs
 * are found while scrolling or playing) and get its sound ready. A video that fails (no network, a video YouTube won't
 * serve) is counted and the walk carries on; the next press asks again.
 */
class VideoWalk(
    private val scope: CoroutineScope,
    /** What to do with one music video. */
    private val look: suspend (Song) -> Unit,
    /** After a walk runs through its whole set (not one stopped part-way): what its pairs mean elsewhere. */
    private val finished: () -> Unit = {},
) {
    /** Videos looked at of videos to look at: while a walk runs, and after a stop (for [resume]). Null when none is. */
    val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    val running = MutableStateFlow(false)

    private var job: Job? = null
    /** Which run is the current one: a stopped run's end is not its to show. */
    private var walk = 0
    /** The set a stopped walk was over, kept so a second tap carries on with it rather than starting a new set. */
    private var targets: List<Song> = emptyList()
    /** Videos of [targets] looked at; kept when the walk is stopped. */
    @Volatile private var done = 0

    /** The music videos [videos] holds, each once: the walk's own set. */
    private fun videosOf(videos: List<Song>): List<Song> = videos
        .filter { it.isVideo && !it.isLive && !it.isEpisode && !it.isLocal && !it.isRss }
        .distinctBy { it.id }

    /** Starts a walk over [videos], from its first video. */
    fun start(videos: List<Song>) {
        targets = videosOf(videos)
        done = 0
        go()
    }

    /** Carries on a stopped walk from where it stopped; does nothing when there's none (or it finished). */
    fun resume() {
        if (targets.isEmpty() || done >= targets.size) {
            targets = emptyList()
            done = 0
            progress.value = null
            return
        }
        go()
    }

    /** Stops the walk, keeping its count so [resume] carries on rather than starting over. */
    fun stop() {
        walk++
        job?.cancel()
        job = null
        running.value = false
    }

    private fun go() {
        val list = targets
        if (list.isEmpty()) {
            running.value = false
            progress.value = null
            return
        }
        val mine = ++walk
        // Set before launching, so a foreground service started by the same tap sees the walk as running at once.
        running.value = true
        progress.value = done to list.size
        job = scope.launch(Dispatchers.IO) {
            try {
                var i = done
                while (i < list.size) {
                    if (!isActive) return@launch
                    val video = list[i]
                    try {
                        look(video)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // A video that couldn't be looked at is counted, not walked again: the next press asks again.
                    }
                    i++
                    done = i
                    progress.value = i to list.size
                }
                // Finished: the count clears, so the row rests and the next tap opens the set picker again.
                if (walk == mine) {
                    targets = emptyList()
                    done = 0
                    progress.value = null
                    finished()
                }
            } finally {
                if (walk == mine) {
                    running.value = false
                    job = null
                }
            }
        }
    }
}
