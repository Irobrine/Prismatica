package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.meta.Genres
import com.prism.music.data.model.MoodItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.data.MusicSource
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.ScreenErrorState
import desktop.ui.components.ScreenLoadingState
import desktop.ui.components.loadResult
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme

private sealed interface MoodsUiState {
    data object Loading : MoodsUiState
    data class Ready(val shelves: List<Shelf>) : MoodsUiState
    data class Error(val message: String) : MoodsUiState
}

/**
 * Every mood and genre YouTube Music offers (the phone's MoodsScreen), in its own groups with two tiles to a row.
 * Loads its own state with loading, error/retry and empty states; a tile opens its Mood page.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun MoodsScreen(
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    modifier: Modifier = Modifier,
    /** Adds Prism's first "Picked for you" group of the best tiles across every section. */
    pickedGroup: Boolean = false,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    var retryTick by remember { mutableIntStateOf(0) }
    var uiState by remember(musicSource) { mutableStateOf<MoodsUiState>(MoodsUiState.Loading) }

    LaunchedEffect(musicSource, retryTick) {
        uiState = MoodsUiState.Loading
        uiState = loadResult { musicSource.moodsAndGenres() }.fold(
            onSuccess = { MoodsUiState.Ready(it) },
            onFailure = { MoodsUiState.Error(desktop.offline.offlineErrorMessage(it, tr(R.string.d_explore_category_error))) },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_moods"),
    ) {
        Text(
            text = tr(R.string.moods_genres),
            style = MaterialTheme.typography.displaySmall,
            color = colors.material.onSurface,
            modifier = Modifier.testTag("moods_title"),
        )
        Text(
            text = tr(R.string.best_fits_for_you_first),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.material.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Spacer(Modifier.height(spacing.md))

        when (val state = uiState) {
            MoodsUiState.Loading -> ScreenLoadingState(
                label = tr(R.string.d_loading),
                tag = "moods_loading",
                modifier = Modifier.weight(1f),
            )

            is MoodsUiState.Error -> ScreenErrorState(
                title = tr(R.string.d_explore_category_error),
                message = state.message,
                onRetry = { retryTick++ },
                tag = "moods_error",
                retryTag = "moods_retry",
                modifier = Modifier.weight(1f),
            )

            is MoodsUiState.Ready -> {
                val sections = remember(state.shelves) {
                    state.shelves.mapNotNull { shelf ->
                        val tiles = shelf.items.filterIsInstance<MoodItem>().filter { !Genres.isRegional(it.title) }
                        if (tiles.isEmpty()) null else shelf.title to tiles
                    }
                }
                val groups = remember(sections, pickedGroup) {
                    if (!pickedGroup) sections
                    else {
                        val picks = sections.flatMap { (_, tiles) -> tiles }.distinctBy { it.id + "|" + it.params }.take(12)
                        (if (picks.isEmpty()) emptyList() else listOf(tr(R.string.picked_for_you) to picks)) + sections
                    }
                }
                if (groups.isEmpty()) {
                    ScreenEmptyState(
                        title = tr(R.string.nothing_here_yet),
                        tag = "moods_empty",
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        groups.forEachIndexed { g, (title, tiles) ->
                            Box(Modifier.padding(top = 14.dp, bottom = 6.dp).testTag("moods_${g}_title")) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleLarge,
                                    color = colors.material.onSurface,
                                    modifier = Modifier.testTag("moods_group_$g"),
                                )
                            }
                            tiles.chunked(2).forEachIndexed { r, pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("moods_${g}_row_$r"),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    pair.forEach { mood ->
                                        MoodPageTile(
                                            mood = mood,
                                            onClick = { onNavigate(Route.Mood(mood.id, mood.params, mood.title)) },
                                            modifier = Modifier.weight(1f).testTag("moods_${g}_item_${mood.id}"),
                                        )
                                    }
                                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                        Spacer(Modifier.height(spacing.lg))
                    }
                }
            }
        }
    }
}

/** A mood or genre on the full Moods page: its color deepening across the tile, its name in white (the phone's tile). */
@Composable
private fun MoodPageTile(
    mood: MoodItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val base = remember(mood.color, colors.material.primary) {
        if (mood.color != 0L) Color((mood.color or 0xFF000000L).toInt()) else colors.material.primary
    }
    Box(
        modifier = modifier
            .height(84.dp)
            .clip(shapes.rounded(14.dp))
            .background(Brush.linearGradient(listOf(base, base.copy(alpha = 0.55f).compositeOver(Color.Black))))
            .border(1.dp, colors.sidebarBorder, shapes.rounded(14.dp))
            .clickable(onClickLabel = mood.title, onClick = onClick),
    ) {
        Text(
            text = mood.title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Medium,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomStart).padding(12.dp),
        )
    }
}
