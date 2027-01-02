package com.prism.music.ui.player

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.model.Song
import desktop.anki.DesktopAnkiExportDialog
import desktop.anki.DesktopJapaneseMiner
import desktop.anki.DesktopSongVocabSheet
import desktop.anki.DesktopVocabWordSheet
import desktop.anki.isWordBookmarked
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Desktop stand-ins for Android's Furigana, VocabMining, and AnkiExportDialog composables referenced by shared
// PlayerLyrics.kt and LyricStyles.kt. The vocabulary pages themselves live in desktop.anki (B13).

internal data class RubyRoom(val sp: TextUnit = 0.sp)

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun rememberRubyRoom(ruby: List<RubySpan>?, style: TextStyle): RubyRoom? = null

@Suppress("UNUSED_PARAMETER")
internal fun TextStyle.withRubyRoom(room: RubyRoom): TextStyle = this

internal data class RubyMotion(
    val kind: SungKind,
    val line: LyricLine,
    val clock: State<Long>,
    val dim: Color = Color.Unspecified,
    val dimAlpha: Float = 0.38f,
    val lightWeight: Int = 400,
    val sungWeight: Int = 700,
)

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun RubyOverlay(
    ruby: List<RubySpan>?,
    style: TextStyle,
    room: RubyRoom?,
    layout: TextLayoutResult?,
    modifier: Modifier,
    color: Color,
    brush: Brush? = null,
    motion: RubyMotion? = null,
    content: @Composable (Modifier) -> Unit,
) {
    content(modifier)
}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun rememberFurigana(state: LyricsState): List<List<RubySpan>>? = null

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun TextWithFurigana(
    text: String,
    ruby: List<RubySpan>?,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    Text(text, modifier = modifier, style = style, color = color, maxLines = maxLines, overflow = overflow)
}

/**
 * Each line's minable Japanese words when the song is Japanese. Unlike the phone, the desktop shim doesn't gate on
 * Settings' `lyricsVocabMining` yet (the desktop Lyrics & Sing page has no switch row for it): it mines every Japanese
 * song with the desktop's script-boundary fallback so Song words and Export to Anki are reachable.
 */
@Composable
internal fun rememberMinedWords(state: LyricsState): List<List<MinableWord>>? {
    val lines = state.lines
    if (lines.isEmpty()) return null
    val song = state.song
    val japanese = remember(song.id, song.title, song.artistText, song.album?.title, lines) {
        DesktopJapaneseMiner.isJapanese(song.id, lines, song.title, song.artistText, song.album?.title.orEmpty())
    }
    if (!japanese) return null
    val mined by produceState<List<List<MinableWord>>?>(null, song.id, lines) {
        value = withContext(Dispatchers.Default) {
            runCatching { DesktopJapaneseMiner.mineLines(lines) }.getOrNull()
        }
    }
    return mined
}

internal fun Modifier.drawVocabUnderlines(
    layout: TextLayoutResult?,
    words: List<MinableWord>?,
    bookmarkedIds: Set<String>,
    textColor: Color,
    accentColor: Color,
    topOffsetPx: Float,
    masteredIds: Set<String> = emptySet(),
): Modifier {
    if (layout == null || words.isNullOrEmpty()) return this
    return drawWithContent {
        drawContent()
        val textLen = layout.layoutInput.text.length
        if (textLen <= 0) return@drawWithContent
        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()), 0f)
        val normalStroke = 1.5.dp.toPx()
        val savedStroke = 2.dp.toPx()
        val minGapPx = 2.dp.toPx()
        val minInsetPx = 3.dp.toPx()
        val masteredColor = Color(0xFF4CAF50)
        val styleFontSize = layout.layoutInput.style.fontSize

        for (word in words) {
            val start = word.start.coerceIn(0, textLen - 1)
            val end = (word.end - 1).coerceIn(start, textLen - 1)
            val mastered = isWordBookmarked(word, masteredIds)
            val saved = !mastered && isWordBookmarked(word, bookmarkedIds)
            val lineColor = when {
                mastered -> masteredColor.copy(alpha = 0.45f)
                saved -> accentColor.copy(alpha = 0.9f)
                else -> textColor.copy(alpha = 0.52f)
            }
            val stroke = if (saved) savedStroke else normalStroke
            val effect = if (saved || mastered) null else dash

            val firstRow = layout.getLineForOffset(start)
            val lastRow = layout.getLineForOffset(end)
            for (row in firstRow..lastRow) {
                val from = maxOf(start, layout.getLineStart(row))
                val to = minOf(end, layout.getLineEnd(row, visibleEnd = true) - 1)
                if (from > to) continue
                val fontPx = if (styleFontSize.isSp) styleFontSize.toPx() else (layout.getLineBottom(row) - layout.getLineTop(row)) * 0.7f
                val rawLeft = layout.getBoundingBox(from).left
                val rawRight = layout.getBoundingBox(to).right
                val rawWidth = rawRight - rawLeft
                if (rawWidth <= 0f) continue
                val inset = minOf(maxOf(minInsetPx, fontPx * 0.13f) + stroke / 2f, rawWidth * 0.22f)
                val left = rawLeft + inset
                val right = rawRight - inset
                if (right <= left) continue
                val baseline = layout.getLineBaseline(row)
                val lineBottom = layout.getLineBottom(row)
                val gap = maxOf(minGapPx, fontPx * 0.14f)
                val maxY = (lineBottom - stroke / 2f).coerceAtLeast(baseline)
                val y = (baseline + gap).coerceAtMost(maxY) + topOffsetPx
                drawLine(
                    color = lineColor,
                    start = Offset(left, y),
                    end = Offset(right, y),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                    pathEffect = effect,
                )
            }
        }
    }
}

internal fun hitTestMinableWord(
    layout: TextLayoutResult?,
    words: List<MinableWord>?,
    position: Offset,
    topOffsetPx: Float = 0f,
    touchSlopPx: Float = 8f,
): MinableWord? {
    if (layout == null || words.isNullOrEmpty()) return null
    val textLen = layout.layoutInput.text.length
    if (textLen <= 0) return null
    val y = position.y - topOffsetPx
    if (y < -touchSlopPx || y > layout.size.height + touchSlopPx) return null

    val adjusted = Offset(position.x.coerceIn(0f, layout.size.width.toFloat()), y.coerceIn(0f, layout.size.height.toFloat()))
    val offset = layout.getOffsetForPosition(adjusted)
    val candidates = words.filter { offset in it.start until it.end || (offset > 0 && (offset - 1) in it.start until it.end) }
    for (word in candidates) {
        val start = word.start.coerceIn(0, textLen - 1)
        val end = (word.end - 1).coerceIn(start, textLen - 1)
        val firstRow = layout.getLineForOffset(start)
        val lastRow = layout.getLineForOffset(end)
        for (row in firstRow..lastRow) {
            val from = maxOf(start, layout.getLineStart(row))
            val to = minOf(end, layout.getLineEnd(row, visibleEnd = true) - 1)
            if (from > to) continue
            val left = layout.getBoundingBox(from).left - touchSlopPx
            val right = layout.getBoundingBox(to).right + touchSlopPx
            val top = layout.getLineTop(row) - touchSlopPx
            val bottom = layout.getLineBottom(row) + touchSlopPx
            if (position.x in left..right && y in top..bottom) {
                return word
            }
        }
    }
    return null
}

@Composable
internal fun VocabWordSheet(
    initialWord: MinableWord,
    contextLine: String,
    song: Song,
    lineTimeMs: Long? = null,
    onDismiss: () -> Unit,
) = DesktopVocabWordSheet(initialWord, contextLine, song, lineTimeMs, onDismiss)

@Composable
internal fun SongVocabSheet(
    lines: List<LyricLine>,
    minedWords: List<List<MinableWord>>,
    synced: Boolean,
    song: Song,
    bookmarkedIds: Set<String>,
    masteredIds: Set<String>,
    onPickWord: (word: MinableWord, contextLine: String, lineTimeMs: Long?) -> Unit,
    onExportAnki: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) = DesktopSongVocabSheet(
    lines, minedWords, synced, song, bookmarkedIds, masteredIds, onPickWord, onExportAnki, onDismiss,
)

internal sealed interface AnkiExportSource {
    data class Bookmarks(val items: List<VocabBookmarkEntity>) : AnkiExportSource
    data class SongVocab(
        val song: Song,
        val lines: List<LyricLine>,
        val minedWords: List<List<MinableWord>>,
    ) : AnkiExportSource
}

@Composable
internal fun AnkiExportDialog(
    source: AnkiExportSource,
    onDismiss: () -> Unit,
) = DesktopAnkiExportDialog(source, onDismiss)
