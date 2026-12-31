package desktop.ui.offline

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.LocalSection
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.components.PrismChip
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.screens.PrismCheck
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.theme.PrismIcons
import desktop.offline.LocalLibrary
import desktop.offline.LyricsToFiles
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A list's count and its order as a quiet pill (what it's by and an arrow for which way round), which opens
 * [LocalSortSheet] (the phone's SortRow).
 */
@Composable
fun <K> LocalSortRow(
    count: String,
    title: String,
    keys: List<K>,
    order: LocalOrder<K>,
    label: (K) -> String,
    dirs: (K) -> Pair<String, String>,
    onSort: (LocalOrder<K>) -> Unit,
    keyName: (K) -> String,
    modifier: Modifier = Modifier,
    tag: String = LocalFilesTags.SORT,
) {
    var open by remember { mutableStateOf(false) }
    val colors = PrismDesktopTheme.colors
    Row(
        modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = count,
            style = MaterialTheme.typography.labelLarge,
            color = colors.material.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Row(
            Modifier
                .clip(CircleShape)
                .background(colors.tileSurface)
                .clickable(onClickLabel = title) { open = true }
                .padding(start = 12.dp, end = 10.dp, top = 7.dp, bottom = 7.dp)
                .testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(PrismIcons.named("Sort"), null, Modifier.size(17.dp), tint = colors.material.onSurfaceVariant)
            Text(label(order.key), style = MaterialTheme.typography.labelLarge, color = colors.material.onSurface)
            val (usual, other) = dirs(order.key)
            Icon(
                PrismIcons.named(if (order.reversed) "ChevronUp" else "ChevronDown"),
                contentDescription = if (order.reversed) other else usual,
                tint = colors.material.primary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
    if (open) LocalSortSheet(title, keys, order, label, dirs, onSort, keyName, onDismiss = { open = false })
}

/**
 * Choosing an order (the phone's SortSheet): which way round at the top (in the order's own words), then what to order
 * by. Picking one applies it and closes; the way round applies at once.
 */
@Composable
fun <K> LocalSortSheet(
    title: String,
    keys: List<K>,
    order: LocalOrder<K>,
    label: (K) -> String,
    dirs: (K) -> Pair<String, String>,
    onSort: (LocalOrder<K>) -> Unit,
    keyName: (K) -> String,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var shown by remember(order) { mutableStateOf(order) }
    PrismSheet(onDismiss = onDismiss) { close ->
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
            modifier = Modifier.padding(horizontal = 20.dp).testTag(LocalFilesTags.SORT_SHEET),
        )
        val (usual, other) = dirs(shown.key)
        Row(
            Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PrismChip(
                selected = !shown.reversed,
                onClick = {
                    shown = shown.copy(reversed = false)
                    onSort(shown)
                },
                label = usual,
                modifier = Modifier.testTag("${LocalFilesTags.SORT}_dir_usual"),
                icon = PrismIcons.named("ChevronDown"),
            )
            PrismChip(
                selected = shown.reversed,
                onClick = {
                    shown = shown.copy(reversed = true)
                    onSort(shown)
                },
                label = other,
                modifier = Modifier.testTag("${LocalFilesTags.SORT}_dir_other"),
                icon = PrismIcons.named("ChevronUp"),
            )
        }
        keys.forEach { k ->
            val on = k == shown.key
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable {
                        // A new order starts the usual way round; the one already chosen keeps its direction.
                        val next = if (on) shown else LocalOrder(k)
                        shown = next
                        onSort(next)
                        close {}
                    }
                    .padding(horizontal = 20.dp, vertical = 14.dp)
                    .testTag("${LocalFilesTags.SORT}_key_${keyName(k)}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label(k),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (on) FontWeight.Medium else FontWeight.Normal,
                    color = if (on) scheme.primary else scheme.onSurface,
                )
                if (on) Icon(PrismIcons.named("Check"), null, tint = scheme.primary, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

/**
 * Which sections Local files shows, and in what order (#29): tick to show, up/down to move, at least one stays.
 * The "Choose folders" row at the bottom opens the skipped-folders sheet.
 */
@Composable
fun LocalSectionsSheet(
    sections: List<LocalSection>,
    onSectionsChange: (List<LocalSection>) -> Unit,
    onFolders: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    PrismSheet(onDismiss = onDismiss) { close ->
        Text(
            text = tr(R.string.sections),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
            modifier = Modifier.padding(horizontal = 20.dp).testTag(LocalFilesTags.SECTIONS_SHEET),
        )
        Text(
            text = tr(R.string.tick_the_sections_you_want_hold),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 8.dp),
        )
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
            items(sections, key = { "shown_" + it.name }) { s ->
                val at = sections.indexOf(s)
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 2.dp, bottom = 2.dp).testTag(LocalFilesTags.sectionRow(s)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PrismCheck(s in sections, enabled = sections.size > 1, label = s.label) { v ->
                        onSectionsChange(if (v) sections + s else sections - s)
                    }
                    Text(
                        text = s.label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                    )
                    IconButton(
                        onClick = {
                            if (at > 0) onSectionsChange(sections.toMutableList().apply { add(at - 1, removeAt(at)) })
                        },
                        enabled = at > 0,
                        modifier = Modifier.testTag(LocalFilesTags.sectionMove(s, up = true)),
                    ) {
                        Icon(PrismIcons.named("ChevronUp"), tr(R.string.move_up), Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                    }
                    IconButton(
                        onClick = {
                            if (at < sections.lastIndex) onSectionsChange(sections.toMutableList().apply { add(at + 1, removeAt(at)) })
                        },
                        enabled = at < sections.lastIndex,
                        modifier = Modifier.testTag(LocalFilesTags.sectionMove(s, up = false)),
                    ) {
                        Icon(PrismIcons.named("ChevronDown"), tr(R.string.move_down), Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                    }
                }
            }
            items(LocalSection.entries.filter { it !in sections }, key = { "hidden_" + it.name }) { s ->
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 2.dp, bottom = 2.dp).testTag(LocalFilesTags.sectionRow(s)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PrismCheck(false, enabled = true, label = s.label) { v -> if (v) onSectionsChange(sections + s) }
                    Text(
                        text = s.label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .clickable { close(onFolders) }
                .padding(horizontal = 20.dp, vertical = 14.dp)
                .testTag(LocalFilesTags.SECTIONS_FOLDERS),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(PrismIcons.named("Folder"), null, Modifier.size(20.dp), tint = scheme.onSurface)
            Spacer(Modifier.width(16.dp))
            Text(
                text = tr(R.string.choose_folders),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
            )
        }
        Spacer(Modifier.height(20.dp))
    }
}

/**
 * Which folders Local files lists (#207, #249): ticked ones show, and unticking a folder leaves it and everything below
 * it out. Only the list changes: the files stay where they are.
 */
@Composable
fun LocalFoldersSheet(
    counts: Map<String, Int>,
    skips: Set<String>,
    onToggle: (path: String, show: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val rows = remember(counts, skips) { LocalLibrary.folderRows(counts, skips) }
    PrismSheet(onDismiss = onDismiss) { _ ->
        Text(
            text = tr(R.string.folders_in_local_files),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Medium,
            color = scheme.onSurface,
            modifier = Modifier.padding(horizontal = 20.dp).testTag(LocalFilesTags.FOLDERS_SHEET),
        )
        Text(
            text = tr(R.string.untick_a_folder_to_leave_it_out),
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 8.dp),
        )
        if (rows.isEmpty()) {
            Text(
                text = tr(R.string.no_music_files_found),
                style = MaterialTheme.typography.bodyLarge,
                color = scheme.onSurface,
                modifier = Modifier.padding(20.dp),
            )
        } else {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(bottom = 24.dp)) {
                items(rows, key = { it.path.lowercase() }) { r ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp + 16.dp * r.depth.coerceAtMost(4), end = 16.dp)
                            .testTag(LocalFilesTags.folderRow(r.path)),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PrismCheck(!r.skipped, enabled = !r.parentSkipped, label = r.name) { show -> onToggle(r.path, show) }
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = r.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (r.skipped) scheme.onSurfaceVariant else scheme.onSurface,
                            )
                            Text(
                                text = trp(R.plurals.n_songs, r.songs),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Settings → Lyrics & Sing's "Save lyrics into your music files" row, ready to add to the page (the phone's
 * LyricsSingParts row + LyricsToFilesHost): prepares the local/lossless targets, saves through [lyricsToFiles] and
 * reports the counts with [onNotice]. Public so the Settings integration only adds this composable inside its group.
 */
@Composable
fun SaveLyricsIntoMusicFilesRow(
    lyricsToFiles: LyricsToFiles,
    library: LocalLibrary,
    onNotice: (String) -> Unit,
    modifier: Modifier = Modifier,
    tag: String = "settings_save_lyrics_into_files",
) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    Box(modifier.testTag(tag)) {
        LinkRow(
            title = tr(R.string.save_lyrics_into_your_music_files),
            value = tr(R.string.so_other_players_show_them_too),
            info = tr(R.string.synced_lyrics_go_into_your_flac),
            action = true,
            enabled = !running,
        ) {
            scope.launch {
                running = true
                try {
                    val targets = LyricsToFiles.targetsForTracks(library.tracks.value)
                    if (targets.isEmpty()) {
                        onNotice(LyricsToFiles.noFiles())
                        return@launch
                    }
                    LyricsToFiles.preparing(targets.size)?.let(onNotice)
                    val result = withContext(Dispatchers.IO) { lyricsToFiles.save(targets) }
                    onNotice(LyricsToFiles.notice(result))
                } finally {
                    running = false
                }
            }
        }
    }
}

/** One-call batch save for integration code (a Settings row, a menu): targets local files (and explicit lossless ones). */
suspend fun saveLyricsIntoLocalFiles(
    lyricsToFiles: LyricsToFiles,
    library: LocalLibrary,
    songs: List<Song>? = null,
    losslessFileOf: (Song) -> java.io.File? = { null },
): LyricsToFiles.Result = withContext(Dispatchers.IO) {
    lyricsToFiles.save(songs, library, losslessFileOf)
}
