package desktop.ui.settings.pages

import com.prism.music.R
import com.prism.music.data.model.songCount
import com.prism.music.tr

/**
 * Which walk a SongsWalkRow runs: measuring songs' loudness for Normalize, or analysing their sound. Both are the same
 * walk ([desktop.scan.MeasureSongs]) under their own name and words (the phone's SongsWalk). The info strings are
 * overridden to desktop wording in `Strings.DESKTOP_OVERRIDES` (no phone, mobile data or tap).
 */
enum class SongsWalk(
    val title: Int,
    val info: Int,
    val running: Int,
    val stopped: Int,
    val couldnt: Int,
    val dont: Int,
    val again: Int,
    val notDone: Int,
) {
    MEASURE(
        R.string.measure_songs_now, R.string.measure_songs_now_info, R.string.measuring_n_of_n,
        R.string.measure_songs_stopped_at, R.string.measure_songs_couldnt_measure, R.string.measure_songs_dont_scan,
        R.string.measure_songs_scan_again, R.string.measure_songs_not_scanned,
    ),
    ANALYSE(
        R.string.analysis_now, R.string.analysis_now_info, R.string.analysing_n_of_n,
        R.string.analysis_stopped_at, R.string.analysis_couldnt_some, R.string.analysis_dont,
        R.string.analysis_again, R.string.analysis_not_done,
    ),
}

/** What a walk is doing, in words (how far it is, where it stopped, what it couldn't do), or null at rest. */
fun walkText(walk: SongsWalk, running: Boolean, done: Pair<Int, Int>?, couldnt: List<Pair<String, String>>?): String? = when {
    done != null -> tr(if (running) walk.running else walk.stopped, done.first, done.second)
    couldnt != null -> tr(walk.couldnt, songCount(couldnt.size))
    else -> null
}
