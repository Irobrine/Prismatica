package com.prism.music.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.prism.music.R
import com.prism.music.data.VideoScope
import com.prism.music.data.VideoWalk
import com.prism.music.data.model.Song
import com.prism.music.playback.VideoMatchService
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Update music videos", with the design of "Measure songs now": a tap asks the catalogues ([VideoScope]) how many music
 * videos each has, then opens the sheet with them; a pick starts the walk over that set and the sheet goes. While it runs
 * the row says how far it is and a tap stops it, keeping its count; the tap after that carries on rather than opening the
 * sheet again.
 *
 * Lists also change by themselves as songs are found while scrolling or playing; this row is the whole set at once, with
 * its progress, and gets each video's sound ready too.
 */
@Composable
fun VideoWalkRow() {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val walk = c.videoWalk
    val running by walk.running.collectAsState()
    val progress by walk.progress.collectAsState()
    val title = tr(R.string.update_music_videos)
    var open by rememberSaveable(title, "video-walk") { mutableStateOf(false) }
    // Each catalogue's music videos, counted before the sheet opens (the set a pick then runs over).
    var sets by remember(title) { mutableStateOf<Map<VideoScope, List<Song>>>(emptyMap()) }
    var counting by remember(title) { mutableStateOf(false) }

    fun choose(videos: List<Song>) {
        open = false
        // The listener asked for it and is waiting on it: a few videos at a time.
        walk.start(videos, VideoWalk.LISTENER_WIDTH)
        VideoMatchService.start(context)
    }

    LinkRow(
        title,
        value = when {
            running -> progress?.let { tr(R.string.matching_videos_n_of_n, it.first, it.second) }
            progress != null -> progress?.let { tr(R.string.videos_stopped_at, it.first, it.second) }
            counting -> tr(R.string.counting_videos)
            else -> null
        },
        info = tr(R.string.update_music_videos_info), action = true,
    ) {
        when {
            running -> walk.stop()
            // A stopped walk carries on where it stopped: its count is kept, and what it looked at isn't looked at again.
            progress != null -> {
                walk.resume()
                VideoMatchService.start(context)
            }
            !counting -> scope.launch {
                counting = true
                try {
                    // The catalogues Prism has to hand first, so the sheet has the sets it can fill at once.
                    sets = withContext(Dispatchers.IO) { VideoScope.entries.associateWith { it.videos(c) } }
                    open = true
                } finally {
                    counting = false
                }
            }
        }
    }
    if (open) {
        // The sheet's own `open` outlives a rotation, its counts don't: counted again rather than shown empty.
        LaunchedEffect(Unit) {
            if (sets.isEmpty()) sets = withContext(Dispatchers.IO) { VideoScope.entries.associateWith { it.videos(c) } }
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
