package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.trp
import com.prism.music.ui.components.Artwork
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismChip
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.theme.PrismTokens
import desktop.data.ArtistPrefs
import desktop.data.FavoriteArtist
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CancellationException

/** A genre Prism can pick artists from (YouTube Music's own genres). */
data class PickGenre(val id: String, val title: String, val params: String? = null)

/** An artist on the picker: YouTube id, name, and a picture if one's known. */
data class PickArtist(val id: String, val name: String, val thumbnail: String? = null)

/** Tags for tests. */
object PickArtistsTags {
    const val SCREEN = "pick_artists"
    const val BACK = "pick_artists_back"
    const val SKIP = "pick_artists_skip"
    const val DONE = "pick_artists_done"
    const val SEARCH = "pick_artists_search"
    const val SEARCH_ACTION = "pick_artists_search_action"
    const val GENRES = "pick_artists_genres"
    const val FAVORITES = "pick_artists_favorites"
    const val LOADING = "pick_artists_loading"
    const val OFFLINE = "pick_artists_offline"
    const val EMPTY = "pick_artists_empty"
    fun genre(id: String) = "pick_artists_genre_$id"
    fun artist(id: String) = "pick_artists_artist_$id"
    fun favorite(id: String) = "pick_artists_favorite_$id"
}

private const val DEFAULT_POP = "pop"
private const val DEFAULT_HIP_HOP = "hip-hop"
private const val DEFAULT_ROCK = "rock"

/** Genre names come in the listener's language: where none of the English ones is there, the first few. */
internal fun startingGenres(all: List<PickGenre>): List<PickGenre> =
    all.filter { it.title.lowercase() in setOf(DEFAULT_POP, DEFAULT_HIP_HOP, DEFAULT_ROCK) }.ifEmpty { all.take(3) }

private suspend fun <T> attempt(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Throwable) {
    null
}

/**
 * "Pick artists you like" (the phone's PickArtistsScreen): genres from YouTube Music's own Genres, or a search; picked
 * artists are starred in the shared [ArtistPrefs] store on this computer only, and shape the mixes and Release Radar.
 * The network reads are injected ([loadGenres], [loadArtists], [searchArtists]) so the screen itself has no Android or
 * YouTube code. [onboarding]: shown during set-up, with a Skip; otherwise it's the Your artists page with Back.
 * [onChanged] lets the owner refresh Made for you / Release Radar when the starred list changed on finishing.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PickArtistsScreen(
    artistPrefs: ArtistPrefs,
    onboarding: Boolean,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 0.dp,
    online: Boolean = true,
    loadGenres: suspend () -> List<PickGenre> = { emptyList() },
    loadArtists: suspend (List<PickGenre>) -> List<PickArtist> = { emptyList() },
    searchArtists: suspend (String) -> List<PickArtist> = { emptyList() },
    onChanged: () -> Unit = {},
) {
    val colors = PrismDesktopTheme.colors
    val favorites by artistPrefs.favorites.collectAsState()
    val startedWith = remember { favorites.map { it.id }.toSet() }

    var genres by remember { mutableStateOf<List<PickGenre>?>(null) }
    LaunchedEffect(online) {
        if (genres.isNullOrEmpty()) {
            genres = attempt { loadGenres() }?.takeIf { it.isNotEmpty() } ?: emptyList()
        }
    }
    val picked = remember { mutableStateListOf<PickGenre>() }
    var query by remember { mutableStateOf("") }
    var searched by remember { mutableStateOf<String?>(null) }
    val genreCache = remember { HashMap<String, List<PickArtist>>() }
    var artists by remember { mutableStateOf<List<PickArtist>?>(null) }
    LaunchedEffect(picked.toList(), searched, genres, online) {
        val q = searched
        artists = null
        artists = if (!q.isNullOrBlank()) {
            attempt { searchArtists(q) } ?: emptyList()
        } else {
            val g = genres ?: return@LaunchedEffect
            val chosen = picked.toList().ifEmpty { startingGenres(g) }
            val key = chosen.joinToString(",") { it.id + "|" + (it.params ?: "") }
            genreCache[key] ?: (attempt { loadArtists(chosen) } ?: emptyList())
                .also { if (it.isNotEmpty()) genreCache[key] = it }
        }
    }

    fun submitSearch() {
        val q = query.trim()
        searched = q.ifEmpty { null }
    }

    fun finish() {
        if (favorites.map { it.id }.toSet() != startedWith) onChanged()
        onDone()
    }

    Column(
        modifier.fillMaxSize().padding(bottom = if (bottomPadding > 0.dp) bottomPadding else 12.dp)
            .testTag(PickArtistsTags.SCREEN),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!onboarding) {
                IconButton(onClick = { finish() }, modifier = Modifier.testTag(PickArtistsTags.BACK)) {
                    Icon(PrismIcons.ArrowBack, tr(R.string.back), Modifier.size(20.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            if (onboarding) {
                PrismTextButton(onClick = { finish() }, modifier = Modifier.testTag(PickArtistsTags.SKIP)) {
                    Text(tr(R.string.skip))
                }
            }
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(
                tr(R.string.pick_artists_you_like), style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Medium, color = colors.material.onSurface,
            )
            Text(
                tr(R.string.they_shape_your_daily_mixes_and),
                style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it; if (it.isBlank()) searched = null },
                modifier = Modifier.fillMaxWidth().testTag(PickArtistsTags.SEARCH),
                singleLine = true,
                placeholder = { Text(tr(R.string.search_for_an_artist)) },
                leadingIcon = { Icon(PrismIcons.Search, null) },
                trailingIcon = {
                    IconButton(onClick = { submitSearch() }, modifier = Modifier.testTag(PickArtistsTags.SEARCH_ACTION)) {
                        Icon(PrismIcons.Search, tr(R.string.search_for_an_artist))
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
            )
        }
        LazyVerticalGrid(
            GridCells.Adaptive(104.dp), Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (searched.isNullOrBlank() && favorites.isNotEmpty()) {
                item(key = "your_artists", span = { GridItemSpan(maxLineSpan) }) {
                    Column(
                        Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag(PickArtistsTags.FAVORITES),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            trp(R.plurals.your_n_artists, favorites.size),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
                            favorites.forEach { a ->
                                item(key = "fav:${a.id}") {
                                    Column(
                                        Modifier.width(80.dp).clip(LocalUi.current.tile)
                                            .clickable { artistPrefs.setFavorite(a, false) }
                                            .testTag(PickArtistsTags.favorite(a.id)).padding(4.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Box {
                                            Artwork(
                                                url = a.thumbnail, modifier = Modifier.size(64.dp), shape = CircleShape,
                                                placeholderIcon = PrismIcons.Person,
                                            )
                                            Box(
                                                Modifier.size(64.dp).clip(CircleShape)
                                                    .background(Color.Black.copy(alpha = 0.45f))
                                                    .border(2.5.dp, PrismTokens.spectrumRing(), CircleShape),
                                                contentAlignment = Alignment.Center,
                                            ) { Icon(PrismIcons.Check, tr(R.string.picked), tint = Color.White, modifier = Modifier.size(26.dp)) }
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            a.name, style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (searched.isNullOrBlank() && genres != null) {
                item(key = "genres", span = { GridItemSpan(maxLineSpan) }) {
                    FlowRow(
                        Modifier.fillMaxWidth().testTag(PickArtistsTags.GENRES),
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        genres.orEmpty().forEach { g ->
                            PrismChip(
                                selected = g in picked,
                                onClick = { if (g in picked) picked.remove(g) else picked.add(g) },
                                label = g.title,
                                modifier = Modifier.testTag(PickArtistsTags.genre(g.id)),
                            )
                        }
                    }
                }
            }
            val list = artists
            if (list?.isEmpty() == true && !online) {
                item(key = "offline", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        tr(R.string.you_re_offline_check_your_connection),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp).testTag(PickArtistsTags.OFFLINE),
                    )
                }
            }
            if (list == null) {
                item(key = "loading", span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        Modifier.fillMaxWidth().padding(24.dp).testTag(PickArtistsTags.LOADING),
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator(Modifier.size(30.dp)) }
                }
            } else {
                if (list.isEmpty()) {
                    item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            tr(R.string.none),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp).testTag(PickArtistsTags.EMPTY),
                        )
                    }
                }
                // A search for an artist can list one twice: each tile a key of its own.
                list.forEachIndexed { i, a ->
                    item(key = "${a.id}#$i") {
                        val on = favorites.any { it.id == a.id }
                        Column(
                            Modifier.clip(LocalUi.current.tile).clickable {
                                artistPrefs.setFavorite(FavoriteArtist(a.id, a.name, a.thumbnail), !on)
                            }.testTag(PickArtistsTags.artist(a.id)).padding(4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box {
                                Artwork(
                                    url = a.thumbnail, modifier = Modifier.size(92.dp), shape = CircleShape,
                                    placeholderIcon = PrismIcons.Person,
                                )
                                if (on) {
                                    val material = LocalUi.current.material
                                    Box(
                                        Modifier.size(92.dp).clip(CircleShape)
                                            .background(
                                                if (material) MaterialTheme.colorScheme.primary.copy(alpha = 0.9f)
                                                else Color.Black.copy(alpha = 0.45f),
                                            )
                                            .then(if (material) Modifier else Modifier.border(3.dp, PrismTokens.spectrumRing(), CircleShape)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            PrismIcons.Check, tr(R.string.picked),
                                            tint = if (material) MaterialTheme.colorScheme.onPrimary else Color.White,
                                            modifier = Modifier.size(36.dp),
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                a.name, style = MaterialTheme.typography.labelLarge, maxLines = 2,
                                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
        val count = favorites.size
        PrismButton(
            onClick = { finish() },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp).testTag(PickArtistsTags.DONE),
        ) {
            Text(if (count == 0) tr(R.string.done) else trp(R.plurals.done_n_artists, count))
        }
    }
}
