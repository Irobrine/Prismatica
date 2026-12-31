package desktop.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.model.Song
import com.prism.music.data.model.formatDuration
import com.prism.music.tr
import com.prism.music.ui.components.PrismSheet
import desktop.scan.dedup.DedupController
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The desktop duplicate-songs manager (the phone's DedupSheet): the duplicate groups with their alternatives and
 * metadata (format/bitrate/sample rate, duration, file size), the borderline matches waiting for a decision and the
 * manual scan with its progress. Nothing here edits a song, a file or a playlist: the buttons only write Prism's own
 * pairwise statements, pins and exclusions through [DedupController].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DedupManagerDialog(controller: DedupController, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val groups by controller.groups.collectAsState()
    val suggestions by controller.suggestions.collectAsState()
    val pins by controller.pins.collectAsState()
    val relations by controller.relations.collectAsState()
    val exclusions by controller.exclusions.collectAsState()
    val progress by controller.progress.collectAsState()
    val running by controller.running.collectAsState()
    val outdated by controller.indexOutdated.collectAsState()
    val failed by controller.failedCount.collectAsState()
    // The groups keep stable ids, so a pair may name a song that is not on the current screen. Load every id from
    // the manager's database/known songs so the menu shows titles rather than raw ids.
    val wanted = remember(groups, suggestions) {
        (groups.flatMap { it.members } + suggestions.flatMap { listOf(it.a, it.b) }).distinct()
    }
    val fromSongs by produceState(emptyMap<String, Song>(), wanted, controller) {
        value = if (wanted.isEmpty()) emptyMap() else runCatching { controller.songsById(wanted) }.getOrDefault(emptyMap())
    }
    val known = remember(fromSongs, groups, suggestions) { fromSongs + controller.knownSongs() }
    fun titleOf(id: String): String = known[id]?.title?.takeIf { it.isNotBlank() } ?: tr(R.string.unknown_song)
    var removing by remember { mutableStateOf<Pair<String, String>?>(null) }
    var moving by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf<String?>(null) }
    var merging by remember { mutableStateOf<String?>(null) }

    fun qualityText(id: String): String {
        val info = controller.fileInfo(id)
        val q: Quality = info?.quality ?: controller.qualityOf(id)
        return listOfNotNull(
            info?.format?.takeIf { it.isNotBlank() },
            q.bitrateKbps.takeIf { it > 0 }?.let { tr(R.string.dedup_kbps, it) },
            q.sampleRateHz.takeIf { it > 0 }?.let { tr(R.string.dedup_khz, it / 1000) },
            q.bitDepth.takeIf { it > 0 }?.let { "$it-bit" },
        ).joinToString(" · ")
    }

    fun sizeText(id: String): String? = controller.fileInfo(id)?.sizeBytes?.takeIf { it > 0 }?.let(::formatBytes)

    fun durationText(id: String): String? {
        val song = known[id]
        val sec = song?.durationSec?.takeIf { it > 0 } ?: (controller.fileInfo(id)?.durationMs?.div(1000)?.toInt() ?: 0)
        return sec.takeIf { it > 0 }?.let { formatDuration(it) }
    }

    PrismSheet(onDismiss = onDismiss) { _ ->
        Column(Modifier.padding(bottom = 16.dp).testTag("dedupSheet")) {
            Text(
                tr(R.string.dedup_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = { controller.start() }) { Text(tr(R.string.dedup_scan_now)) }
                if (running) TextButton(onClick = { controller.stop() }) { Text(tr(R.string.stop)) }
            }
            progress?.let { (done, total) ->
                Text(
                    tr(R.string.dedup_scan_progress, done, total),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
            if (running && progress == null) {
                Text(
                    tr(R.string.dedup_scan_running),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
            if (failed > 0 && !running) {
                Text(
                    tr(R.string.d_dedup_failed_files, failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }
            if (outdated && !running) {
                Text(
                    tr(R.string.dedup_index_outdated),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }

            Column(
                Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            ) {
                if (groups.isEmpty() && suggestions.isEmpty() && !running) {
                    Text(
                        tr(R.string.no_song_is_here_twice),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(20.dp),
                    )
                }
                groups.forEach { group ->
                    val rep = controller.representative(group.members) ?: group.members.minOrNull().orEmpty()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
                        Text(
                            if (group.members.size == 1) tr(R.string.dedup_versions_one) else tr(R.string.dedup_versions, group.members.size),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        group.members.sortedBy { it != rep }.forEach { id ->
                            val song = known[id]
                            val isRep = id == rep
                            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text(
                                    titleOf(id),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isRep) FontWeight.Bold else FontWeight.Normal,
                                )
                                val warned = relations.any { it.involves(id) && (it.changedA || it.changedB) }
                                val meta = listOfNotNull(
                                    label(song, isRep).takeIf { it.isNotBlank() },
                                    qualityText(id).takeIf { it.isNotBlank() },
                                    durationText(id),
                                    sizeText(id),
                                )
                                Text(
                                    meta.joinToString(" · ") + if (warned) " · " + tr(R.string.dedup_changed_warning) else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                // Actions wrap under the title instead of squeezing it out of the narrow sheet.
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (isRep) {
                                        TextButton(onClick = { scope.launch { controller.setPin(id, id !in pins) } }) {
                                            Text(tr(R.string.dedup_pin))
                                        }
                                    } else {
                                        TextButton(onClick = { removing = rep to id }) { Text(tr(R.string.dedup_remove)) }
                                        TextButton(onClick = { moving = id }) { Text(tr(R.string.dedup_move)) }
                                        val key = controller.fileKey(id)
                                        if (key != null && key !in exclusions) {
                                            TextButton(onClick = { scope.launch { controller.setExclusion(key, true) } }) {
                                                Text(tr(R.string.dedup_exclude))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { adding = group.id }) { Text(tr(R.string.dedup_add)) }
                            TextButton(onClick = { merging = group.id }) { Text(tr(R.string.dedup_merge)) }
                        }
                    }
                }
                suggestions.forEach { relation ->
                    SuggestionRow(
                        relation = relation,
                        titleOf = ::titleOf,
                        canCompare = controller.canCompare && known[relation.a] != null && known[relation.b] != null,
                        onConfirm = { scope.launch { controller.confirm(it.a, it.b) } },
                        onSeparate = { scope.launch { controller.separate(it.a, it.b) } },
                        onCompare = { r ->
                            val pair = listOfNotNull(known[r.a], known[r.b])
                            if (pair.size == 2) controller.comparePair(pair[0], pair[1])
                        },
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) { Text(tr(R.string.close)) }
            }
        }
    }

    removing?.let { (a, b) ->
        AlertDialog(
            onDismissRequest = { removing = null },
            text = { Text(tr(R.string.dedup_remove)) },
            confirmButton = {
                TextButton(onClick = { scope.launch { controller.separate(a, b) }; removing = null }) {
                    Text(tr(R.string.dedup_remove_permanently))
                }
            },
            dismissButton = {
                TextButton(onClick = { scope.launch { controller.removeMembership(a, b) }; removing = null }) {
                    Text(tr(R.string.dedup_remove_membership))
                }
            },
        )
    }

    moving?.let { id ->
        AlertDialog(
            onDismissRequest = { moving = null },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(tr(R.string.dedup_move), style = MaterialTheme.typography.titleMedium)
                    groups.filter { target -> id !in target.members }.forEach { target ->
                        TextButton(onClick = {
                            val from = groups.firstOrNull { id in it.members }?.members.orEmpty()
                            scope.launch { controller.move(id, from, target.members) }
                            moving = null
                        }) { Text(titleOf(target.members.minOrNull().orEmpty())) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { moving = null }) { Text(tr(R.string.cancel)) } },
        )
    }

    adding?.let { groupId ->
        val members = groups.firstOrNull { it.id == groupId }?.members.orEmpty()
        AlertDialog(
            onDismissRequest = { adding = null },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text(tr(R.string.dedup_add), style = MaterialTheme.typography.titleMedium)
                    known.values.filter { it.id !in members }.take(40).forEach { song ->
                        val other = groups.firstOrNull { song.id in it.members }
                        Text(song.title, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp, start = 12.dp))
                        if (other == null) {
                            TextButton(onClick = {
                                val rep = controller.representative(members) ?: members.minOrNull()
                                if (rep != null) scope.launch { controller.addManual(rep, song.id) }
                                adding = null
                            }) { Text(tr(R.string.dedup_add)) }
                        } else {
                            // Already in another group: a person chooses whether the groups merge or the track moves.
                            TextButton(onClick = {
                                scope.launch { controller.mergeGroups(members, other.members) }
                                adding = null
                            }) { Text(tr(R.string.dedup_merge)) }
                            TextButton(onClick = {
                                scope.launch { controller.move(song.id, other.members, members) }
                                adding = null
                            }) { Text(tr(R.string.dedup_move)) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { adding = null }) { Text(tr(R.string.cancel)) } },
        )
    }

    merging?.let { groupId ->
        AlertDialog(
            onDismissRequest = { merging = null },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(tr(R.string.dedup_merge), style = MaterialTheme.typography.titleMedium)
                    groups.filter { it.id != groupId }.forEach { target ->
                        TextButton(onClick = {
                            val mine = groups.firstOrNull { it.id == groupId }?.members.orEmpty()
                            scope.launch { controller.mergeGroups(mine, target.members) }
                            merging = null
                        }) { Text(titleOf(target.members.minOrNull().orEmpty())) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { merging = null }) { Text(tr(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SuggestionRow(
    relation: Relation,
    titleOf: (String) -> String,
    canCompare: Boolean,
    onConfirm: (Relation) -> Unit,
    onSeparate: (Relation) -> Unit,
    onCompare: (Relation) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(listOf(titleOf(relation.a), titleOf(relation.b)).joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
            Text(
                tr(R.string.dedup_suggested),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (canCompare) TextButton(onClick = { onCompare(relation) }) { Text(tr(R.string.dedup_compare)) }
        TextButton(onClick = { onSeparate(relation) }) { Text(tr(R.string.dedup_separate)) }
        TextButton(onClick = { onConfirm(relation) }) { Text(tr(R.string.dedup_confirm)) }
    }
}

private fun label(song: Song?, representative: Boolean): String = when {
    song == null -> ""
    representative -> tr(R.string.dedup_representative)
    song.isVideo -> tr(R.string.dedup_group)
    else -> song.artistText
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}
