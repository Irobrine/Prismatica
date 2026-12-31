package desktop.ui.offline

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.download.PlaylistDownloads
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons
import desktop.offline.DesktopDownloads
import desktop.offline.DownloadState
import desktop.offline.FileLyrics
import desktop.offline.LocalOffline
import desktop.offline.VideoDownloadInfo
import desktop.ui.components.SecondaryActionButton
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.io.File

/**
 * A song menu's Download, or Remove download once it's here or on its way (nothing where it can't download). For one of
 * your own files (B27): Save lyrics into the file, where its kind takes them (FLAC, MP3, M4A). A song matched to a
 * local lossless/own file by LosslessSync keeps Save lyrics into the file too; removing it only hides the local file,
 * and downloading it again unhides it. A list row's download is its own or its song's when the music video came down
 * as its song (stand-ins / keptAs). When Offline has video downloads, Download video / Remove downloaded video is the
 * separate action (the video's lookup comes from Offline.create's videoOf/youTubeMusic or songForVideo wiring).
 */
@Composable
fun DownloadMenuItem(song: Song, close: () -> Unit) {
    val offline = LocalOffline.current ?: return
    if (song.isLocal) {
        val file = offline.lyricsFileOf(song)?.takeIf { FileLyrics.canWrite(it) } ?: return
        DropdownMenuItem(
            text = { Text(tr(R.string.save_lyrics_into_the_file)) },
            onClick = { close(); offline.saveLyricsIntoFile(song, file) },
            modifier = Modifier.testTag("song_menu_lyrics_into_file"),
        )
        return
    }
    val all by offline.downloads.downloads.collectAsState()
    val standIns by offline.downloads.standIns.collectAsState()
    val videoFlow: Flow<Map<String, VideoDownloadInfo>> = offline.videoDownloads?.videos ?: flowOf(emptyMap())
    val videos by videoFlow.collectAsState(initial = emptyMap())
    val kept = standIns[song.id] ?: offline.downloads.keptAs(song.id)
    val have = all[song.id] ?: all[kept]

    // Lossless/own-file entries in Downloads can keep their lyrics in the file too.
    val losslessFile = have?.takeIf { it.lossless }?.ownFile?.let(::File)
        ?: offline.syncedFileOf(song)
    val losslessLyricsFile = losslessFile?.takeIf { it.isFile && FileLyrics.canWrite(it) }
    if (losslessLyricsFile != null) {
        DropdownMenuItem(
            text = { Text(tr(R.string.save_lyrics_into_the_file)) },
            onClick = { close(); offline.saveLyricsIntoFile(song, losslessLyricsFile) },
            modifier = Modifier.testTag("song_menu_lyrics_into_file"),
        )
    }

    if (!DesktopDownloads.canDownload(song)) return
    val remove = have != null && have.state != DownloadState.FAILED
    DropdownMenuItem(
        text = { Text(tr(if (remove) R.string.remove_download else R.string.download)) },
        onClick = {
            close()
            if (remove) {
                // A synced lossless/own file is only hidden, never deleted (the file is the listener's own).
                if (have?.lossless == true) {
                    val sync = offline.losslessSync ?: offline.downloads.losslessSync
                    if (sync != null) sync.hide(listOf(song.id)) else offline.downloads.remove(song.id)
                } else offline.downloads.remove(song.id)
            } else offline.downloads.download(song)
        },
        modifier = Modifier.testTag("song_menu_download"),
    )

    // Download video / Remove downloaded video (the phone's videoDownloadAction).
    if (offline.videoDownloads != null && !song.isLive && !song.isEpisode && !song.isRss) {
        val video = videos[song.id]
        val downloaded = video?.state == DownloadState.DONE
        DropdownMenuItem(
            text = {
                Text(
                    tr(if (downloaded) R.string.remove_downloaded_video else R.string.download_video) +
                        when {
                            downloaded -> " · " + tr(R.string.saved_2)
                            video?.state == DownloadState.FAILED -> " · " + tr(R.string.failed_tap_to_remove)
                            video != null -> " · ${video.percent.toInt().coerceAtLeast(0)}%"
                            else -> ""
                        },
                )
            },
            onClick = {
                close()
                if (video != null) offline.removeVideo(song.id) else offline.downloadVideo(song)
            },
            modifier = Modifier.testTag("song_menu_download_video"),
        )
    }
}

/**
 * A song's Skip in downloads, or Include in downloads once skipped (#221): the same song stays skipped in every list
 * and the blocked songs dialog lists it. Downloading it by itself still works. A video row's skip follows its song's
 * stand-in too ([PlaylistDownloads.isSkipped]).
 */
@Composable
fun DownloadSkipMenuItem(song: Song, close: () -> Unit) {
    val offline = LocalOffline.current ?: return
    if (!DesktopDownloads.canDownload(song)) return
    val skips by offline.downloads.skips.collectAsState()
    val standIns by offline.downloads.standIns.collectAsState()
    val skipped = PlaylistDownloads.isSkipped(song.id, skips, standIns)
    DropdownMenuItem(
        text = { Text(tr(if (skipped) R.string.include_in_downloads else R.string.skip_in_downloads)) },
        onClick = {
            close()
            if (skipped) {
                offline.downloads.setSkipped(song.id, false)
                standIns[song.id]?.let { offline.downloads.setSkipped(it, false) }
            } else offline.downloads.setSkipped(song.id, true)
        },
        modifier = Modifier.testTag("song_menu_skip"),
    )
}

/**
 * An album's or playlist's Download (the phone's Download all): every song on it but those marked to skip. Once all of
 * them are here it reads Remove downloads, which also stops keeping a kept playlist downloaded (the phone's rule).
 * Pressing Download downloads the songs only: keeping a playlist is the separate Keep downloaded action. Stand-ins
 * (video id -> song id) count a video row as downloaded and skipped with its song.
 */
@Composable
fun DownloadListButton(songs: List<Song>, playlistId: String?, tag: String) {
    val offline = LocalOffline.current ?: return
    val wanted = songs.filter(DesktopDownloads::canDownload)
    if (wanted.isEmpty()) return
    val allState = offline.downloads.downloads.collectAsState()
    val skips by offline.downloads.skips.collectAsState()
    val standIns by offline.downloads.standIns.collectAsState()
    // Progress steps change [all] all the time: only a change of the yes or no redraws the button.
    val allHere by remember(wanted, skips, standIns) {
        derivedStateOf {
            val dls = allState.value
            PlaylistDownloads.allDownloaded(wanted, skips, standIns) { id ->
                val kept = standIns[id] ?: id
                dls[id]?.state == DownloadState.DONE || dls[kept]?.state == DownloadState.DONE
            }
        }
    }
    SecondaryActionButton(
        label = tr(if (allHere) R.string.remove_downloads else R.string.download),
        icon = PrismIcons.named("Download", filled = allHere),
        onClick = {
            if (allHere) {
                offline.downloads.removeMany(wanted.map { it.id })
                playlistId?.let { offline.keepPlaylist(it, false) }
            } else {
                if (PlaylistDownloads.wanted(wanted, skips, standIns).isEmpty()) {
                    offline.notice(tr(R.string.every_song_here_is_skipped))
                } else {
                    offline.downloads.downloadAll(wanted)
                }
            }
        },
        tag = tag,
    )
}

/**
 * A playlist's explicit Keep downloaded / Stop keeping downloaded action ([onClose] closes a menu it sits in). Shown
 * only for a playlist that can be kept; the state comes from the settings' kept playlists.
 */
@Composable
fun PlaylistKeepMenuItem(playlistId: String, tag: String = "playlist_menu_keep", onClose: () -> Unit = {}) {
    val offline = LocalOffline.current ?: return
    if (!PlaylistDownloads.canKeep(playlistId)) return
    val kept = PlaylistDownloads.keepKey(playlistId) in PrismDesktopTheme.settings.behavior.keptPlaylists
    DropdownMenuItem(
        text = { Text(tr(if (kept) R.string.stop_keeping_downloaded else R.string.keep_downloaded)) },
        onClick = {
            onClose()
            offline.keepPlaylist(playlistId, !kept)
        },
        modifier = Modifier.testTag(tag),
    )
}

/** A playlist page's explicit Keep downloaded / Stop keeping downloaded button (Prism's own playlists, B23). */
@Composable
fun PlaylistKeepButton(playlistId: String, tag: String = "playlist_keep") {
    val offline = LocalOffline.current ?: return
    if (!PlaylistDownloads.canKeep(playlistId)) return
    val kept = PlaylistDownloads.keepKey(playlistId) in PrismDesktopTheme.settings.behavior.keptPlaylists
    SecondaryActionButton(
        label = tr(if (kept) R.string.stop_keeping_downloaded else R.string.keep_downloaded),
        icon = PrismIcons.named("Download", filled = kept),
        onClick = { offline.keepPlaylist(playlistId, !kept) },
        tag = tag,
    )
}
