package com.prism.music.ui.screens.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.VideoScope
import com.prism.music.data.VideoWalk
import com.prism.music.data.model.Song
import com.prism.music.playback.VideoMatchService
import com.prism.music.playback.VideoPrepareService
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The two music video walks Settings offers, as "Measure songs now" has its measuring and analysing: "Update music
 * videos" keeps the song lists show for the videos, "Prepare music videos" gets their streams ready. Each has its own
 * walk, words and foreground service for the notification.
 */
enum class VideoWalkKind(val title: Int, val info: Int, val progress: Int) {
    UPDATE(R.string.update_music_videos, R.string.update_music_videos_info, R.string.matching_videos_n_of_n),
    PREPARE(R.string.prepare_library_videos, R.string.prepare_library_videos_info, R.string.preparing_videos_n_of_n),
    ;

    fun walk(c: AppContainer): VideoWalk = if (this == UPDATE) c.videoMatchWalk else c.videoPrepareWalk

    /** The other walk: only one runs at a time, so starting this one stops that one. */
    fun other(c: AppContainer): VideoWalk = if (this == UPDATE) c.videoPrepareWalk else c.videoMatchWalk

    fun startService(context: Context) {
        if (this == UPDATE) VideoMatchService.start(context) else VideoPrepareService.start(context)
    }
}

/**
 * "Update music videos" and "Prepare music videos", with the design of "Measure songs now": a tap opens the sheet of
 * catalogues ([VideoScope]) with how many music videos each holds; a pick starts the walk over it and the sheet goes.
 * While it runs the row says how far it is and a tap stops it, keeping its count; the tap after that carries on rather
 * than opening the sheet again.
 */
@Composable
fun VideoWalkRow(kind: VideoWalkKind) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val walk = kind.walk(c)
    val running by walk.running.collectAsState()
    val progress by walk.progress.collectAsState()
    val title = tr(kind.title)
    var open by rememberSaveable(title, "video-walk") { mutableStateOf(false) }
    // Each catalogue's music videos, counted as the sheet opens (the set a pick then runs over).
    var sets by remember(title) { mutableStateOf<Map<VideoScope, List<Song>>>(emptyMap()) }

    fun choose(videos: List<Song>) {
        open = false
        kind.other(c).stop()
        walk.start(videos)
        kind.startService(context)
    }

    LinkRow(
        title,
        value = when {
            running -> progress?.let { tr(kind.progress, it.first, it.second) }
            progress != null -> progress?.let { tr(R.string.videos_stopped_at, it.first, it.second) }
            else -> null
        },
        info = tr(kind.info), action = true,
    ) {
        when {
            running -> walk.stop()
            // A stopped walk carries on where it stopped: its count is kept, and what it looked at isn't looked at again.
            progress != null -> {
                kind.other(c).stop()
                walk.resume()
                kind.startService(context)
            }
            else -> open = true
        }
    }
    if (open) {
        LaunchedEffect(open) {
            sets = emptyMap()
            // The catalogues Prism has to hand first, so the sheet fills as it opens; the Library's reads the database.
            val order = VideoScope.entries.filter { it != VideoScope.LIBRARY } + VideoScope.LIBRARY
            for (set in order) {
                val videos = withContext(Dispatchers.IO) { set.videos(c) }
                sets = sets + (set to videos)
            }
        }
        RowsSheet(title, { open = false }) {
            VideoScope.entries.forEach { set ->
                val videos = sets[set]
                LinkRow(
                    set.title,
                    value = videos?.let { trp(R.plurals.n_videos_short, it.size, it.size) },
                    // A set with nothing in it says so (0 music videos) and does nothing.
                    enabled = videos != null && videos.isNotEmpty(),
                    action = true,
                ) {
                    if (videos != null && videos.isNotEmpty()) choose(videos)
                }
            }
        }
    }
}
