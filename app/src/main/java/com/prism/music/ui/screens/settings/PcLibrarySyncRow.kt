package com.prism.music.ui.screens.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import com.prism.music.R
import com.prism.music.bridge.BridgeLibraryProtocol
import com.prism.music.bridge.PcLibrarySync
import com.prism.music.bridge.PcSyncStatus
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer

/**
 * Settings → Speakers, TVs & browser → PC audio: the library on the PC (docs/pc-library-sync.md, "The sync"). One row
 * saying where the sync is, and a sheet with its state, what to do about it (Start, Pause, Resume, Cancel) and its
 * progress (songs, bytes, the song going now). Nothing at all until a PC with a library (Prismatica Bridge with library
 * sync) has connected.
 *
 * The action rows sit directly under the state line, above the progress: a long song or file name elides on its own
 * line and never pushes Pause or Cancel about.
 */
@Composable
internal fun PcLibrarySyncRow() {
    val sync = LocalContainer.current.pcLibrarySync
    val st by sync.status.collectAsState()
    if (!st.known) return
    val context = LocalContext.current
    val title = tr(R.string.pc_library_sync)
    var open by rememberSaveable(title, "pc-library") { mutableStateOf(false) }
    PickRow(title, pcLibraryValue(context, st), info = tr(R.string.pc_library_sync_info)) { open = true }
    if (open) RowsSheet(title, { open = false }, info = tr(R.string.pc_library_sync_info)) {
        ConnectSheetLine(
            pcLibraryStateText(st), if (st.connected) null else tr(R.string.pc_library_not_connected),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        // The actions first: fixed under the state, at a place no wrapping text can move.
        when {
            !st.running -> LinkRow(tr(R.string.pc_library_start), action = true) { sync.startSync() }
            st.paused -> LinkRow(tr(R.string.pc_library_resume), action = true) { sync.resume() }
            else -> LinkRow(tr(R.string.pc_library_pause), action = true) { sync.pause() }
        }
        if (st.running) LinkRow(tr(R.string.pc_library_cancel), value = tr(R.string.pc_library_cancel_info), action = true) { sync.cancel() }
        // The progress: one line each, elided so they never grow the sheet.
        if (st.songsToDo > 0) {
            val songs = tr(R.string.pc_library_songs, st.songsDone.toInt(), st.songsToDo.toInt())
            val bytes = if (st.bytesToDo > 0) tr(
                R.string.pc_library_bytes,
                android.text.format.Formatter.formatShortFileSize(context, st.bytesDone.coerceAtMost(st.bytesToDo)),
                android.text.format.Formatter.formatShortFileSize(context, st.bytesToDo),
            ) else null
            val value = listOfNotNull(
                bytes, pcLibrarySpeed(context, st),
                if (st.failed > 0) tr(R.string.pc_library_failed_songs, st.failed.toInt()) else null,
            ).joinToString(" · ").ifEmpty { null }
            ConnectSheetLine(songs, value, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (st.song.isNotBlank() && st.state == BridgeLibraryProtocol.SYNC_SENDING) {
            val stepText = pcLibraryStepText(st.step)
            val percent = if (st.step == PcLibrarySync.STEP_AUDIO) " · " + tr(R.string.pc_library_percent, (st.progress * 100).toInt()) else ""
            ConnectSheetLine(
                tr(R.string.pc_library_now), st.song + (stepText?.let { " · $it" } ?: "") + percent,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The row's line: where the sync is, and while songs go, how many and how fast. */
internal fun pcLibraryValue(context: Context, st: PcSyncStatus): String {
    val state = pcLibraryStateText(st)
    if (st.state != BridgeLibraryProtocol.SYNC_SENDING) return state
    return listOfNotNull(
        state,
        if (st.songsToDo > 0) tr(R.string.pc_library_songs, st.songsDone.toInt(), st.songsToDo.toInt()) else null,
        pcLibrarySpeed(context, st),
    ).joinToString(" · ")
}

/** How fast the sync is sending ("1.4 MB/s"), or null when it isn't (paused, waiting, done, or not known yet). */
internal fun pcLibrarySpeed(context: Context, st: PcSyncStatus): String? =
    if (st.state == BridgeLibraryProtocol.SYNC_SENDING && st.bytesPerSecond > 0) {
        tr(R.string.pc_library_speed, android.text.format.Formatter.formatShortFileSize(context, st.bytesPerSecond))
    } else null

/** The sync's state in words (LIB_STATUS' states). */
internal fun pcLibraryStateText(st: PcSyncStatus): String = when (st.state) {
    BridgeLibraryProtocol.SYNC_LISTING -> tr(R.string.pc_library_listing)
    BridgeLibraryProtocol.SYNC_COMPARING -> tr(R.string.pc_library_comparing)
    BridgeLibraryProtocol.SYNC_SENDING -> tr(R.string.pc_library_sending)
    BridgeLibraryProtocol.SYNC_PAUSED -> if (st.diskFull) tr(R.string.pc_library_paused_full) else tr(R.string.pc_library_paused)
    BridgeLibraryProtocol.SYNC_WAITING_CABLE -> tr(R.string.pc_library_waiting_cable)
    BridgeLibraryProtocol.SYNC_WAITING_WIFI -> tr(R.string.pc_library_waiting_wifi)
    BridgeLibraryProtocol.SYNC_DONE -> tr(R.string.pc_library_done)
    BridgeLibraryProtocol.SYNC_FAILED -> tr(R.string.pc_library_failed)
    else -> tr(R.string.pc_library_idle)
}

/** What's going for the song now, in words. */
private fun pcLibraryStepText(step: String): String? = when (step) {
    PcLibrarySync.STEP_DETAILS -> tr(R.string.pc_library_step_details)
    PcLibrarySync.STEP_AUDIO -> tr(R.string.pc_library_step_audio)
    PcLibrarySync.STEP_COVER -> tr(R.string.pc_library_step_cover)
    PcLibrarySync.STEP_LYRICS -> tr(R.string.pc_library_step_lyrics)
    else -> null
}
