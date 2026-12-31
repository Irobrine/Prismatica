package desktop.anki

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.prism.music.R
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.db.bookmarkKey
import com.prism.music.data.db.graded
import com.prism.music.data.db.isDue
import com.prism.music.data.db.isMastered
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.ui.components.ActionSheet
import com.prism.music.ui.components.PrismChip
import com.prism.music.ui.player.AnkiExportSource
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.io.File
import java.net.URLEncoder

/** Test seam for the desktop's AWT save dialog. Set [pickSave] in tests (or to show a different chooser). */
object AnkiFilePicker {
    @Volatile var pickSave: ((title: String, suggestedName: String) -> File?)? = null

    fun save(title: String, suggestedName: String): File? {
        pickSave?.let { return it(title, suggestedName) }
        if (GraphicsEnvironment.isHeadless()) return null
        fun open(): File? {
            val owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow as? Frame
            val dialog = FileDialog(owner, title, FileDialog.SAVE)
            dialog.file = suggestedName
            dialog.isVisible = true
            val name = dialog.file ?: return null
            val dir = dialog.directory
            return if (dir != null) File(dir, name) else File(name)
        }
        return if (javax.swing.SwingUtilities.isEventDispatchThread()) open() else {
            var result: Result<File?>? = null
            javax.swing.SwingUtilities.invokeAndWait { result = runCatching { open() } }
            checkNotNull(result).getOrThrow()
        }
    }
}

private object DesktopVocabUi {
    fun post(text: String) = android.widget.ToastSink.post(text)

    fun copyText(text: String) {
        if (GraphicsEnvironment.isHeadless()) return
        runCatching {
            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
            post(tr(R.string.vocab_copied))
        }
    }

    fun openJisho(word: String) {
        if (GraphicsEnvironment.isHeadless()) return
        runCatching {
            val url = "https://jisho.org/word/${URLEncoder.encode(word, "UTF-8")}"
            java.awt.Desktop.getDesktop().browse(java.net.URI(url))
        }
    }
}

/**
 * Desktop Anki export dialog (B13): choose the source (this song's words or saved bookmarks when opened from a song),
 * edit the deck name, see word count and enrichment progress, then save an `.apkg` or `.tsv` through a guarded AWT save
 * dialog. There is deliberately no AnkiDroid option (it is the phone's ContentProvider API).
 */
@Composable
internal fun DesktopAnkiExportDialog(
    source: AnkiExportSource,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit = { android.widget.ToastSink.post(it) },
) {
    val c = LocalContainer.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val savedBookmarks by c.vocabBookmarks.allFlow().collectAsState(initial = emptyList())

    var useBookmarks by remember(source) {
        mutableStateOf(source is AnkiExportSource.Bookmarks)
    }
    val activeSource: AnkiExportSource = when {
        source is AnkiExportSource.Bookmarks -> source
        useBookmarks -> AnkiExportSource.Bookmarks(savedBookmarks)
        else -> source
    }

    val defaultDeck = remember(source) {
        when (source) {
            is AnkiExportSource.Bookmarks -> listOf(tr(R.string.app_name), tr(R.string.vocab_saved_words)).joinToString("::")
            is AnkiExportSource.SongVocab -> listOf(tr(R.string.app_name), source.song.title.ifBlank { tr(R.string.song) }).joinToString("::")
        }
    }
    val subtitle = when (val active = activeSource) {
        is AnkiExportSource.Bookmarks -> tr(R.string.vocab_export_count_bookmarks, active.items.size)
        is AnkiExportSource.SongVocab -> {
            val count = active.minedWords.flatten()
                .map { "${it.lemma}|${it.lemmaReading ?: it.reading}" }
                .distinct().size
            tr(R.string.vocab_export_count_song, count)
        }
    }

    var deckName by remember(defaultDeck) { mutableStateOf(defaultDeck) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    fun runExport(asApkg: Boolean) {
        if (busyMessage != null) return
        val chosenSource = activeSource
        val finalDeck = deckName.trim().ifBlank { defaultDeck }
        scope.launch {
            busyMessage = tr(R.string.vocab_export_preparing)
            errorText = null
            try {
                val cards: List<AnkiCardData> = when (chosenSource) {
                    is AnkiExportSource.Bookmarks -> AnkiExporter.fromBookmarks(chosenSource.items)
                    is AnkiExportSource.SongVocab -> AnkiExporter.fromSong(
                        song = chosenSource.song,
                        lines = chosenSource.lines,
                        minedLyrics = chosenSource.minedWords,
                        dictionary = DesktopVocabDictionary.shared,
                        pitchDict = NoPitchDictionary,
                        onProgress = { done, total ->
                            busyMessage = tr(R.string.vocab_export_enriching, done, total)
                        },
                    )
                }
                if (cards.isEmpty()) {
                    val msg = tr(R.string.vocab_not_found)
                    errorText = msg
                    onMessage(msg)
                    return@launch
                }
                val title = tr(if (asApkg) R.string.vocab_export_apkg else R.string.vocab_export_tsv_file)
                val ext = if (asApkg) "apkg" else "tsv"
                val chosenFile = AnkiFilePicker.save(title, AnkiExporter.defaultFileName(finalDeck, ext)) ?: return@launch
                val file = AnkiExporter.ensureExtension(chosenFile, ext)
                withContext(Dispatchers.IO) {
                    if (asApkg) AnkiExporter.exportApkg(finalDeck, cards, file)
                    else AnkiExporter.exportTsv(finalDeck, cards, file)
                }
                onMessage("$title: ${file.name}")
                onDismiss()
            } catch (e: Exception) {
                val msg = tr(R.string.vocab_export_failed, e.message ?: "error")
                errorText = msg
                onMessage(msg)
            } finally {
                busyMessage = null
            }
        }
    }

    Dialog(
        onDismissRequest = { if (busyMessage == null) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.widthIn(min = 360.dp, max = 500.dp).padding(24.dp).testTag("anki_export_dialog"),
            shape = RoundedCornerShape(24.dp),
            color = scheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.vocab_export_anki_title), style = MaterialTheme.typography.titleLarge)
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                    IconButton(onClick = onDismiss, enabled = busyMessage == null) {
                        Icon(PrismIcons.Close, tr(R.string.close), tint = scheme.onSurfaceVariant)
                    }
                }

                // Source selection: a song export can also export the saved bookmarks (and back).
                if (source is AnkiExportSource.SongVocab && busyMessage == null) {
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrismChip(
                            selected = !useBookmarks,
                            onClick = { useBookmarks = false; errorText = null },
                            label = tr(R.string.vocab_song_words),
                            icon = PrismIcons.Bookmark,
                        )
                        PrismChip(
                            selected = useBookmarks,
                            onClick = { useBookmarks = true; errorText = null },
                            label = tr(R.string.vocab_saved_words_count, savedBookmarks.size),
                            icon = PrismIcons.Search,
                        )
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
                    modifier = Modifier.fillMaxWidth().testTag("anki_export_deck_name"),
                )

                Spacer(Modifier.height(14.dp))
                errorText?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag("anki_export_error"),
                    )
                }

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
                        icon = PrismIcons.Download,
                        title = tr(R.string.vocab_export_apkg),
                        subtitle = tr(R.string.vocab_export_apkg_info),
                        enabled = true,
                        modifier = Modifier.testTag("anki_export_apkg"),
                        onClick = { runExport(asApkg = true) },
                    )
                    Spacer(Modifier.height(8.dp))
                    ExportOptionRow(
                        icon = PrismIcons.Share,
                        title = tr(R.string.vocab_export_tsv_file),
                        subtitle = tr(R.string.vocab_export_tsv_info),
                        enabled = true,
                        modifier = Modifier.testTag("anki_export_tsv"),
                        onClick = { runExport(asApkg = false) },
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
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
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

/** Desktop word dictionary sheet: lookup, bookmark toggle/mastery, copy, open in Jisho and saved-words entry. */
@Composable
internal fun DesktopVocabWordSheet(
    initialWord: MinableWord,
    contextLine: String,
    song: Song,
    lineTimeMs: Long? = null,
    onDismiss: () -> Unit,
) {
    val c = LocalContainer.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme

    var currentWord by remember(initialWord) { mutableStateOf(initialWord) }
    var lookup by remember(currentWord) { mutableStateOf<VocabLookup?>(null) }
    var loading by remember(currentWord) { mutableStateOf(true) }
    var showSavedWords by remember { mutableStateOf(false) }
    val bookmarks by c.vocabBookmarks.allFlow().collectAsState(initial = emptyList())

    LaunchedEffect(currentWord) {
        loading = true
        lookup = withContext(Dispatchers.IO) {
            runCatching { DesktopVocabDictionary.shared.lookup(currentWord) }.getOrNull()
        }
        loading = false
    }

    if (showSavedWords) {
        DesktopSavedVocabSheet(
            artUrl = song.thumbnail,
            onPickWord = { saved ->
                showSavedWords = false
                currentWord = MinableWord(
                    id = saved.id,
                    surface = saved.surface,
                    dictionaryForm = saved.lemma,
                    reading = saved.reading,
                    start = 0,
                    end = saved.surface.length,
                    lemma = saved.lemma,
                    normalizedForm = saved.lemma,
                    lemmaReading = saved.reading,
                    pos = saved.partOfSpeech,
                )
            },
            onDismiss = { showSavedWords = false },
        )
        return
    }

    val topEntry = lookup?.entries?.firstOrNull()
    val displayHeadword = topEntry?.headword ?: currentWord.lemma.ifBlank { currentWord.surface }
    val displayReading = topEntry?.reading ?: currentWord.lemmaReading ?: currentWord.reading
    val bookmarkId = bookmarkKey(displayHeadword, displayReading)
    val existingBookmark = bookmarks.firstOrNull { it.id == bookmarkId }
        ?: bookmarks.firstOrNull { it.id == bookmarkKey(currentWord.lemma, currentWord.lemmaReading ?: currentWord.reading) }
        ?: bookmarks.firstOrNull { it.id == bookmarkKey(currentWord.lemma, currentWord.reading) }
    val isBookmarked = existingBookmark != null

    fun toggleBookmark() {
        scope.launch {
            if (existingBookmark != null) {
                c.vocabBookmarks.delete(existingBookmark.id)
            } else {
                val summary = topEntry?.senses?.firstOrNull()?.glosses?.take(3)?.joinToString("; ").orEmpty()
                val pos = topEntry?.senses?.firstOrNull()?.partsOfSpeech?.firstOrNull() ?: currentWord.pos
                c.vocabBookmarks.put(
                    VocabBookmarkEntity(
                        id = bookmarkId,
                        lemma = displayHeadword,
                        surface = currentWord.surface,
                        reading = displayReading,
                        meaning = summary,
                        partOfSpeech = pos,
                        jlpt = topEntry?.jlpt,
                        pitchAccent = null,
                        contextLine = contextLine,
                        songId = song.id,
                        songTitle = song.title,
                        songArtist = song.artistText,
                    ),
                )
            }
        }
    }

    fun toggleMastered() {
        val existing = existingBookmark ?: return
        scope.launch {
            val nextMastery = if (existing.isMastered) VocabBookmarkEntity.MASTERY_LEARNING else VocabBookmarkEntity.MASTERY_MASTERED
            c.vocabBookmarks.updateReview(existing.id, nextMastery, existing.reviewCount, existing.nextReviewAt)
        }
    }

    ActionSheet(song.thumbnail, onDismiss) { _ ->
        Column(Modifier.fillMaxWidth().testTag("vocab_word_sheet").padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(
                        displayHeadword,
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = scheme.onSurface,
                    )
                    if (displayReading.isNotBlank() && displayReading != displayHeadword) {
                        Text(displayReading, style = MaterialTheme.typography.titleMedium, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
                    }
                    if (currentWord.surface.isNotBlank() && currentWord.surface != displayHeadword) {
                        val conj = currentWord.conjugation?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                        Text(
                            tr(R.string.vocab_conjugated_from, currentWord.surface) + conj,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.85f),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                IconButton(onClick = ::toggleBookmark, modifier = Modifier.testTag("vocab_word_bookmark")) {
                    Icon(
                        imageVector = PrismIcons.named("Bookmark", filled = isBookmarked),
                        contentDescription = if (isBookmarked) tr(R.string.vocab_bookmarked) else tr(R.string.vocab_bookmark),
                        tint = if (isBookmarked) scheme.primary else scheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (topEntry?.isCommon == true) VocabBadge(tr(R.string.vocab_common), scheme.primaryContainer, scheme.onPrimaryContainer)
                topEntry?.jlpt?.let { VocabBadge("JLPT $it", scheme.secondaryContainer, scheme.onSecondaryContainer) }
                existingBookmark?.let { bm ->
                    val statusLabel = when {
                        bm.isMastered -> tr(R.string.vocab_status_mastered)
                        bm.mastery == VocabBookmarkEntity.MASTERY_REVIEWING -> tr(R.string.vocab_status_reviewing)
                        else -> tr(R.string.vocab_status_learning)
                    }
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (bm.isMastered) Color(0xFF4CAF50) else scheme.onPrimaryContainer,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (bm.isMastered) Color(0xFF4CAF50).copy(alpha = 0.2f) else scheme.primaryContainer)
                            .clickable { toggleMastered() }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                lookup?.source?.let { VocabBadge(tr(R.string.vocab_source_jisho), scheme.surfaceContainerHighest, scheme.onSurfaceVariant) }
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrismChip(
                    selected = isBookmarked,
                    onClick = ::toggleBookmark,
                    label = if (isBookmarked) tr(R.string.vocab_bookmarked) else tr(R.string.vocab_bookmark),
                    icon = PrismIcons.named("Bookmark", filled = isBookmarked),
                )
                if (lineTimeMs != null) {
                    PrismChip(
                        selected = false,
                        onClick = { c.player.seekToLyric(lineTimeMs) },
                        label = tr(R.string.vocab_replay_line),
                        icon = PrismIcons.Replay,
                    )
                }
                PrismChip(
                    selected = false,
                    onClick = {
                        val topGloss = topEntry?.senses?.firstOrNull()?.glosses?.take(3)?.joinToString("; ").orEmpty()
                        val clip = buildString {
                            append(displayHeadword)
                            if (displayReading.isNotBlank() && displayReading != displayHeadword) append(" ($displayReading)")
                            if (topGloss.isNotBlank()) append(" — $topGloss")
                        }
                        DesktopVocabUi.copyText(clip)
                    },
                    label = tr(R.string.vocab_copy),
                    icon = PrismIcons.Copy,
                )
                PrismChip(
                    selected = false,
                    onClick = { DesktopVocabUi.openJisho(displayHeadword) },
                    label = tr(R.string.vocab_open_jisho),
                    icon = PrismIcons.OpenInNew,
                )
                PrismChip(
                    selected = false,
                    onClick = { showSavedWords = true },
                    label = if (bookmarks.isNotEmpty()) tr(R.string.vocab_saved_words_count, bookmarks.size) else tr(R.string.vocab_saved_words),
                    icon = PrismIcons.Search,
                )
            }

            if (contextLine.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(scheme.surfaceContainerHigh).padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(tr(R.string.vocab_in_this_lyric), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Text(contextLine, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
                }
            }

            Spacer(Modifier.height(14.dp))
            when {
                loading || lookup == null -> Row(
                    Modifier.fillMaxWidth().padding(vertical = 20.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(tr(R.string.vocab_looking_up), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                lookup!!.entries.isEmpty() -> Column(Modifier.padding(vertical = 12.dp)) {
                    Text(tr(R.string.vocab_not_found), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Offline JMdict, KANJIDIC2 and Kanjium data aren't bundled on desktop yet; definitions are looked up online from Jisho when available.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.75f),
                    )
                }
                else -> {
                    Text(tr(R.string.vocab_definitions), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                    Spacer(Modifier.height(6.dp))
                    lookup!!.entries.take(3).forEachIndexed { entryIdx, entry ->
                        if (entryIdx > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = scheme.onSurface.copy(alpha = 0.08f))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${entry.headword} (${entry.reading})",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = scheme.onSurface,
                            )
                        }
                        entry.senses.forEachIndexed { idx, sense ->
                            if (idx > 0) Spacer(Modifier.height(4.dp))
                            val pos = sense.partsOfSpeech.take(4).joinToString(" · ")
                            if (pos.isNotBlank() || sense.tags.isNotEmpty()) {
                                Text(
                                    listOf(pos, sense.tags.take(3).joinToString(" · ")).filter { it.isNotBlank() }.joinToString("  "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.primary,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                            Text(
                                "${idx + 1}. ${sense.glosses.joinToString("; ")}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurface,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        val forms = (entry.otherForms + entry.otherReadings).distinct().take(6)
                        if (forms.isNotEmpty()) {
                            Text(
                                "${tr(R.string.vocab_other_forms)}: ${forms.joinToString(" · ")}",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private enum class SavedVocabFilter { ALL, DUE, LEARNING, MASTERED }

/** Desktop saved-words sheet: filter/search, flashcard review, delete/copy, pick a word, and export to Anki. */
@Composable
internal fun DesktopSavedVocabSheet(
    artUrl: String?,
    onPickWord: (VocabBookmarkEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalContainer.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme

    val bookmarks by c.vocabBookmarks.allFlow().collectAsState(initial = emptyList())
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(SavedVocabFilter.ALL) }
    var flashcardDeck by remember { mutableStateOf<List<VocabBookmarkEntity>?>(null) }
    var exportBookmarks by remember { mutableStateOf<List<VocabBookmarkEntity>?>(null) }

    val now = remember(bookmarks) { System.currentTimeMillis() }
    val dueCount = remember(bookmarks, now) { bookmarks.count { it.isDue(now) } }
    val filtered = remember(bookmarks, query, filter, now) {
        val byFilter = when (filter) {
            SavedVocabFilter.ALL -> bookmarks
            SavedVocabFilter.DUE -> bookmarks.filter { it.isDue(now) }
            SavedVocabFilter.LEARNING -> bookmarks.filter { !it.isMastered }
            SavedVocabFilter.MASTERED -> bookmarks.filter { it.isMastered }
        }
        val q = query.trim().lowercase()
        if (q.isEmpty()) byFilter
        else byFilter.filter {
            it.lemma.lowercase().contains(q) ||
                it.reading.lowercase().contains(q) ||
                it.meaning.lowercase().contains(q) ||
                it.songTitle.lowercase().contains(q)
        }
    }

    val deck = flashcardDeck
    if (deck != null) {
        VocabFlashcardDialog(
            deck = deck,
            onGrade = { card, grade ->
                val updated = card.graded(grade)
                scope.launch {
                    c.vocabBookmarks.updateReview(updated.id, updated.mastery, updated.reviewCount, updated.nextReviewAt)
                }
            },
            onDismiss = { flashcardDeck = null },
        )
        return
    }
    val exporting = exportBookmarks
    if (exporting != null) {
        DesktopAnkiExportDialog(
            source = AnkiExportSource.Bookmarks(exporting),
            onDismiss = { exportBookmarks = null },
        )
        return
    }

    ActionSheet(artUrl, onDismiss) { _ ->
        Column(Modifier.fillMaxWidth().testTag("vocab_saved_sheet").padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.vocab_saved_words), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (bookmarks.isNotEmpty()) {
                    Text(
                        tr(R.string.vocab_saved_words_count, bookmarks.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            if (bookmarks.isEmpty()) {
                Text(
                    tr(R.string.vocab_saved_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 20.dp),
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val studyCards = remember(bookmarks, now) {
                        bookmarks.filter { it.isDue(now) }.ifEmpty { bookmarks.filter { !it.isMastered } }.ifEmpty { bookmarks }
                    }
                    PrismChip(
                        selected = true,
                        onClick = { flashcardDeck = studyCards },
                        label = "${tr(R.string.vocab_study_flashcards)} (${studyCards.size})",
                        icon = PrismIcons.Play,
                    )
                    PrismChip(
                        selected = false,
                        onClick = { exportBookmarks = filtered.ifEmpty { bookmarks } },
                        label = tr(R.string.vocab_export_anki_title),
                        icon = PrismIcons.Upload,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PrismChip(filter == SavedVocabFilter.ALL, { filter = SavedVocabFilter.ALL }, tr(R.string.vocab_filter_all))
                    PrismChip(filter == SavedVocabFilter.DUE, { filter = SavedVocabFilter.DUE }, tr(R.string.vocab_filter_due, dueCount))
                    PrismChip(filter == SavedVocabFilter.LEARNING, { filter = SavedVocabFilter.LEARNING }, tr(R.string.vocab_status_learning))
                    PrismChip(filter == SavedVocabFilter.MASTERED, { filter = SavedVocabFilter.MASTERED }, tr(R.string.vocab_status_mastered))
                }
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(tr(R.string.vocab_search_saved)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(scheme.surfaceContainerHigh),
                ) {
                    filtered.forEachIndexed { idx, item ->
                        if (idx > 0) HorizontalDivider(Modifier.padding(start = 14.dp), color = scheme.onSurface.copy(alpha = 0.08f))
                        Row(
                            Modifier.fillMaxWidth().clickable { onPickWord(item) }.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(item.lemma, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = scheme.onSurface)
                                    if (item.reading.isNotBlank() && item.reading != item.lemma) {
                                        Spacer(Modifier.width(8.dp))
                                        Text(item.reading, style = MaterialTheme.typography.bodyMedium, color = scheme.primary)
                                    }
                                    if (item.isMastered) {
                                        Spacer(Modifier.width(6.dp))
                                        Icon(PrismIcons.CheckCircle, null, Modifier.size(14.dp), tint = Color(0xFF4CAF50))
                                    }
                                    item.jlpt?.let {
                                        Spacer(Modifier.width(6.dp))
                                        VocabBadge("N${it.removePrefix("N")}", scheme.secondaryContainer, scheme.onSecondaryContainer)
                                    }
                                }
                                if (item.meaning.isNotBlank()) {
                                    Text(
                                        item.meaning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                                if (item.songTitle.isNotBlank()) {
                                    Text(
                                        item.songTitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                            IconButton(onClick = {
                                DesktopVocabUi.copyText("${item.lemma} (${item.reading}) — ${item.meaning}")
                            }) {
                                Icon(PrismIcons.Copy, tr(R.string.vocab_copy), Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { scope.launch { c.vocabBookmarks.delete(item.id) } }) {
                                Icon(PrismIcons.Delete, tr(R.string.remove), Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Flashcard review over saved words with the phone's Leitner schedule (Again / Good / Mastered). */
@Composable
private fun VocabFlashcardDialog(
    deck: List<VocabBookmarkEntity>,
    onGrade: (VocabBookmarkEntity, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var index by remember { mutableIntStateOf(0) }
    var revealed by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.widthIn(min = 360.dp, max = 500.dp).padding(24.dp).testTag("vocab_flashcard_dialog"),
            shape = RoundedCornerShape(24.dp),
            color = scheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (index < deck.size) tr(R.string.vocab_flashcard_progress, index + 1, deck.size) else tr(R.string.vocab_study_flashcards),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(PrismIcons.Close, tr(R.string.close), tint = scheme.onSurfaceVariant)
                    }
                }
                if (index >= deck.size) {
                    Spacer(Modifier.height(24.dp))
                    Icon(PrismIcons.CheckCircle, null, Modifier.size(48.dp), tint = Color(0xFF4CAF50))
                    Spacer(Modifier.height(12.dp))
                    Text(tr(R.string.vocab_flashcard_done), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(20.dp))
                    Button(onClick = onDismiss) { Text(tr(R.string.close)) }
                } else {
                    val card = deck[index]
                    Spacer(Modifier.height(12.dp))
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(scheme.surfaceContainerHighest)
                            .clickable { revealed = !revealed }
                            .padding(horizontal = 20.dp, vertical = 24.dp),
                    ) {
                        Text(
                            text = card.lemma,
                            style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                            color = scheme.onSurface,
                            textAlign = TextAlign.Center,
                        )
                        if (card.contextLine.isNotBlank()) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = card.contextLine,
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (revealed) {
                            Spacer(Modifier.height(16.dp))
                            HorizontalDivider(color = scheme.onSurface.copy(alpha = 0.1f))
                            Spacer(Modifier.height(14.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(card.reading, style = MaterialTheme.typography.titleLarge, color = scheme.primary)
                                card.pitchAccent?.takeIf { it.isNotBlank() }?.let { pa ->
                                    VocabBadge(pa, scheme.tertiaryContainer, scheme.onTertiaryContainer)
                                }
                            }
                            if (card.meaning.isNotBlank()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = card.meaning,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = scheme.onSurface,
                                    textAlign = TextAlign.Center,
                                )
                            }
                            if (card.songTitle.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(card.songTitle, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant.copy(alpha = 0.7f))
                            }
                        } else {
                            Spacer(Modifier.height(16.dp))
                            Text(tr(R.string.vocab_flashcard_tap_reveal), style = MaterialTheme.typography.labelMedium, color = scheme.primary)
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    if (revealed) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { onGrade(card, 0); revealed = false; index++ },
                                modifier = Modifier.weight(1f),
                            ) { Text(tr(R.string.vocab_flashcard_again)) }
                            FilledTonalButton(
                                onClick = { onGrade(card, 1); revealed = false; index++ },
                                modifier = Modifier.weight(1f),
                            ) { Text(tr(R.string.vocab_flashcard_good)) }
                            Button(
                                onClick = { onGrade(card, 2); revealed = false; index++ },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4CAF50)),
                                modifier = Modifier.weight(1f),
                            ) { Text(tr(R.string.vocab_flashcard_mastered)) }
                        }
                    }
                }
            }
        }
    }
}

private data class SongVocabItem(
    val word: MinableWord,
    val contextLine: String,
    val lineTimeMs: Long?,
    val count: Int,
)

/** Desktop song vocabulary summary: unique words sorted by occurrences, with word-sheet and Anki export callbacks. */
@Composable
internal fun DesktopSongVocabSheet(
    lines: List<LyricLine>,
    minedWords: List<List<MinableWord>>,
    synced: Boolean,
    song: Song,
    bookmarkedIds: Set<String>,
    masteredIds: Set<String>,
    onPickWord: (word: MinableWord, contextLine: String, lineTimeMs: Long?) -> Unit,
    onExportAnki: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val uniqueWords = remember(lines, minedWords, synced) {
        val grouped = LinkedHashMap<String, SongVocabItem>()
        minedWords.forEachIndexed { lineIdx, words ->
            val line = lines.getOrNull(lineIdx) ?: return@forEachIndexed
            val timeMs = line.timeMs.takeIf { synced }
            for (w in words) {
                val key = "${w.lemma}|${w.lemmaReading ?: w.reading}"
                val prev = grouped[key]
                grouped[key] = if (prev == null) SongVocabItem(w, line.text, timeMs, 1) else prev.copy(count = prev.count + 1)
            }
        }
        grouped.values.sortedWith(compareByDescending<SongVocabItem> { it.count }.thenByDescending { it.word.kanjiList.size })
    }

    ActionSheet(song.thumbnail, onDismiss) { _ ->
        Column(Modifier.fillMaxWidth().testTag("vocab_song_sheet").padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(R.string.vocab_song_words), style = MaterialTheme.typography.titleLarge)
                    Text(
                        tr(R.string.vocab_song_words_count, uniqueWords.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                val export = onExportAnki
                if (export != null && uniqueWords.isNotEmpty()) {
                    PrismChip(
                        selected = true,
                        onClick = export,
                        label = tr(R.string.vocab_export_song_button),
                        icon = PrismIcons.Upload,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(scheme.surfaceContainerHigh)) {
                uniqueWords.forEachIndexed { idx, item ->
                    if (idx > 0) HorizontalDivider(Modifier.padding(start = 14.dp), color = scheme.onSurface.copy(alpha = 0.08f))
                    val mastered = isWordBookmarked(item.word, masteredIds)
                    val saved = !mastered && isWordBookmarked(item.word, bookmarkedIds)
                    Row(
                        Modifier.fillMaxWidth().clickable { onPickWord(item.word, item.contextLine, item.lineTimeMs) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    item.word.lemma,
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = scheme.onSurface,
                                )
                                val reading = item.word.lemmaReading ?: item.word.reading
                                if (reading.isNotBlank() && reading != item.word.lemma) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(reading, style = MaterialTheme.typography.bodyMedium, color = scheme.primary)
                                }
                                if (mastered) {
                                    Spacer(Modifier.width(6.dp))
                                    Icon(PrismIcons.CheckCircle, null, Modifier.size(14.dp), tint = Color(0xFF4CAF50))
                                } else if (saved) {
                                    Spacer(Modifier.width(6.dp))
                                    Icon(PrismIcons.named("Bookmark", filled = true), null, Modifier.size(14.dp), tint = scheme.primary)
                                }
                            }
                            if (item.contextLine.isNotBlank()) {
                                Text(
                                    item.contextLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                        if (item.count > 1) {
                            VocabBadge(tr(R.string.vocab_occurrences, item.count), scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
                            Spacer(Modifier.width(6.dp))
                        }
                        Icon(PrismIcons.ChevronRight, null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant.copy(alpha = 0.5f))
                    }
                }
            }
        }
    }
}

@Composable
private fun VocabBadge(text: String, bg: Color, fg: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
        color = fg,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
