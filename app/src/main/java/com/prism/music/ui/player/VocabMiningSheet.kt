package com.prism.music.ui.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.prism.music.R
import com.prism.music.data.ModelStore
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.isKanji
import com.prism.music.data.lyrics.roman.Kana
import com.prism.music.data.lyrics.vocab.DictSource
import com.prism.music.data.lyrics.vocab.KanjiInfo
import com.prism.music.data.lyrics.vocab.KanjiSource
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.lyrics.vocab.PitchAccentInfo
import com.prism.music.data.lyrics.vocab.WordEntry
import com.prism.music.data.lyrics.vocab.WordLookupResult
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.ui.components.ActionSheet
import com.prism.music.ui.components.PrismChip
import com.prism.music.ui.components.pane
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.Locale

/**
 * Interactive Japanese word dictionary bottom sheet opened when tapping an underlined word in lyrics.
 * Supports bookmarking with SRS mastery status, Tokyo pitch accent contour graph (Kanjium),
 * step-by-step grammar breakdown, line replay & pause/play, Japanese TTS pronunciation, copying,
 * Jisho lookup, offline dictionary downloads, Saved Words / Flashcard Review, and tappable kanji pop-up.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VocabWordSheet(
    initialWord: MinableWord,
    contextLine: String,
    song: Song,
    lineTimeMs: Long? = null,
    onDismiss: () -> Unit,
) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val ui = LocalUi.current

    var currentWord by remember(initialWord) { mutableStateOf(initialWord) }
    var lookup by remember(currentWord) { mutableStateOf<WordLookupResult?>(null) }
    var pitches by remember(currentWord) { mutableStateOf<List<PitchAccentInfo>>(emptyList()) }
    var loading by remember(currentWord) { mutableStateOf(true) }
    var selectedKanji by remember { mutableStateOf<Char?>(null) }
    var showSavedWords by remember { mutableStateOf(false) }

    val modelStates by c.models.states.collectAsState()
    val indexingDict by c.japaneseWordDict.indexing.collectAsState()
    val isPlaying by c.player.isPlaying.collectAsState()
    val allBookmarks by remember { c.vocabBookmarks.allFlow() }.collectAsState(emptyList())
    val bookmarkedById = remember(allBookmarks) { allBookmarks.associateBy { it.id } }
    val jmdictState = modelStates[ModelStore.Model.JMDICT] ?: ModelStore.State.Missing
    val pitchState = modelStates[ModelStore.Model.PITCH_ACCENT] ?: ModelStore.State.Missing

    // Japanese Text-to-Speech for word pronunciation
    var ttsReady by remember { mutableStateOf(false) }
    val tts = remember {
        var instance: TextToSpeech? = null
        instance = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = instance?.setLanguage(Locale.JAPANESE)
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
        instance
    }
    DisposableEffect(Unit) {
        onDispose { runCatching { tts.stop(); tts.shutdown() } }
    }

    LaunchedEffect(currentWord, jmdictState == ModelStore.State.Ready) {
        loading = true
        lookup = runCatching { c.japaneseWordDict.lookup(currentWord) }.getOrNull()
        loading = false
    }

    val topEntry = lookup?.entries?.firstOrNull()
    val displayHeadword = topEntry?.headword ?: currentWord.lemma.ifBlank { currentWord.surface }
    val displayReading = topEntry?.reading ?: currentWord.lemmaReading ?: currentWord.reading
    val displayRomaji = topEntry?.romaji ?: Kana.romanize(Kana.toKatakana(displayReading)).lowercase()

    LaunchedEffect(displayHeadword, displayReading, pitchState == ModelStore.State.Ready) {
        pitches = if (pitchState == ModelStore.State.Ready) {
            runCatching { c.pitchAccentDict.lookup(displayHeadword, displayReading) }.getOrDefault(emptyList())
        } else emptyList()
    }

    val bookmarkId = VocabBookmarkEntity.key(displayHeadword, displayReading)
    val existingBookmark = bookmarkedById[bookmarkId]
        ?: bookmarkedById[VocabBookmarkEntity.key(currentWord.lemma, currentWord.lemmaReading ?: currentWord.reading)]
        ?: bookmarkedById[VocabBookmarkEntity.key(currentWord.lemma, currentWord.reading)]
    val isBookmarked = existingBookmark != null

    val kanjiChars = remember(displayHeadword, currentWord) {
        val seen = LinkedHashSet<Char>()
        for (ch in displayHeadword) {
            if (isKanji(ch) && ch != '々' && ch != '〆' && ch != 'ヶ') seen += ch
        }
        if (seen.isEmpty()) {
            for (ch in currentWord.surface) {
                if (isKanji(ch) && ch != '々' && ch != '〆' && ch != 'ヶ') seen += ch
            }
        }
        seen.toList()
    }

    fun toggleBookmark() {
        scope.launch {
            if (existingBookmark != null) {
                c.vocabBookmarks.delete(existingBookmark.id)
            } else {
                val summary = topEntry?.senses?.firstOrNull()?.glosses?.take(3)?.joinToString("; ").orEmpty()
                val pos = topEntry?.senses?.firstOrNull()?.partsOfSpeech?.firstOrNull() ?: currentWord.pos
                val pitchLabel = pitches.firstOrNull()?.let { "[${it.downstep}] ${it.pattern.jpLabel}" }
                c.vocabBookmarks.put(
                    VocabBookmarkEntity(
                        id = bookmarkId,
                        lemma = displayHeadword,
                        surface = currentWord.surface,
                        reading = displayReading,
                        meaning = summary,
                        partOfSpeech = pos,
                        jlpt = topEntry?.jlpt,
                        pitchAccent = pitchLabel,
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

    if (showSavedWords) {
        SavedVocabSheet(
            artUrl = song.thumbnail,
            onPickWord = { saved ->
                showSavedWords = false
                currentWord = MinableWord(
                    start = 0,
                    end = saved.surface.length,
                    surface = saved.surface,
                    lemma = saved.lemma,
                    normalizedForm = saved.lemma,
                    reading = saved.reading,
                    lemmaReading = saved.reading,
                    pos = saved.partOfSpeech,
                )
            },
            onDismiss = { showSavedWords = false },
        )
        return
    }

    ActionSheet(song.thumbnail, onDismiss) { _ ->
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp),
        ) {
            // Header: Tappable headword + reading + pause/play & bookmark icon
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                    ) {
                        for (ch in displayHeadword) {
                            val tappableKanji = isKanji(ch) && ch != '々' && ch != '〆' && ch != 'ヶ'
                            Text(
                                text = ch.toString(),
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontWeight = FontWeight.Bold,
                                    textDecoration = if (tappableKanji) TextDecoration.Underline else TextDecoration.None,
                                ),
                                color = if (tappableKanji) scheme.primary else scheme.onSurface,
                                modifier = if (tappableKanji) {
                                    Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { selectedKanji = ch }
                                        .padding(horizontal = 1.dp)
                                } else Modifier,
                            )
                        }
                    }
                    if (displayReading.isNotBlank() && displayReading != displayHeadword) {
                        Text(
                            text = buildString {
                                append(displayReading)
                                if (displayRomaji.isNotBlank()) append("  ·  ").append(displayRomaji)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    } else if (displayRomaji.isNotBlank()) {
                        Text(
                            text = displayRomaji,
                            style = MaterialTheme.typography.titleSmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (currentWord.surface.isNotBlank() && currentWord.surface != displayHeadword) {
                        val conjText = buildString {
                            append(tr(R.string.vocab_conjugated_from, currentWord.surface))
                            if (!currentWord.conjugation.isNullOrBlank()) {
                                append(" (").append(currentWord.conjugation).append(")")
                            }
                        }
                        Text(
                            text = conjText,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.85f),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { c.player.togglePlay() }) {
                        Icon(
                            imageVector = if (isPlaying) PrismIcons.Pause else PrismIcons.Play,
                            contentDescription = if (isPlaying) tr(R.string.widget_pause) else tr(R.string.widget_play),
                            tint = scheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = ::toggleBookmark) {
                        Icon(
                            imageVector = if (isBookmarked) PrismIcons.BookmarkFilled else PrismIcons.Bookmark,
                            contentDescription = if (isBookmarked) tr(R.string.vocab_bookmarked) else tr(R.string.vocab_bookmark),
                            tint = if (isBookmarked) scheme.primary else scheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Badges row (Common, JLPT, Pitch pattern, Mastery, dictionary source)
            FlowRow(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (topEntry?.isCommon == true) {
                    VocabBadge(tr(R.string.vocab_common), scheme.primaryContainer, scheme.onPrimaryContainer)
                }
                topEntry?.jlpt?.let { jlpt ->
                    VocabBadge("JLPT $jlpt", scheme.secondaryContainer, scheme.onSecondaryContainer)
                }
                pitches.firstOrNull()?.let { p ->
                    VocabBadge("${p.pattern.jpLabel} [${p.downstep}]", scheme.tertiaryContainer, scheme.onTertiaryContainer)
                }
                existingBookmark?.let { bm ->
                    val statusLabel = when {
                        bm.isMastered -> tr(R.string.vocab_status_mastered)
                        bm.mastery == VocabBookmarkEntity.MASTERY_REVIEWING -> tr(R.string.vocab_status_reviewing)
                        else -> tr(R.string.vocab_status_learning)
                    }
                    val bg = if (bm.isMastered) Color(0xFF4CAF50).copy(alpha = 0.2f) else scheme.primaryContainer
                    val fg = if (bm.isMastered) Color(0xFF4CAF50) else scheme.onPrimaryContainer
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = fg,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(bg)
                            .clickable { toggleMastered() }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                lookup?.source?.let { src ->
                    val label = if (src == DictSource.JMDICT_OFFLINE) tr(R.string.vocab_source_jmdict) else tr(R.string.vocab_source_jisho)
                    VocabBadge(label, scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
                }
            }

            // Action bar: Bookmark, Replay line, Pronounce, Copy, Open in Jisho, Saved words
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrismChip(
                    selected = isBookmarked,
                    onClick = ::toggleBookmark,
                    label = if (isBookmarked) tr(R.string.vocab_bookmarked) else tr(R.string.vocab_bookmark),
                    icon = if (isBookmarked) PrismIcons.BookmarkFilled else PrismIcons.Bookmark,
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
                        val speakText = displayReading.ifBlank { displayHeadword }
                        if (ttsReady) {
                            tts.speak(speakText, TextToSpeech.QUEUE_FLUSH, null, "prism_vocab")
                        } else {
                            Toast.makeText(context, speakText, Toast.LENGTH_SHORT).show()
                        }
                    },
                    label = tr(R.string.vocab_pronounce),
                    icon = PrismIcons.VolumeUp,
                )
                PrismChip(
                    selected = false,
                    onClick = {
                        val topGloss = topEntry?.senses?.firstOrNull()?.glosses?.take(3)?.joinToString("; ").orEmpty()
                        val clip = buildString {
                            append(displayHeadword)
                            if (displayReading.isNotBlank() && displayReading != displayHeadword) append(" ($displayReading)")
                            if (topGloss.isNotBlank()) append(" — $topGloss")
                        }
                        copyToClipboard(context, clip)
                    },
                    label = tr(R.string.vocab_copy),
                    icon = PrismIcons.Copy,
                )
                PrismChip(
                    selected = false,
                    onClick = {
                        val url = "https://jisho.org/word/${URLEncoder.encode(displayHeadword, "UTF-8")}"
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    },
                    label = tr(R.string.vocab_open_jisho),
                    icon = PrismIcons.OpenInNew,
                )
                PrismChip(
                    selected = false,
                    onClick = { showSavedWords = true },
                    label = if (allBookmarks.isNotEmpty()) tr(R.string.vocab_saved_words_count, allBookmarks.size) else tr(R.string.vocab_saved_words),
                    icon = PrismIcons.Search,
                )
            }

            // Tokyo Pitch Accent Contour Graph (when Kanjium is downloaded)
            if (pitches.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .pane(ui.card, scheme.surfaceContainerHigh)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = tr(R.string.vocab_pitch_accent),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        pitches.take(2).forEach { p ->
                            PitchAccentGraph(p)
                        }
                    }
                }
            }

            // Step-by-step Grammar Breakdown for conjugated words & suru-verbs
            if (currentWord.breakdown.size >= 2) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = tr(R.string.vocab_grammar_breakdown),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    currentWord.breakdown.forEachIndexed { idx, step ->
                        if (idx > 0) {
                            Text("+", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                        }
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(scheme.surfaceContainerHigh)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = step.surface,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = scheme.onSurface,
                            )
                            Text(
                                text = if (step.lemma != step.surface) "${step.lemma} · ${step.role}" else step.role,
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.primary,
                            )
                        }
                    }
                }
            }

            // Tappable Kanji breakdown tiles
            if (kanjiChars.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    text = tr(R.string.vocab_kanji_in_word),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant,
                )
                Text(
                    text = tr(R.string.vocab_tap_kanji_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.75f),
                )
                Row(
                    Modifier
                        .padding(top = 8.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (ch in kanjiChars) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(scheme.surfaceContainerHigh)
                                .border(1.dp, scheme.primary.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                                .clickable { selectedKanji = ch },
                        ) {
                            Text(
                                text = ch.toString(),
                                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = scheme.onSurface,
                            )
                        }
                    }
                }
            }

            // Lyric context card
            if (contextLine.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .pane(ui.card, scheme.surfaceContainerHigh)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = tr(R.string.vocab_in_this_lyric),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    val highlighted = remember(contextLine, currentWord, scheme.primary) {
                        buildAnnotatedString {
                            val idx = contextLine.indexOf(currentWord.surface)
                            if (idx >= 0 && currentWord.surface.isNotEmpty()) {
                                append(contextLine.substring(0, idx))
                                withStyle(SpanStyle(color = scheme.primary, fontWeight = FontWeight.Bold, textDecoration = TextDecoration.Underline)) {
                                    append(currentWord.surface)
                                }
                                append(contextLine.substring(idx + currentWord.surface.length))
                            } else {
                                append(contextLine)
                            }
                        }
                    }
                    Text(
                        text = highlighted,
                        style = MaterialTheme.typography.bodyLarge,
                        color = scheme.onSurface,
                    )
                }
            }

            // Definitions & Examples
            Spacer(Modifier.height(14.dp))
            when {
                indexingDict -> {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(tr(R.string.vocab_indexing_dict), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    }
                }
                loading -> {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(tr(R.string.vocab_looking_up), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    }
                }
                lookup == null || lookup!!.entries.isEmpty() -> {
                    Text(
                        text = tr(R.string.vocab_not_found),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
                else -> {
                    val entries = lookup!!.entries
                    Text(
                        text = tr(R.string.vocab_definitions),
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    entries.take(3).forEachIndexed { entryIdx, entry ->
                        if (entryIdx > 0) {
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "${entry.headword} (${entry.reading})",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = scheme.onSurface,
                                )
                                if (entry.isCommon) {
                                    Spacer(Modifier.width(6.dp))
                                    VocabBadge(tr(R.string.vocab_common), scheme.primaryContainer, scheme.onPrimaryContainer)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                        WordEntryCard(entry)
                    }
                }
            }

            // Optional offline dictionary download hints
            if (jmdictState != ModelStore.State.Ready) {
                Spacer(Modifier.height(12.dp))
                OptionalDictDownloadBanner(
                    model = ModelStore.Model.JMDICT,
                    state = jmdictState,
                    hint = tr(R.string.vocab_offline_download_hint, ModelStore.Model.sizeText(ModelStore.Model.JMDICT)),
                ) { scope.launch { c.models.download(ModelStore.Model.JMDICT) } }
            }
            if (pitchState != ModelStore.State.Ready) {
                Spacer(Modifier.height(8.dp))
                OptionalDictDownloadBanner(
                    model = ModelStore.Model.PITCH_ACCENT,
                    state = pitchState,
                    hint = tr(R.string.vocab_pitch_download_hint, ModelStore.Model.sizeText(ModelStore.Model.PITCH_ACCENT)),
                ) { scope.launch { c.models.download(ModelStore.Model.PITCH_ACCENT) } }
            }
            val hasTokenizer = modelStates[ModelStore.Model.JAPANESE] == ModelStore.State.Ready ||
                modelStates[ModelStore.Model.SUDACHI] == ModelStore.State.Ready
            if (!hasTokenizer) {
                val ipadicState = modelStates[ModelStore.Model.JAPANESE] ?: ModelStore.State.Missing
                Spacer(Modifier.height(8.dp))
                OptionalDictDownloadBanner(
                    model = ModelStore.Model.JAPANESE,
                    state = ipadicState,
                    hint = tr(R.string.vocab_needs_tokenizer),
                ) { scope.launch { c.models.download(ModelStore.Model.JAPANESE) } }
            }
        }
    }

    // Kanji Pop-up Dialog when any kanji is tapped (with multi-kanji navigation across the word)
    selectedKanji?.let { kanjiChar ->
        KanjiPopupDialog(
            kanji = kanjiChar,
            siblingKanji = kanjiChars,
            onSwitchKanji = { selectedKanji = it },
            onDismiss = { selectedKanji = null },
            onSelectExampleWord = { word, reading ->
                selectedKanji = null
                currentWord = MinableWord(
                    start = 0,
                    end = word.length,
                    surface = word,
                    lemma = word,
                    normalizedForm = word,
                    reading = reading,
                    lemmaReading = reading,
                    pos = "",
                )
            },
        )
    }
}

@Composable
private fun OptionalDictDownloadBanner(
    model: ModelStore.Model,
    state: ModelStore.State,
    hint: String,
    onDownload: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val dlLabel = when (state) {
        is ModelStore.State.Downloading -> "${model.title} · ${(state.fraction * 100).toInt()}%"
        else -> hint
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(scheme.surfaceContainerHigh)
            .clickable(enabled = state !is ModelStore.State.Downloading, onClick = onDownload)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PrismIcons.Download, null, Modifier.size(18.dp), tint = scheme.primary)
        Spacer(Modifier.width(10.dp))
        Text(dlLabel, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    }
}

/**
 * Draws a crisp mora-by-mora Tokyo Japanese pitch accent contour graph (High/Low nodes, connecting path,
 * downstep drop marker, and trailing particle pitch).
 */
@Composable
private fun PitchAccentGraph(info: PitchAccentInfo) {
    val scheme = MaterialTheme.colorScheme
    val highColor = scheme.primary
    val dropColor = scheme.error
    val particleColor = scheme.onSurfaceVariant.copy(alpha = 0.65f)
    val cellWidth = 28.dp

    Column(horizontalAlignment = Alignment.Start) {
        val totalCells = info.morae.size + 1 // +1 for trailing particle が
        Canvas(
            modifier = Modifier
                .width(cellWidth * totalCells)
                .height(26.dp),
        ) {
            val stepX = cellWidth.toPx()
            val yHigh = 7.dp.toPx()
            val yLow = size.height - 6.dp.toPx()
            val radius = 3.5.dp.toPx()
            val strokePx = 2.dp.toPx()

            val points = ArrayList<Offset>(totalCells)
            for (i in info.moraHigh.indices) {
                val x = stepX * i + stepX / 2f
                val y = if (info.moraHigh[i]) yHigh else yLow
                points += Offset(x, y)
            }
            val particlePoint = Offset(stepX * info.morae.size + stepX / 2f, if (info.particleHigh) yHigh else yLow)
            points += particlePoint

            // Draw connecting lines
            for (i in 0 until points.lastIndex) {
                val isParticleLink = i == points.lastIndex - 1
                val isDownstep = info.downstep > 0 && i == info.downstep - 1
                drawLine(
                    color = when {
                        isDownstep -> dropColor
                        isParticleLink -> particleColor
                        else -> highColor
                    },
                    start = points[i],
                    end = points[i + 1],
                    strokeWidth = strokePx,
                    cap = StrokeCap.Round,
                    pathEffect = if (isParticleLink) PathEffect.dashPathEffect(floatArrayOf(6f, 6f)) else null,
                )
            }

            // Draw mora dots
            for (i in info.moraHigh.indices) {
                val isDropMora = info.downstep > 0 && i == info.downstep - 1
                drawCircle(
                    color = if (isDropMora) dropColor else highColor,
                    radius = if (isDropMora) radius * 1.25f else radius,
                    center = points[i],
                )
            }
            // Hollow circle for trailing particle
            drawCircle(
                color = particleColor,
                radius = radius,
                center = particlePoint,
                style = Stroke(width = strokePx),
            )
        }
        Row {
            info.morae.forEachIndexed { idx, mora ->
                val isDropMora = info.downstep > 0 && idx == info.downstep - 1
                Text(
                    text = if (isDropMora) "$mora↓" else mora,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontWeight = if (isDropMora) FontWeight.Bold else FontWeight.Normal,
                    ),
                    color = if (isDropMora) dropColor else scheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(cellWidth),
                )
            }
            Text(
                text = "が",
                style = MaterialTheme.typography.bodySmall,
                color = particleColor,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(cellWidth),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WordEntryCard(entry: WordEntry) {
    val scheme = MaterialTheme.colorScheme
    val ui = LocalUi.current
    Column(
        Modifier
            .fillMaxWidth()
            .pane(ui.card, scheme.surfaceContainerHigh)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        entry.senses.forEachIndexed { idx, sense ->
            if (idx > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = scheme.onSurface.copy(alpha = 0.08f))
            if (sense.partsOfSpeech.isNotEmpty() || sense.tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(bottom = 4.dp),
                ) {
                    sense.partsOfSpeech.take(4).forEach { pos ->
                        val isTransitivity = pos.equals("Transitive", true) || pos.equals("Intransitive", true) ||
                            pos.contains("transitive", true)
                        Text(
                            text = pos,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = if (isTransitivity) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (isTransitivity) scheme.tertiary else scheme.primary,
                        )
                    }
                    sense.tags.take(3).forEach { tag ->
                        Text(
                            text = "· $tag",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                text = "${idx + 1}. ${sense.glosses.joinToString("; ")}",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
            )
            if (sense.examples.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                sense.examples.forEach { ex ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(scheme.surfaceContainerHighest.copy(alpha = 0.6f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(ex.japanese, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
                        Text(ex.english, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (entry.otherForms.isNotEmpty() || entry.otherReadings.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = scheme.onSurface.copy(alpha = 0.08f))
            val forms = (entry.otherForms + entry.otherReadings).distinct().take(6).joinToString(" · ")
            Text(
                text = "${tr(R.string.vocab_other_forms)}: $forms",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Kanji dictionary pop-up dialog opened when tapping a kanji inside [VocabWordSheet].
 * Features multi-kanji navigation tabs when the word has multiple kanji, okurigana split highlighting
 * in kun'yomi chips, readings, meanings, strokes, grade, JLPT, frequency, radical, Heisig keyword,
 * and tappable example compound words.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KanjiPopupDialog(
    kanji: Char,
    siblingKanji: List<Char> = emptyList(),
    onSwitchKanji: (Char) -> Unit = {},
    onDismiss: () -> Unit,
    onSelectExampleWord: (word: String, reading: String) -> Unit = { _, _ -> },
) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme

    var info by remember(kanji) { mutableStateOf<KanjiInfo?>(null) }
    var loading by remember(kanji) { mutableStateOf(true) }
    val modelStates by c.models.states.collectAsState()
    val indexingKanji by c.kanjiDict.indexing.collectAsState()
    val kanjidicState = modelStates[ModelStore.Model.KANJIDIC2] ?: ModelStore.State.Missing

    LaunchedEffect(kanji, kanjidicState == ModelStore.State.Ready) {
        loading = true
        info = runCatching { c.kanjiDict.lookup(kanji) }.getOrNull()
        loading = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 600.dp),
            shape = RoundedCornerShape(24.dp),
            color = scheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
            ) {
                // Quick kanji switcher when the word contains multiple kanji
                if (siblingKanji.size > 1) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        siblingKanji.forEach { ch ->
                            val selected = ch == kanji
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) scheme.primary else scheme.surfaceContainerHighest)
                                    .clickable { onSwitchKanji(ch) },
                            ) {
                                Text(
                                    text = ch.toString(),
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (selected) scheme.onPrimary else scheme.onSurface,
                                )
                            }
                        }
                    }
                }

                // Header: Large kanji + metadata + copy & close buttons
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(72.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(scheme.surfaceContainerHighest),
                    ) {
                        Text(
                            text = kanji.toString(),
                            fontSize = 44.sp,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        info?.let { k ->
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                k.jlpt?.let { VocabBadge(buildString { append("JLPT"); append(' '); append('N'); append(it) }, scheme.primaryContainer, scheme.onPrimaryContainer) }
                                k.strokeCount?.let { VocabBadge(tr(R.string.vocab_kanji_strokes, it), scheme.secondaryContainer, scheme.onSecondaryContainer) }
                                k.grade?.let { g ->
                                    val gText = if (g in 1..6) tr(R.string.vocab_kanji_grade, g) else tr(R.string.vocab_kanji_grade_joyo)
                                    VocabBadge(gText, scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
                                }
                                k.frequency?.let { VocabBadge(tr(R.string.vocab_kanji_freq, it), scheme.surfaceContainerHighest, scheme.onSurfaceVariant) }
                                if (k.radicalNumber != null) {
                                    val rad = k.radicalGlyph?.let { "$it (${k.radicalNumber})" } ?: k.radicalNumber.toString()
                                    VocabBadge(tr(R.string.vocab_kanji_radical, rad), scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
                                }
                            }
                            k.heisigKeyword?.takeIf { it.isNotBlank() }?.let { kw ->
                                Text(
                                    text = tr(R.string.vocab_kanji_heisig, kw),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    }
                    IconButton(onClick = { copyToClipboard(context, kanji.toString()) }) {
                        Icon(PrismIcons.Copy, tr(R.string.vocab_copy), tint = scheme.onSurfaceVariant)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(PrismIcons.Close, tr(R.string.close), tint = scheme.onSurfaceVariant)
                    }
                }

                Spacer(Modifier.height(14.dp))

                when {
                    indexingKanji || loading -> {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 24.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = if (indexingKanji) tr(R.string.vocab_indexing_dict) else tr(R.string.vocab_looking_up),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                    info == null -> {
                        Text(tr(R.string.vocab_kanji_not_found), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    }
                    else -> {
                        val k = info!!
                        if (k.meanings.isNotEmpty()) {
                            Text(tr(R.string.vocab_kanji_meanings), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                            Text(
                                text = k.meanings.joinToString(", "),
                                style = MaterialTheme.typography.titleMedium,
                                color = scheme.onSurface,
                                modifier = Modifier.padding(top = 2.dp, bottom = 12.dp),
                            )
                        }

                        if (k.onReadings.isNotEmpty()) {
                            Text(tr(R.string.vocab_kanji_onyomi), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                            FlowRow(
                                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                k.onReadings.forEach { r ->
                                    VocabBadge(r, scheme.primaryContainer.copy(alpha = 0.7f), scheme.onPrimaryContainer)
                                }
                            }
                        }

                        // Kun'yomi with okurigana split highlighting (e.g. た.べる -> bold stem + muted okurigana)
                        if (k.kunReadings.isNotEmpty()) {
                            Text(tr(R.string.vocab_kanji_kunyomi), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                            FlowRow(
                                modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                k.kunReadings.forEach { r ->
                                    val styled = buildAnnotatedString {
                                        val dot = r.indexOf('.')
                                        if (dot > 0) {
                                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = scheme.onSecondaryContainer)) {
                                                append(r.substring(0, dot))
                                            }
                                            withStyle(SpanStyle(color = scheme.onSecondaryContainer.copy(alpha = 0.6f))) {
                                                append(r.substring(dot))
                                            }
                                        } else {
                                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = scheme.onSecondaryContainer)) {
                                                append(r)
                                            }
                                        }
                                    }
                                    Text(
                                        text = styled,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(scheme.secondaryContainer.copy(alpha = 0.7f))
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        if (k.nanori.isNotEmpty()) {
                            Text(tr(R.string.vocab_kanji_nanori), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                            Text(
                                text = k.nanori.joinToString(" · "),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurface,
                                modifier = Modifier.padding(top = 2.dp, bottom = 10.dp),
                            )
                        }

                        if (k.examples.isNotEmpty()) {
                            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = scheme.onSurface.copy(alpha = 0.1f))
                            Text(tr(R.string.vocab_kanji_examples), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                            Spacer(Modifier.height(6.dp))
                            k.examples.forEach { ex ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onSelectExampleWord(ex.word, ex.reading) }
                                        .padding(vertical = 7.dp, horizontal = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(ex.word, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = scheme.onSurface)
                                            if (ex.reading.isNotBlank() && ex.reading != ex.word) {
                                                Spacer(Modifier.width(8.dp))
                                                Text(ex.reading, style = MaterialTheme.typography.bodySmall, color = scheme.primary)
                                            }
                                        }
                                        Text(
                                            text = ex.meaning,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Icon(PrismIcons.ChevronRight, null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant.copy(alpha = 0.5f))
                                }
                            }
                        }

                        val srcLabel = if (k.source == KanjiSource.KANJIDIC2_OFFLINE) tr(R.string.vocab_source_kanjidic2) else tr(R.string.vocab_source_kanjiapi)
                        Text(
                            text = srcLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }

                if (kanjidicState != ModelStore.State.Ready) {
                    Spacer(Modifier.height(10.dp))
                    OptionalDictDownloadBanner(
                        model = ModelStore.Model.KANJIDIC2,
                        state = kanjidicState,
                        hint = tr(R.string.vocab_kanji_offline_hint, ModelStore.Model.sizeText(ModelStore.Model.KANJIDIC2)),
                    ) { scope.launch { c.models.download(ModelStore.Model.KANJIDIC2) } }
                }
            }
        }
    }
}

private enum class SavedVocabFilter { ALL, DUE, LEARNING, MASTERED }

/**
 * Sheet listing all bookmarked Japanese vocabulary words mined from lyrics, with mastery filters,
 * built-in SRS Flashcard Review mode, Anki TSV export, search, copy, delete, and tap-to-inspect.
 */
@Composable
fun SavedVocabSheet(
    artUrl: String?,
    onPickWord: (VocabBookmarkEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val ui = LocalUi.current

    val bookmarks by remember { c.vocabBookmarks.allFlow() }.collectAsState(emptyList())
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

    ActionSheet(artUrl, onDismiss) { _ ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = tr(R.string.vocab_saved_words),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                if (bookmarks.isNotEmpty()) {
                    Text(
                        text = tr(R.string.vocab_saved_words_count, bookmarks.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            if (bookmarks.isEmpty()) {
                Text(
                    text = tr(R.string.vocab_saved_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 20.dp),
                )
            } else {
                // Study & Export action chips
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .horizontalScroll(rememberScrollState()),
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

                // Mastery filter chips
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .horizontalScroll(rememberScrollState()),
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
                    Modifier
                        .fillMaxWidth()
                        .pane(ui.card, scheme.surfaceContainerHigh),
                ) {
                    filtered.forEachIndexed { idx, item ->
                        if (idx > 0) HorizontalDivider(Modifier.padding(start = 14.dp), color = scheme.onSurface.copy(alpha = 0.08f))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onPickWord(item) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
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
                                        text = item.meaning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                                if (item.songTitle.isNotBlank()) {
                                    Text(
                                        text = item.songTitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 2.dp),
                                    )
                                }
                            }
                            IconButton(onClick = {
                                val text = "${item.lemma} (${item.reading}) — ${item.meaning}"
                                copyToClipboard(context, text)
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

    flashcardDeck?.let { deck ->
        VocabFlashcardDialog(
            deck = deck,
            onGrade = { card, grade ->
                val updated = VocabBookmarkEntity.graded(card, grade)
                scope.launch {
                    c.vocabBookmarks.updateReview(updated.id, updated.mastery, updated.reviewCount, updated.nextReviewAt)
                }
            },
            onDismiss = { flashcardDeck = null },
        )
    }
    exportBookmarks?.let { items ->
        AnkiExportDialog(
            source = AnkiExportSource.Bookmarks(items),
            onDismiss = { exportBookmarks = null },
        )
    }
}

/**
 * Interactive SRS Flashcard review dialog for bookmarked lyric vocabulary.
 * Shows the mined word in its original lyric sentence on the front, reveals reading, pitch accent, and
 * meaning on tap, and schedules the next review with Leitner intervals (Again / Good / Mastered).
 */
@Composable
private fun VocabFlashcardDialog(
    deck: List<VocabBookmarkEntity>,
    onGrade: (VocabBookmarkEntity, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var index by remember { mutableIntStateOf(0) }
    var revealed by remember { mutableStateOf(false) }

    var ttsReady by remember { mutableStateOf(false) }
    val tts = remember {
        var instance: TextToSpeech? = null
        instance = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = instance?.setLanguage(Locale.JAPANESE)
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
        instance
    }
    DisposableEffect(Unit) {
        onDispose { runCatching { tts.stop(); tts.shutdown() } }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.92f),
            shape = RoundedCornerShape(24.dp),
            color = scheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                Modifier.fillMaxWidth().padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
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
                                Text(
                                    text = card.reading,
                                    style = MaterialTheme.typography.titleLarge,
                                    color = scheme.primary,
                                )
                                card.pitchAccent?.takeIf { it.isNotBlank() }?.let { pa ->
                                    VocabBadge(pa, scheme.tertiaryContainer, scheme.onTertiaryContainer)
                                }
                                IconButton(
                                    onClick = {
                                        val speak = card.reading.ifBlank { card.lemma }
                                        if (ttsReady) tts.speak(speak, TextToSpeech.QUEUE_FLUSH, null, "prism_fc")
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(PrismIcons.VolumeUp, tr(R.string.vocab_pronounce), Modifier.size(18.dp), tint = scheme.primary)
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
                                Text(
                                    text = card.songTitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                                )
                            }
                        } else {
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = tr(R.string.vocab_flashcard_tap_reveal),
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.primary,
                            )
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                    if (revealed) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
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

/**
 * Song-level vocabulary summary sheet: deduplicates all minable Japanese words in the currently playing song,
 * sorted by occurrence count, so learners can pre-study or review the whole song's vocabulary in one place.
 */
@Composable
fun SongVocabSheet(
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
    val ui = LocalUi.current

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
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(R.string.vocab_song_words), style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = tr(R.string.vocab_song_words_count, uniqueWords.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (onExportAnki != null && uniqueWords.isNotEmpty()) {
                    PrismChip(
                        selected = true,
                        onClick = onExportAnki,
                        label = tr(R.string.vocab_export_song_button),
                        icon = PrismIcons.Upload,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .pane(ui.card, scheme.surfaceContainerHigh),
            ) {
                uniqueWords.forEachIndexed { idx, item ->
                    if (idx > 0) HorizontalDivider(Modifier.padding(start = 14.dp), color = scheme.onSurface.copy(alpha = 0.08f))
                    val mastered = isWordBookmarked(item.word, masteredIds)
                    val saved = !mastered && isWordBookmarked(item.word, bookmarkedIds)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onPickWord(item.word, item.contextLine, item.lineTimeMs) }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = item.word.lemma,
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
                                    Icon(PrismIcons.BookmarkFilled, null, Modifier.size(14.dp), tint = scheme.primary)
                                }
                            }
                            Text(
                                text = item.contextLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 2.dp),
                            )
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

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(tr(R.string.vocab_mining), text))
    Toast.makeText(context, tr(R.string.vocab_copied), Toast.LENGTH_SHORT).show()
}
