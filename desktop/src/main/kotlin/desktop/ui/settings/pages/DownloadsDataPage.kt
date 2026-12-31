package desktop.ui.settings.pages

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.DownloadQuality
import com.prism.music.data.prefs.Preload
import com.prism.music.download.PlaylistDownloads
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.screens.settings.ChoiceRow
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.SliderRow
import com.prism.music.ui.screens.settings.SwitchRow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import kotlin.math.roundToInt
import desktop.offline.DownloadInfo
import desktop.offline.DownloadState
import desktop.offline.LocalLibrary
import desktop.offline.LocalOffline
import desktop.ui.offline.KeptPlaylistsSheet
import desktop.ui.offline.LocalFoldersSheet
import desktop.ui.offline.LocalSectionsSheet
import desktop.ui.offline.ResourceManagementGroup
import desktop.ui.offline.SaveLyricsIntoMusicFilesRow
import desktop.ui.settings.Group
import desktop.ui.settings.PageContext
import desktop.ui.settings.PageSpec
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsPageFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings → Downloads & data for a computer: Offline mode, Load ahead, Download quality, liked songs downloading by
 * themselves, download on stream, kept playlists, local files, and Smart Downloads with its space and songs ahead.
 * Mobile data and Data saver have no meaning here (C).
 */
object DownloadsDataPage : PageSpec {
    override val keys = listOf(
        "offline_mode", "preload", "download_quality", "download_likes", "download_on_stream", "download_queue_ahead",
        "smart_downloads", "offline_gb", "own_lossy_files",
        "download_video_on_stream", "canvas_with_downloads", "local_skip_folders", "local_sections",
    )

    override fun value(s: AppSettings): String =
        listOfNotNull(if (s.behavior.offlineMode) tr(R.string.offline_mode) else null, s.preload.label).joinToString(" · ")

    @Composable
    override fun Content(ctx: PageContext) {
        val s = ctx.s
        val offline = LocalOffline.current
        val downloads: Map<String, DownloadInfo> by (offline?.downloads?.downloads?.collectAsState()
            ?: remember { androidx.compose.runtime.mutableStateOf(emptyMap<String, DownloadInfo>()) })
        val completedDownloads = remember(downloads) { downloads.values.count { it.state == DownloadState.DONE } }
        var choosingKept by remember { mutableStateOf(false) }
        var showFolders by remember { mutableStateOf(false) }
        var showSections by remember { mutableStateOf(false) }
        var canvasVersion by remember { mutableStateOf(0) }
        val scope = rememberCoroutineScope()
        val canvasStore = offline?.canvasStore
        SettingsPageFrame(SettingsPage.DOWNLOADS_DATA, ctx, keys) {
            Group(null) {
                SwitchRow(
                    tr(R.string.offline_mode), s.behavior.offlineMode,
                    info = tr(R.string.offline_mode_info),
                    changed = s.behavior.offlineMode != ctx.d.behavior.offlineMode,
                ) { ctx.prefs.setOfflineMode(it) }
                ChoiceRow(
                    tr(R.string.load_ahead), Preload.entries, s.preload, { it.label },
                    info = if (s.preload == Preload.START) tr(R.string.now_the_next_song_s_start) else tr(R.string.now_whole_songs_so_they_play),
                    changed = s.preload != ctx.d.preload,
                ) { ctx.prefs.setPreload(it) }
            }
            // The phone's Downloads group: Download quality first, then Download liked songs automatically.
            Group(tr(R.string.downloads)) {
                Box(Modifier.testTag("downloads_saved_while_playing")) {
                    LinkRow(
                        tr(R.string.saved_while_playing),
                        value = tr(R.string.saved_while_playing_tile),
                        info = tr(R.string.saved_while_playing_info),
                    ) { ctx.actions.openSavedWhilePlaying() }
                }
                ChoiceRow(
                    tr(R.string.download_quality), DownloadQuality.entries, s.behavior.downloadQuality, { it.label },
                    info = tr(R.string.download_quality_info),
                    changed = s.behavior.downloadQuality != ctx.d.behavior.downloadQuality,
                ) { ctx.prefs.setDownloadQuality(it) }
                if (offline != null) SwitchRow(
                    tr(R.string.download_liked_songs_automatically), s.downloadLikes,
                    info = tr(R.string.including_likes_from_other_devices), changed = s.downloadLikes != ctx.d.downloadLikes,
                ) {
                    ctx.prefs.setDownloadLikes(it)
                    if (it) offline.likesSwitchedOn()
                }
                SwitchRow(
                    tr(R.string.download_songs_when_you_play_them), s.behavior.downloadOnStream,
                    info = tr(R.string.download_songs_on_stream_detail), changed = s.behavior.downloadOnStream != ctx.d.behavior.downloadOnStream,
                ) { ctx.prefs.setDownloadOnStream(it) }
                SwitchRow(
                    tr(R.string.download_videos_when_you_play_them), s.behavior.downloadVideoOnStream,
                    info = tr(R.string.download_videos_on_stream_detail),
                    changed = s.behavior.downloadVideoOnStream != ctx.d.behavior.downloadVideoOnStream,
                ) { ctx.prefs.setDownloadVideoOnStream(it) }
                // #298: playlists kept downloaded; not a setting with a default, so Reset this page leaves them (phone note).
                val keptCount = s.behavior.keptPlaylists.size
                Box(Modifier.testTag("downloads_keep_playlists")) {
                    LinkRow(
                        tr(R.string.keep_playlists_downloaded),
                        value = if (keptCount == 0) tr(R.string.none_chosen) else trp(R.plurals.n_playlists_kept, keptCount),
                        info = tr(R.string.new_songs_in_these_playlists_download),
                    ) { choosingKept = true }
                }
                if (choosingKept) KeptPlaylistsSheet(
                    offline = offline,
                    accountPlaylists = ctx.actions.accountPlaylists,
                    kept = s.behavior.keptPlaylists,
                    onToggle = { playlist, on ->
                        ctx.prefs.setKeptPlaylist(PlaylistDownloads.keepKey(playlist.id), on)
                        offline?.keepPlaylist(playlist.id, on)
                    },
                    onDismiss = { choosingKept = false },
                )
                if (ctx.actions.openDownloads != null) Box(Modifier.testTag("downloads_manage")) {
                    LinkRow(
                        tr(R.string.manage_downloads),
                        value = if (completedDownloads == 0) tr(R.string.no_downloads_yet) else trp(R.plurals.n_songs, completedDownloads),
                    ) { ctx.actions.openDownloads?.invoke() }
                }
            }
            // desktop/offline (B25): your own song files in place of the stream, folders/sections, and scans.
            if (offline != null) {
                Group(tr(R.string.local_files)) {
                    SwitchRow(
                        tr(R.string.use_your_own_song_files), s.sound.ownLossyFiles, info = tr(R.string.d_offline_own_files_info),
                        changed = s.sound.ownLossyFiles != ctx.d.sound.ownLossyFiles,
                    ) { ctx.prefs.setOwnLossyFiles(it) }
                    val lossless = offline.losslessSync
                    if (s.sound.ownLossyFiles && lossless != null) {
                        val working by lossless.working.collectAsState()
                        LinkRow(
                            tr(R.string.scan_your_song_files_again),
                            value = if (working) tr(R.string.own_files_looking) else null,
                            info = tr(R.string.also_checked_every_few_hours),
                            action = true,
                        ) { scope.launch { runCatching { lossless.sync() } } }
                    }
                    val skips = s.behavior.localSkipFolders
                    LinkRow(
                        tr(R.string.folders_in_local_files),
                        value = if (skips.isEmpty()) tr(R.string.every_folder_with_music) else trp(R.plurals.n_folders_left_out, skips.size),
                        info = tr(R.string.untick_a_folder_to_leave_it_out),
                        changed = skips != ctx.d.behavior.localSkipFolders,
                    ) { showFolders = true }
                    LinkRow(
                        tr(R.string.dd_sections_in_local_files),
                        value = s.localSections.joinToString(" · ") { it.label },
                        changed = s.localSections != ctx.d.localSections,
                    ) { showSections = true }
                    LinkRow(
                        tr(R.string.full_scan_group),
                        value = desktop.scan.fullScanStatus() ?: tr(R.string.scans_link_value),
                    ) { ctx.actions.openScans?.invoke(null) }
                    val toFiles = ctx.actions.lyricsToFiles
                    val library = offline.local
                    if (toFiles != null && library != null) SaveLyricsIntoMusicFilesRow(
                        lyricsToFiles = toFiles,
                        library = library,
                        onNotice = { offline.notice(it); android.widget.ToastSink.post(it) },
                    )
                }
                val folderCounts by (offline.local?.folderCounts?.collectAsState()
                    ?: remember { mutableStateOf(emptyMap<String, Int>()) })
                if (showFolders) LocalFoldersSheet(
                    counts = folderCounts,
                    skips = s.behavior.localSkipFolders,
                    onToggle = { path, show ->
                        val current = ctx.prefs.current.behavior.localSkipFolders
                        val next = if (show) current.filterNot { LocalLibrary.sameFolder(it, path) }
                        else current + LocalLibrary.normalizePath(path)
                        ctx.prefs.setLocalSkipFolders(next.toSet())
                        offline.rescanLocal()
                    },
                    onDismiss = { showFolders = false },
                )
                if (showSections) LocalSectionsSheet(
                    sections = s.localSections,
                    onSectionsChange = { ctx.prefs.setLocalSections(it) },
                    onFolders = { showSections = false; showFolders = true },
                    onDismiss = { showSections = false },
                )
            }
            // desktop/offline (B23): Smart Downloads and its one space (the phone's "Downloaded for you").
            Group(tr(R.string.dd_downloaded_for_you)) {
                if (offline != null) SwitchRow(tr(R.string.smart_downloads), s.smartDownloads, info = tr(R.string.d_offline_smart_info), changed = s.smartDownloads != ctx.d.smartDownloads) {
                    ctx.prefs.setSmartDownloads(it)
                    offline.smartChanged(it)
                }
                val aheadChoices = listOf(0, 1, 2, 3, 4, 5)
                Box(Modifier.testTag("downloads_songs_ahead")) {
                    ChoiceRow(
                        tr(R.string.download_songs_ahead), aheadChoices, s.downloadQueueAhead.coerceIn(0, 5),
                        { if (it == 0) tr(R.string.off) else it.toString() },
                        info = tr(R.string.download_songs_ahead_info), changed = s.downloadQueueAhead != ctx.d.downloadQueueAhead,
                    ) { ctx.prefs.setDownloadQueueAhead(it) }
                }
                if (offline != null) {
                    val sizes = desktop.offline.SmartSpace.SIZES
                    fun size(i: Float) = sizes[i.roundToInt().coerceIn(0, sizes.lastIndex)]
                    SliderRow(
                        tr(R.string.space_to_use), sizes.indexOfFirst { it >= s.offlineGb }.let { if (it < 0) sizes.lastIndex else it }.toFloat(),
                        0f..sizes.lastIndex.toFloat(), { desktop.offline.SmartSpace.format(size(it)) }, steps = sizes.size - 2,
                        info = desktop.offline.SmartSpace.info(offline, s), changed = s.offlineGb != ctx.d.offlineGb,
                    ) {
                        ctx.prefs.setOfflineGb(size(it))
                        offline.spaceChanged()
                    }
                    var confirm by remember { mutableStateOf(false) }
                    LinkRow(tr(R.string.clear_smart_downloads), value = desktop.offline.SmartSpace.usedText(offline), info = tr(R.string.your_own_downloads_stay)) { confirm = true }
                    if (confirm) AlertDialog(
                        onDismissRequest = { confirm = false },
                        title = { Text(tr(R.string.clear_smart_downloads)) },
                        text = { Text(tr(R.string.dd_clear_smart_what) + " " + tr(R.string.your_own_downloads_stay)) },
                        confirmButton = { TextButton(onClick = { confirm = false; offline.downloads.clearSmart() }) { Text(tr(R.string.clear)) } },
                        dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr(R.string.cancel)) } },
                    )
                }
            }
            // desktop/canvas: Save with downloads and the stored animated covers it (and playback) keeps.
            val canvasOn = s.behavior.canvas.enabled
            val sizes by produceState(0L to 0L, canvasStore, canvasVersion) {
                value = withContext(Dispatchers.IO) {
                    if (canvasStore == null) 0L to 0L else canvasStore.savedBytes to canvasStore.recentBytes
                }
            }
            if (canvasOn || sizes.first > 0L || sizes.second > 0L) Group(tr(R.string.animated_covers)) {
                if (canvasOn) SwitchRow(
                    tr(R.string.save_with_downloads), s.behavior.canvas.withDownloads,
                    info = tr(R.string.a_downloaded_song_s_animated_cover),
                    changed = s.behavior.canvas.withDownloads != ctx.d.behavior.canvas.withDownloads,
                ) { ctx.prefs.setCanvasWithDownloads(it) }
                fun mb(bytes: Long): String = tr(R.string.t_0f_mb).format(bytes / 1_048_576f)
                val hasSaved = sizes.first > 0L
                ClearConfirmRow(
                    title = tr(R.string.saved_animated_covers),
                    value = if (!hasSaved) tr(R.string.none_yet) else tr(R.string.tap_to_clear, mb(sizes.first)),
                    info = tr(R.string.save_one_from_the_player_s),
                    what = tr(R.string.dd_clear_saved_covers_what),
                    enabled = hasSaved,
                ) {
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { canvasStore?.clearSaved() } }
                        canvasVersion++
                    }
                }
                ClearConfirmRow(
                    title = tr(R.string.recently_played_covers),
                    value = tr(R.string.tap_to_clear, mb(sizes.second)),
                    info = tr(R.string.kept_up_to_400_mb_so),
                    what = tr(R.string.dd_clear_recent_covers_what),
                    enabled = canvasStore != null,
                ) {
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { canvasStore?.clearRecent() } }
                        canvasVersion++
                    }
                }
            }
            // desktop/storage (O2): storage used / free space and clearable categories (StorageResourcesUi).
            Group(tr(R.string.resource_management)) {
                ResourceManagementGroup(
                    offline = offline,
                    onMessage = { msg -> if (offline != null) offline.notice(msg) else android.widget.ToastSink.post(msg) },
                )
            }
        }
    }
}

/** A Clear row that asks first (the phone's ClearRow in Downloads & data): only Clear runs [onClear]. */
@Composable
private fun ClearConfirmRow(
    title: String,
    value: String?,
    info: String?,
    what: String,
    enabled: Boolean = true,
    onClear: () -> Unit,
) {
    var asking by remember { mutableStateOf(false) }
    LinkRow(title, value = value, info = info, enabled = enabled, action = true) { asking = true }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(title) },
        text = { Text(what) },
        confirmButton = {
            TextButton(onClick = { asking = false; onClear() }) { Text(tr(R.string.clear)) }
        },
        dismissButton = { TextButton(onClick = { asking = false }) { Text(tr(R.string.cancel)) } },
    )
}
