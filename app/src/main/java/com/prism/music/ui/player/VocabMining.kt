package com.prism.music.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer

/**
 * Each line's minable Japanese words, line for line, when Japanese word mining is enabled and this is a Japanese
 * song; null otherwise. Recomputes automatically if the user downloads IPADIC or SudachiDict.
 */
@Composable
fun rememberMinedWords(state: LyricsState): List<List<MinableWord>>? {
    val c = LocalContainer.current
    val settings = LocalAppSettings.current
    val lines = state.lines
    if (!settings.lyricsVocabMining || lines.isEmpty()) return null
    val japanese = remember(state.song.id, state.song.title, lines) {
        c.romanizer.isJapanese(state.song.id, lines, state.song.title, state.song.artistText, state.song.album?.title.orEmpty())
    }
    if (!japanese) return null
    val modelStates by c.models.states.collectAsState()
    val readerKey = remember(modelStates) { c.romanizer.readingKey }
    val mined by produceState<List<List<MinableWord>>?>(null, state.song.id, lines, readerKey) {
        value = runCatching { c.romanizer.mineWords(lines) }
            .onFailure { android.util.Log.w("PrismVocab", "Couldn't mine Japanese words: $it") }
            .getOrNull()
    }
    return mined
}

/** Whether [word] is currently in [bookmarkedIds]. */
internal fun isWordBookmarked(word: MinableWord, bookmarkedIds: Set<String>): Boolean {
    if (bookmarkedIds.isEmpty()) return false
    val k1 = VocabBookmarkEntity.key(word.lemma, word.lemmaReading ?: word.reading)
    if (k1 in bookmarkedIds) return true
    val k2 = VocabBookmarkEntity.key(word.lemma, word.reading)
    if (k2 in bookmarkedIds) return true
    val k3 = VocabBookmarkEntity.key(word.normalizedForm, word.lemmaReading ?: word.reading)
    return k3 in bookmarkedIds
}

/**
 * Draws clean underlines beneath each [MinableWord] using [layout]'s character bounding boxes, so it works across
 * every lyric style (Plain, Sweep, WeightSwept, Typewriter, Resting) and alongside furigana without shifting layout.
 * - Unsaved minable word: subtle dashed underline
 * - Learning/Reviewing bookmarked word: solid accent underline
 * - Mastered word: subtle soft-green underline (less visual clutter while still tappable)
 */
internal fun vocabUnderlineY(
    baseline: Float,
    lineBottom: Float,
    fontPx: Float,
    strokePx: Float,
    minGapPx: Float,
    topOffsetPx: Float,
): Float {
    val gap = maxOf(minGapPx, fontPx * 0.14f)
    val maxY = (lineBottom - strokePx / 2f).coerceAtLeast(baseline)
    return (baseline + gap).coerceAtMost(maxY) + topOffsetPx
}

internal fun vocabUnderlineHorizontalBounds(
    rawLeft: Float,
    rawRight: Float,
    fontPx: Float,
    strokePx: Float,
    minInsetPx: Float,
): Pair<Float, Float>? {
    val rawWidth = rawRight - rawLeft
    if (rawWidth <= 0f) return null
    val inset = minOf(maxOf(minInsetPx, fontPx * 0.13f) + strokePx / 2f, rawWidth * 0.22f)
    val left = rawLeft + inset
    val right = rawRight - inset
    return if (right > left) left to right else null
}

internal fun Modifier.drawVocabUnderlines(
    layout: TextLayoutResult?,
    words: List<MinableWord>?,
    bookmarkedIds: Set<String>,
    color: Color,
    accentColor: Color,
    topOffsetPx: Float = 0f,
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
                else -> color.copy(alpha = 0.52f)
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
                val (left, right) = vocabUnderlineHorizontalBounds(
                    layout.getBoundingBox(from).left,
                    layout.getBoundingBox(to).right,
                    fontPx,
                    stroke,
                    minInsetPx,
                ) ?: continue
                val y = vocabUnderlineY(layout.getLineBaseline(row), layout.getLineBottom(row), fontPx, stroke, minGapPx, topOffsetPx)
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

/**
 * Hit-tests a tap [position] against [layout] and returns the tapped [MinableWord], or null if the user tapped
 * outside any minable word (e.g. on whitespace, a particle, or line margins).
 */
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

/** Whether a song is Japanese (used for offering word mining in the player menu). */
internal fun isJapaneseLyrics(state: LyricsState, romanizer: com.prism.music.data.lyrics.Romanizer): Boolean {
    val lines = state.lines
    if (lines.isEmpty()) return false
    return romanizer.isJapanese(state.song.id, lines, state.song.title, state.song.artistText, state.song.album?.title.orEmpty())
}
