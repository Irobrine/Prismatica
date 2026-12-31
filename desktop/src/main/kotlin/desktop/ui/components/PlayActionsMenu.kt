package desktop.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.theme.LocalAppSettings
import desktop.ui.theme.PrismDesktopTheme
import com.prism.music.ui.theme.PrismIcons as PhoneIcons

/**
 * Which page/card Play actions have a real callback this run. Kept as a plain data class so the menu's supported set
 * can be tested without Compose: unsupported actions (DJ set, Android share intents/widgets, image story cards) are
 * never part of the list.
 */
data class PlayActionAvailability(
    val play: Boolean = true,
    val shuffle: Boolean = true,
    val playNext: Boolean = true,
    val addToQueue: Boolean = true,
    val addToPlaylist: Boolean = false,
    val copyAsPrism: Boolean = false,
    val pinToHome: Boolean = false,
    val changeCover: Boolean = false,
    val download: Boolean = false,
    val keepDownloaded: Boolean = false,
    val share: Boolean = false,
    val copyLink: Boolean = false,
    val toggleLibrary: Boolean = false,
    val rearrange: Boolean = false,
    val editDetails: Boolean = false,
    val delete: Boolean = false,
    val addSongs: Boolean = false,
    val exclusions: Boolean = false,
    val libraryPin: Boolean = false,
    val hide: Boolean = false,
    val moveFolder: Boolean = false,
    val renameTag: Boolean = false,
    val deleteTag: Boolean = false,
    val dedupManager: Boolean = false,
    val editRules: Boolean = false,
)

/** The action keys the menu will show for [a], in display order. Pure; used by tests. */
fun playActionKeys(a: PlayActionAvailability): List<String> = buildList {
    if (a.play) add("play")
    if (a.shuffle) add("shuffle")
    if (a.playNext) add("play_next")
    if (a.addToQueue) add("add_to_queue")
    if (a.addToPlaylist) add("add_to_playlist")
    if (a.copyAsPrism) add("copy_as_prism")
    if (a.pinToHome) add("pin_home")
    if (a.changeCover) add("change_cover")
    if (a.download) add("download")
    if (a.keepDownloaded) add("keep_downloaded")
    if (a.share) add("share")
    if (a.copyLink) add("copy_link")
    if (a.toggleLibrary) add("toggle_library")
    if (a.addSongs) add("add_songs")
    if (a.editDetails) add("edit_details")
    if (a.editRules) add("edit_rules")
    if (a.rearrange) add("rearrange")
    if (a.exclusions) add("exclusions")
    if (a.libraryPin) add("library_pin")
    if (a.hide) add("hide")
    if (a.moveFolder) add("move_folder")
    if (a.renameTag) add("rename_tag")
    if (a.deleteTag) add("delete_tag")
    if (a.delete) add("delete")
    if (a.dedupManager) add("dedup_manager")
}

/** What a page's Pin to Home action needs: the pin and the current Home layout. */
data class PlayPinAction(
    val layout: List<com.prism.music.data.prefs.HomeSectionConfig>,
    val config: com.prism.music.data.prefs.HomeSectionConfig,
    val onSetLayout: (List<com.prism.music.data.prefs.HomeSectionConfig>) -> Unit,
    val canTile: Boolean = true,
)

/**
 * Desktop Play Actions menu for collection pages and cards (the phone's PlayActionsSheet, as a dropdown/context menu).
 * Every item appears only when its callback/flag is supplied, so there are no dead actions; Android-only items (share
 * intents, image story cards, home-screen shortcuts, DJ sets when unavailable) are omitted.
 */
@Composable
fun PlayActionsMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onPlay: (() -> Unit)? = null,
    onShuffle: (() -> Unit)? = null,
    onPlayNext: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    onAddToPlaylist: (() -> Unit)? = null,
    onCopyAsPrism: (() -> Unit)? = null,
    pinToHome: PlayPinAction? = null,
    onChangeCover: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    allDownloaded: Boolean = false,
    onToggleKeepDownloaded: (() -> Unit)? = null,
    keptDownloaded: Boolean = false,
    share: ShareTarget? = null,
    onShareDialog: (() -> Unit)? = null,
    copyText: (String) -> Unit = SongLinks::toClipboard,
    onToggleLibrary: (() -> Unit)? = null,
    inLibrary: Boolean = false,
    onRearrange: (() -> Unit)? = null,
    onAddSongs: (() -> Unit)? = null,
    onEditDetails: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onExclusions: (() -> Unit)? = null,
    excluded: Boolean = false,
    libraryPinned: Boolean = false,
    onToggleLibraryPin: (() -> Unit)? = null,
    onHideFromLibrary: (() -> Unit)? = null,
    onMoveToFolder: (() -> Unit)? = null,
    onRenameTag: (() -> Unit)? = null,
    onDeleteTag: (() -> Unit)? = null,
    onEditRules: (() -> Unit)? = null,
    onDedupManager: (() -> Unit)? = null,
    extraActions: List<SongMenuExtra> = emptyList(),
    keepTag: String = "collection_menu_keep",
    editDetailsTag: String = "collection_menu_edit_details",
    deleteTag: String = "collection_menu_delete",
    editDetailsLabel: String? = null,
    deleteLabel: String? = null,
    menuTag: String = "collection_actions_menu",
) {
    val youtubeLinks = LocalAppSettings.current.shareYoutubeLinks
    val link = share?.let { shareLink(it, youtubeLinks) }

    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.testTag(menuTag),
    ) {
        if (onPlay != null) MenuItem(tr(R.string.widget_play), "collection_menu_play", PhoneIcons.named("Play")) {
            onDismiss(); onPlay()
        }
        if (onShuffle != null) MenuItem(tr(R.string.shuffle), "collection_menu_shuffle", PhoneIcons.named("Shuffle")) {
            onDismiss(); onShuffle()
        }
        if (onPlayNext != null) MenuItem(tr(R.string.play_next), "collection_menu_play_next", PhoneIcons.named("PlaylistPlay")) {
            onDismiss(); onPlayNext()
        }
        if (onAddToQueue != null) MenuItem(tr(R.string.add_to_queue), "collection_menu_add_queue", PhoneIcons.named("QueueMusic")) {
            onDismiss(); onAddToQueue()
        }
        if (onAddToPlaylist != null || onCopyAsPrism != null) {
            HorizontalDivider()
            if (onAddToPlaylist != null) MenuItem(tr(R.string.add_to_playlist), "collection_menu_add_to_playlist", PhoneIcons.named("PlaylistAdd")) {
                onDismiss(); onAddToPlaylist()
            }
            if (onCopyAsPrism != null) MenuItem(tr(R.string.save_a_copy_as_a_prism), "collection_menu_copy_as_prism", PhoneIcons.named("Copy")) {
                onDismiss(); onCopyAsPrism()
            }
        }
        if (pinToHome != null || onChangeCover != null || onDownload != null || onToggleKeepDownloaded != null || onToggleLibrary != null) {
            HorizontalDivider()
            if (pinToHome != null) {
                val on = pinToHome.layout.any { it.key == pinToHome.config.key }
                MenuItem(
                    tr(if (on) R.string.unpin_from_home else R.string.pin_to_home),
                    "collection_menu_pin_home",
                    PhoneIcons.named("Pin", filled = on),
                ) {
                    onDismiss()
                    pinToHome.onSetLayout(desktop.ui.screens.OwnSections.togglePin(pinToHome.layout, pinToHome.config))
                }
                if (!on && pinToHome.canTile) MenuItem(
                    tr(R.string.pin_to_home_as_one_tile),
                    "collection_menu_pin_home_tile",
                    PhoneIcons.named("Pin"),
                ) {
                    onDismiss()
                    pinToHome.onSetLayout(desktop.ui.screens.OwnSections.togglePin(pinToHome.layout, pinToHome.config, tile = true))
                }
            }
            if (onChangeCover != null) MenuItem(tr(R.string.change_cover), "collection_menu_change_cover", PhoneIcons.named("Photo")) {
                onDismiss(); onChangeCover()
            }
            if (onDownload != null) MenuItem(
                tr(if (allDownloaded) R.string.remove_downloads else R.string.download_all),
                "collection_menu_download",
                PhoneIcons.named(if (allDownloaded) "Delete" else "Download"),
            ) {
                onDismiss(); onDownload()
            }
            if (onToggleKeepDownloaded != null) MenuItem(
                tr(if (keptDownloaded) R.string.stop_keeping_downloaded else R.string.keep_downloaded),
                keepTag,
                PhoneIcons.named("Download", filled = keptDownloaded),
            ) {
                onDismiss(); onToggleKeepDownloaded()
            }
            if (onToggleLibrary != null) MenuItem(
                tr(if (inLibrary) R.string.remove_from_library else R.string.add_to_library),
                "collection_menu_toggle_library",
                PhoneIcons.named(if (inLibrary) "LibraryAdded" else "LibraryAdd"),
            ) {
                onDismiss(); onToggleLibrary()
            }
        }
        if (share != null) {
            HorizontalDivider()
            if (onShareDialog != null) MenuItem(tr(R.string.share), "collection_menu_share", PhoneIcons.named("Share")) {
                onDismiss(); onShareDialog()
            }
            if (link != null) MenuItem(tr(R.string.copy_link), "collection_menu_copy_link", PhoneIcons.named("Link")) {
                onDismiss(); copyText(link)
            }
        }
        if (onAddSongs != null || onEditDetails != null || onEditRules != null || onRearrange != null ||
            onExclusions != null || onToggleLibraryPin != null || onHideFromLibrary != null || onMoveToFolder != null ||
            onRenameTag != null || onDedupManager != null || onDelete != null || onDeleteTag != null
        ) {
            HorizontalDivider()
            if (onAddSongs != null) MenuItem(tr(R.string.add_songs), "collection_menu_add_songs", PhoneIcons.named("PlaylistAdd")) {
                onDismiss(); onAddSongs()
            }
            if (onEditRules != null) MenuItem(tr(R.string.edit_rules), "collection_menu_edit_rules", PhoneIcons.named("Edit")) {
                onDismiss(); onEditRules()
            }
            if (onEditDetails != null) MenuItem(editDetailsLabel ?: tr(R.string.edit_details), editDetailsTag, PhoneIcons.named("Edit")) {
                onDismiss(); onEditDetails()
            }
            if (onRenameTag != null) MenuItem(tr(R.string.rename), "collection_menu_rename_tag", PhoneIcons.named("Edit")) {
                onDismiss(); onRenameTag()
            }
            if (onRearrange != null) MenuItem(tr(R.string.rearrange_songs), "collection_menu_rearrange", PhoneIcons.named("Sort")) {
                onDismiss(); onRearrange()
            }
            if (onExclusions != null) MenuItem(
                tr(if (excluded) R.string.back_in_my_taste else R.string.leave_out_of_my_taste),
                "collection_menu_exclusions",
                PhoneIcons.named("Block"),
            ) {
                onDismiss(); onExclusions()
            }
            if (onToggleLibraryPin != null) MenuItem(
                tr(if (libraryPinned) R.string.unpin_from_home else R.string.pin_to_home),
                "collection_menu_library_pin",
                PhoneIcons.named("Pin", filled = libraryPinned),
            ) {
                onDismiss(); onToggleLibraryPin()
            }
            if (onHideFromLibrary != null) MenuItem(tr(R.string.hide), "collection_menu_hide_library", PhoneIcons.named("Close")) {
                onDismiss(); onHideFromLibrary()
            }
            if (onMoveToFolder != null) MenuItem(tr(R.string.folder), "collection_menu_move_folder", PhoneIcons.named("PlaylistPlay")) {
                onDismiss(); onMoveToFolder()
            }
            if (onDedupManager != null) MenuItem(tr(R.string.dedup_title), "collection_menu_dedup", PhoneIcons.named("Copy")) {
                onDismiss(); onDedupManager()
            }
            if (onDeleteTag != null) MenuItem(tr(R.string.delete_tag), "collection_menu_delete_tag", PhoneIcons.named("Delete"), danger = true) {
                onDismiss(); onDeleteTag()
            }
            if (onDelete != null) MenuItem(deleteLabel ?: tr(R.string.delete), deleteTag, PhoneIcons.named("Delete"), danger = true) {
                onDismiss(); onDelete()
            }
        }
        if (extraActions.isNotEmpty()) {
            HorizontalDivider()
            extraActions.forEach { extra ->
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (extra.icon != null) Icon(
                                extra.icon, null, Modifier.size(16.dp),
                                tint = if (extra.danger) PrismDesktopTheme.colors.material.error else PrismDesktopTheme.colors.material.onSurfaceVariant,
                            )
                            Text(
                                extra.label,
                                color = if (extra.danger) PrismDesktopTheme.colors.material.error else PrismDesktopTheme.colors.material.onSurface,
                            )
                        }
                    },
                    onClick = {
                        onDismiss()
                        extra.onClick()
                    },
                    modifier = if (extra.tag.isNotEmpty()) Modifier.testTag(extra.tag) else Modifier,
                )
            }
        }
    }
}

@Composable
private fun MenuItem(
    label: String,
    tag: String,
    icon: ImageVector? = null,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    DropdownMenuItem(
        text = { Text(label, color = if (danger) colors.material.error else colors.material.onSurface) },
        leadingIcon = icon?.let { { Icon(it, null, Modifier.size(18.dp), tint = if (danger) colors.material.error else colors.material.onSurfaceVariant) } },
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.testTag(tag),
    )
}
