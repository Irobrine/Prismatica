package desktop.search

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons
import desktop.ui.theme.PrismDesktopTheme

/**
 * A search's lyrics mode (the phone's LyricsMode): the songs whose saved lyrics have what's typed are found too,
 * beside the usual matches. Starts off; once turned on for a search, it stays on while the search is open until
 * cleared or turned off.
 */
@Stable
class LyricsMode {
    /** Whether lyrics mode is on. */
    var on by mutableStateOf(false)
        private set

    /** Whether [query]'s results include the lyrics. */
    fun active(query: String): Boolean = query.isNotBlank() && on

    fun toggle(@Suppress("UNUSED_PARAMETER") query: String = "") {
        on = !on
    }

    /** The search box was left: keep lyrics mode on while a search is active, turn it off if nothing was typed. */
    fun left(query: String) {
        if (query.isBlank()) on = false
    }

    /** The search was closed: turn lyrics mode off. */
    fun clear() {
        on = false
    }
}

@Composable
fun rememberLyricsMode(vararg keys: Any?): LyricsMode = remember(*keys) { LyricsMode() }

/** The toggle for lyrics mode, tagged `lyricsMode` as on the phone (label "Lyrics", the phone's strings). */
@Composable
fun LyricsModeToggle(mode: LyricsMode, query: String, modifier: Modifier = Modifier) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val on = mode.on
    val description = tr(R.string.search_lyrics_mode_description)
    val ink = if (on) colors.material.onPrimary else colors.material.onSurfaceVariant
    Row(
        modifier = modifier
            .height(32.dp)
            .clip(shapes.pill)
            .background(if (on) colors.material.primary else colors.material.onSurface.copy(alpha = 0.06f))
            .then(if (on) Modifier else Modifier.border(1.dp, colors.chipBorder, shapes.pill))
            .toggleable(value = on, role = Role.Switch) { mode.toggle(query) }
            .semantics { contentDescription = description }
            .testTag("lyricsMode")
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PrismIcons.Lyrics, null, Modifier.size(16.dp), tint = ink)
        Spacer(Modifier.width(5.dp))
        Text(tr(R.string.search_lyrics_mode), style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 1)
    }
}
