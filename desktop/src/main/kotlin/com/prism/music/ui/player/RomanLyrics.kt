package com.prism.music.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.prism.music.data.lyrics.roman.Script
import java.util.Locale
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.prefs.RomanizeMode
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer

// Desktop stand-in for the phone's RomanLyrics.kt: the same two functions, with the same rules for when lyrics are
// romanized (Settings → Lyrics, or the listener's pick for this song), done by the phone's own Romanizer (#941). Without
// the phone's waits for the reading data and the network: the dictionary is packed and a computer is taken as online.

/** How the playing song's lyrics are romanized: Settings → Lyrics, or the listener's pick for this song (the phone's rule). */
@Composable
fun romanizeMode(songId: String): RomanizeMode {
    val c = LocalContainer.current
    val settings = LocalAppSettings.current
    val overrides by c.romanizer.overrides.collectAsState()
    return when (overrides[songId]) {
        false -> RomanizeMode.OFF
        true -> if (settings.romanize == RomanizeMode.OFF) RomanizeMode.UNDER else settings.romanize
        null -> settings.romanize
    }
}

/** [state]'s lines in Latin letters, line for line (null for lines that need none), or null while off or being worked out. */
@Composable
fun rememberRomanized(state: LyricsState): List<LyricLine?>? {
    val c = LocalContainer.current
    val settings = LocalAppSettings.current
    val overrides by c.romanizer.overrides.collectAsState()
    val mode = romanizeMode(state.song.id)
    val lines = state.lines
    // Scripts of the computer's own language are left as they are, unless asked for (all songs, or this one): the phone's rule.
    val skip = remember(settings.romanizeAll, overrides[state.song.id]) {
        if (settings.romanizeAll || overrides[state.song.id] == true) emptySet() else Script.native(Locale.getDefault().language)
    }
    val roman by produceState<List<LyricLine?>?>(null, state.song.id, lines, skip, mode == RomanizeMode.OFF) {
        value = null
        if (mode == RomanizeMode.OFF || lines.isEmpty()) return@produceState
        if (lines.none { (Script.foreignIn(it.text) - skip).isNotEmpty() }) return@produceState
        try {
            value = c.romanizer.engine.romanize(
                state.song.id, lines, skip, title = state.song.title,
                artist = state.song.artists.joinToString(" ") { it.name }, album = state.song.album?.title.orEmpty(),
            ).takeIf { r -> r.any { it != null } }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("PrismRoman", "Couldn't romanize the lyrics: $e")
        }
    }
    return roman
}

/** Whether [state]'s lyrics have any line in a script other than Latin letters (the phone's rule). */
fun hasForeignScript(state: LyricsState): Boolean = desktop.ui.lyrics.DesktopRomanizer.canRomanize(state.lines)
