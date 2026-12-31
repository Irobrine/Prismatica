package desktop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.foryou.Excluded
import com.prism.music.data.foryou.Exclusions
import com.prism.music.tr
import com.prism.music.ui.components.Artwork
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.theme.PrismIcons
import desktop.ui.theme.PrismDesktopTheme

/** Tags for tests. */
object ExclusionsTags {
    const val SCREEN = "exclusions"
    const val BACK = "exclusions_back"
    fun section(key: String) = "exclusions_section_$key"
    fun empty(key: String) = "exclusions_empty_$key"
    fun row(key: String, id: String) = "exclusions_row_${key}_$id"
    fun bringBack(key: String, id: String) = "exclusions_bring_${key}_$id"
}

private const val ARTISTS = "artists"
private const val PLAYLISTS = "playlists"
private const val SONGS = "songs"

/**
 * Settings → Library & Replay → Exclusions (the phone's ExclusionsScreen): what's left out of Prism's recommendations,
 * in three sections — artists not to play, playlists and songs left out of taste — each with a way to bring it back.
 * Fits a settings page's place (with [onBack]) or its own screen; the lists come from the shared [Exclusions] store.
 */
@Composable
fun ExclusionsPage(
    exclusions: Exclusions,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
) {
    val colors = PrismDesktopTheme.colors
    val artists by exclusions.artists.collectAsState()
    val playlists by exclusions.playlists.collectAsState()
    val songs by exclusions.songs.collectAsState()

    Column(modifier.fillMaxSize().testTag(ExclusionsTags.SCREEN)) {
        Row(
            Modifier.fillMaxWidth().padding(start = if (onBack != null) 12.dp else 24.dp, end = 24.dp, top = 16.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.testTag(ExclusionsTags.BACK)) {
                    Icon(PrismIcons.ArrowBack, tr(R.string.back), Modifier.size(20.dp))
                }
            }
            Column(Modifier.weight(1f).padding(start = if (onBack != null) 4.dp else 0.dp)) {
                Text(tr(R.string.exclusions), style = MaterialTheme.typography.headlineSmall, color = colors.material.onSurface)
                Text(
                    tr(R.string.what_prism_leaves_out_of_your),
                    style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                )
            }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
        ) {
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ExclusionsSection(
                    key = ARTISTS,
                    title = tr(R.string.artists_not_to_play),
                    note = tr(R.string.never_in_radios_autoplay_smart_shuffle),
                    list = artists,
                    artists = true,
                ) { exclusions.setArtist(it, false) }
                ExclusionsSection(
                    key = PLAYLISTS,
                    title = tr(R.string.playlists_left_out_of_your_taste),
                    note = tr(R.string.they_play_as_usual_but_don),
                    list = playlists,
                ) { exclusions.setPlaylist(it, false) }
                ExclusionsSection(
                    key = SONGS,
                    title = tr(R.string.songs_left_out_of_your_taste),
                    note = tr(R.string.the_same_for_single_songs),
                    list = songs,
                ) { exclusions.setSong(it, false) }
            }
        }
    }
}

@Composable
private fun ExclusionsSection(
    key: String,
    title: String,
    note: String,
    list: List<Excluded>,
    artists: Boolean = false,
    bring: (Excluded) -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    Column(Modifier.fillMaxWidth().padding(top = 16.dp).testTag(ExclusionsTags.section(key))) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
        Text(note, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        if (list.isEmpty()) {
            Text(
                tr(R.string.none),
                style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 6.dp).testTag(ExclusionsTags.empty(key)),
            )
        }
        list.forEach { e ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag(ExclusionsTags.row(key, e.id)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Artwork(
                    url = e.thumbnail,
                    modifier = Modifier.size(44.dp),
                    shape = if (artists) CircleShape else RoundedCornerShape(10.dp),
                    placeholderIcon = if (artists) PrismIcons.Person else PrismIcons.Song,
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    e.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                    color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                PrismTextButton(
                    onClick = { bring(e) },
                    modifier = Modifier.testTag(ExclusionsTags.bringBack(key, e.id)),
                ) { Text(tr(R.string.bring_back)) }
            }
        }
    }
}
