package com.prism.music.ui.player

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.lyrics.vocab.MinableWord
import com.prism.music.data.model.Song

// Desktop stand-ins for Android's Furigana, VocabMining, and AnkiExportDialog composables referenced by
// shared PlayerLyrics.kt and LyricStyles.kt.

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

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun rememberMinedWords(state: LyricsState): List<List<MinableWord>>? = null

@Suppress("UNUSED_PARAMETER")
internal fun Modifier.drawVocabUnderlines(
    layout: TextLayoutResult?,
    words: List<MinableWord>?,
    bookmarkedIds: Set<String>,
    textColor: Color,
    accentColor: Color,
    topOffsetPx: Float,
    masteredIds: Set<String> = emptySet(),
): Modifier = this

@Suppress("UNUSED_PARAMETER")
internal fun hitTestMinableWord(
    layout: TextLayoutResult?,
    words: List<MinableWord>,
    position: Offset,
    topOffsetPx: Float,
): MinableWord? = null

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun VocabWordSheet(
    initialWord: MinableWord,
    contextLine: String,
    song: Song,
    lineTimeMs: Long?,
    onDismiss: () -> Unit,
) = Unit

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun SongVocabSheet(
    lines: List<LyricLine>,
    minedWords: List<List<MinableWord>>,
    synced: Boolean,
    song: Song,
    bookmarkedIds: Set<String>,
    masteredIds: Set<String>,
    onPickWord: (MinableWord, String, Long?) -> Unit,
    onExportAnki: () -> Unit,
    onDismiss: () -> Unit,
) = Unit

internal sealed interface AnkiExportSource {
    data class SongVocab(val song: Song, val lines: List<LyricLine>, val minedWords: List<List<MinableWord>>) : AnkiExportSource
}

@Suppress("UNUSED_PARAMETER")
@Composable
internal fun AnkiExportDialog(
    source: AnkiExportSource,
    onDismiss: () -> Unit,
) = Unit
