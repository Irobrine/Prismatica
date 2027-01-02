package com.prism.music.ui.player

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.prism.music.R
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.vocab.AnkiCardData
import com.prism.music.data.lyrics.vocab.AnkiExporter
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.launch

sealed interface AnkiExportSource {
    data class Bookmarks(val items: List<VocabBookmarkEntity>) : AnkiExportSource
    data class SongVocab(
        val song: Song,
        val lines: List<LyricLine>,
        val minedWords: List<List<MinableWord>>,
    ) : AnkiExportSource
}

private enum class AnkiExportTarget { ANKIDROID_API, APKG, TSV }

/**
 * Dialog allowing learners to export Japanese vocabulary (either all bookmarked words, or all unique words
 * mined from a song's lyrics, title, artist, and album) via:
 * 1. Direct AnkiDroid ContentProvider API
 * 2. Universal `.apkg` Anki Package file
 * 3. Universal `.tsv` file with Anki import headers
 */
@Composable
fun AnkiExportDialog(
    source: AnkiExportSource,
    onDismiss: () -> Unit,
) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme

    val defaultDeck = remember(source) {
        when (source) {
            is AnkiExportSource.Bookmarks -> listOf(tr(R.string.app_name), tr(R.string.vocab_saved_words)).joinToString("::")
            is AnkiExportSource.SongVocab -> listOf(tr(R.string.app_name), source.song.title.ifBlank { tr(R.string.song) }).joinToString("::")
        }
    }
    val subtitle = remember(source) {
        when (source) {
            is AnkiExportSource.Bookmarks -> tr(R.string.vocab_export_count_bookmarks, source.items.size)
            is AnkiExportSource.SongVocab -> {
                val count = source.minedWords.flatten().map { "${it.lemma}|${it.lemmaReading ?: it.reading}" }.distinct().size
                tr(R.string.vocab_export_count_song, count)
            }
        }
    }

    var deckName by remember(defaultDeck) { mutableStateOf(defaultDeck) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    val ankiInstalled = remember(context) { AnkiExporter.isAnkiDroidInstalled(context) }

    fun runExport(target: AnkiExportTarget) {
        if (busyMessage != null) return
        scope.launch {
            busyMessage = tr(R.string.vocab_export_preparing)
            try {
                val cards: List<AnkiCardData> = when (source) {
                    is AnkiExportSource.Bookmarks -> AnkiExporter.fromBookmarksEnriched(
                        bookmarks = source.items,
                        wordDict = c.japaneseWordDict,
                        pitchDict = c.pitchAccentDict,
                        onProgress = { done, total ->
                            busyMessage = tr(R.string.vocab_export_enriching, done, total)
                        },
                    )
                    is AnkiExportSource.SongVocab -> AnkiExporter.fromSong(
                        song = source.song,
                        lines = source.lines,
                        minedLyrics = source.minedWords,
                        romanizer = c.romanizer,
                        wordDict = c.japaneseWordDict,
                        pitchDict = c.pitchAccentDict,
                        onProgress = { done, total ->
                            busyMessage = tr(R.string.vocab_export_enriching, done, total)
                        },
                    )
                }
                if (cards.isEmpty()) {
                    Toast.makeText(context, tr(R.string.vocab_not_found), Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val finalDeck = deckName.trim().ifBlank { defaultDeck }
                when (target) {
                    AnkiExportTarget.ANKIDROID_API -> {
                        val res = AnkiExporter.exportToAnkiDroid(context, finalDeck, cards)
                        res.onSuccess { count ->
                            Toast.makeText(context, tr(R.string.vocab_export_ankidroid_done, count, finalDeck), Toast.LENGTH_LONG).show()
                            onDismiss()
                        }.onFailure { err ->
                            Toast.makeText(context, tr(R.string.vocab_export_failed, err.message ?: "error"), Toast.LENGTH_LONG).show()
                        }
                    }
                    AnkiExportTarget.APKG -> {
                        val res = AnkiExporter.exportApkgFile(context, finalDeck, cards)
                        res.onSuccess { file ->
                            AnkiExporter.shareExportFile(context, file, "application/octet-stream", tr(R.string.vocab_export_apkg))
                            onDismiss()
                        }.onFailure { err ->
                            Toast.makeText(context, tr(R.string.vocab_export_failed, err.message ?: "error"), Toast.LENGTH_LONG).show()
                        }
                    }
                    AnkiExportTarget.TSV -> {
                        val res = AnkiExporter.exportTsvFile(context, finalDeck, cards)
                        res.onSuccess { file ->
                            AnkiExporter.shareExportFile(context, file, "text/tab-separated-values", tr(R.string.vocab_export_tsv_file))
                            onDismiss()
                        }.onFailure { err ->
                            Toast.makeText(context, tr(R.string.vocab_export_failed, err.message ?: "error"), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } finally {
                busyMessage = null
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            runExport(AnkiExportTarget.ANKIDROID_API)
        } else {
            Toast.makeText(context, tr(R.string.vocab_export_permission_denied), Toast.LENGTH_LONG).show()
        }
    }

    Dialog(
        onDismissRequest = { if (busyMessage == null) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.92f),
            shape = RoundedCornerShape(24.dp),
            color = scheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.vocab_export_anki_title), style = MaterialTheme.typography.titleLarge)
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                    IconButton(onClick = onDismiss, enabled = busyMessage == null) {
                        Icon(PrismIcons.Close, tr(R.string.close), tint = scheme.onSurfaceVariant)
                    }
                }

                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = deckName,
                    onValueChange = { deckName = it },
                    label = { Text(tr(R.string.vocab_export_deck_name)) },
                    singleLine = true,
                    enabled = busyMessage == null,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Spacer(Modifier.height(14.dp))
                if (busyMessage != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(busyMessage!!, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    }
                } else {
                    ExportOptionRow(
                        icon = PrismIcons.Upload,
                        title = tr(R.string.vocab_export_ankidroid),
                        subtitle = if (ankiInstalled) tr(R.string.vocab_export_ankidroid_info) else tr(R.string.vocab_export_ankidroid_missing),
                        enabled = ankiInstalled,
                        onClick = {
                            if (AnkiExporter.hasAnkiDroidPermission(context)) {
                                runExport(AnkiExportTarget.ANKIDROID_API)
                            } else {
                                permissionLauncher.launch(AnkiExporter.ANKIDROID_PERMISSION)
                            }
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    ExportOptionRow(
                        icon = PrismIcons.Download,
                        title = tr(R.string.vocab_export_apkg),
                        subtitle = tr(R.string.vocab_export_apkg_info),
                        enabled = true,
                        onClick = { runExport(AnkiExportTarget.APKG) },
                    )
                    Spacer(Modifier.height(8.dp))
                    ExportOptionRow(
                        icon = PrismIcons.Share,
                        title = tr(R.string.vocab_export_tsv_file),
                        subtitle = tr(R.string.vocab_export_tsv_info),
                        enabled = true,
                        onClick = { runExport(AnkiExportTarget.TSV) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ExportOptionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(scheme.surfaceContainerHighest.copy(alpha = if (enabled) 1f else 0.45f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (enabled) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.5f),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant.copy(alpha = if (enabled) 0.85f else 0.5f),
            )
        }
        if (enabled) {
            Icon(PrismIcons.ChevronRight, null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant.copy(alpha = 0.6f))
        }
    }
}
