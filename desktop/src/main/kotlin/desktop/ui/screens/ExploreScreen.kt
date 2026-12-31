package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.innertube.ChartsPage
import com.prism.music.data.innertube.Explore
import com.prism.music.data.meta.Genres
import com.prism.music.data.model.MoodItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.data.MusicSource
import desktop.ui.components.FilterPill
import desktop.ui.components.MoodTile
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.ScreenErrorState
import desktop.ui.components.ScreenLoadingState
import desktop.ui.components.ShelfSection
import desktop.ui.components.loadResult
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme

private sealed interface SectionState<out T> {
    data object Loading : SectionState<Nothing>
    data class Ready<T>(val value: T) : SectionState<T>
    data class Error(val message: String) : SectionState<Nothing>
}

/**
 * Explore screen (the phone's Explore, 1.8.2): YouTube Music's new releases and trending, moods and genres, and charts
 * by country. The three parts load apart, so one failing leaves the others usable; each has its own loading, error and
 * retry. Regional mood tiles are left out (the phone's Genres.isRegional), and the country picker lists every country.
 */
@Composable
fun ExploreScreen(
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the full Moods page from a mood shelf's heading (defaults to Route.Moods). */
    onOpenMoods: (() -> Unit)? = null,
    /** Whether the Swipe feed entry card shows; null follows Settings' "Swipe feed" switch. */
    feedEntry: Boolean? = null,
    /** Opens the feed; null navigates to Route.Feed. */
    onOpenFeed: (() -> Unit)? = null,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val openMoods: () -> Unit = onOpenMoods ?: { onNavigate(Route.Moods) }
    val showFeed = feedEntry ?: PrismDesktopTheme.settings.behavior.swipeFeed
    val openFeed: () -> Unit = onOpenFeed ?: { onNavigate(Route.Feed) }

    var selectedCountry by remember { mutableStateOf<String?>(null) }
    var countryPickerOpen by remember { mutableStateOf(false) }
    var exploreRetry by remember { mutableIntStateOf(0) }
    var moodsRetry by remember { mutableIntStateOf(0) }
    var chartsRetry by remember { mutableIntStateOf(0) }
    var exploreState by remember(musicSource) { mutableStateOf<SectionState<List<Shelf>>>(SectionState.Loading) }
    var moodsState by remember(musicSource) { mutableStateOf<SectionState<List<Shelf>>>(SectionState.Loading) }
    var chartsState by remember(musicSource) { mutableStateOf<SectionState<ChartsPage>>(SectionState.Loading) }

    LaunchedEffect(musicSource, exploreRetry) {
        exploreState = SectionState.Loading
        exploreState = loadResult { musicSource.explore() }.fold(
            onSuccess = { SectionState.Ready(it) },
            onFailure = { SectionState.Error(desktop.offline.offlineErrorMessage(it, tr(R.string.d_explore_error))) },
        )
    }
    LaunchedEffect(musicSource, moodsRetry) {
        moodsState = SectionState.Loading
        moodsState = loadResult { musicSource.moodsAndGenres() }.fold(
            onSuccess = { SectionState.Ready(it) },
            onFailure = { SectionState.Error(desktop.offline.offlineErrorMessage(it, tr(R.string.d_explore_error))) },
        )
    }
    LaunchedEffect(musicSource, selectedCountry, chartsRetry) {
        chartsState = SectionState.Loading
        chartsState = loadResult { musicSource.charts(selectedCountry) }.fold(
            onSuccess = { SectionState.Ready(it) },
            onFailure = { SectionState.Error(desktop.offline.offlineErrorMessage(it, tr(R.string.d_explore_error))) },
        )
    }

    val moodShelves = remember(moodsState) {
        val raw = (moodsState as? SectionState.Ready<List<Shelf>>)?.value.orEmpty().filter { it.items.isNotEmpty() }
        raw.mapNotNull { shelf ->
            val items = shelf.items.filterNot { it is MoodItem && Genres.isRegional(it.title) }
            if (items.isEmpty()) null else shelf.copy(items = items)
        }
    }
    val exploreShelves = remember(exploreState, moodShelves) {
        (exploreState as? SectionState.Ready<List<Shelf>>)?.value.orEmpty().mapNotNull { shelf ->
            val items = if (Explore.isMoods(shelf)) shelf.items.filterNot { it is MoodItem && Genres.isRegional(it.title) } else shelf.items
            if (items.isEmpty()) null else shelf.copy(items = items)
        }.filter { !(moodShelves.isNotEmpty() && Explore.isMoods(it)) }
    }
    val charts = (chartsState as? SectionState.Ready<ChartsPage>)?.value
    val exploreError = exploreState as? SectionState.Error
    val moodsError = moodsState as? SectionState.Error
    val chartsError = chartsState as? SectionState.Error
    val allFailed = exploreError != null && moodsError != null && chartsError != null
    val allReady = exploreState is SectionState.Ready<*> && moodsState is SectionState.Ready<*> && chartsState is SectionState.Ready<*>
    val allEmpty = allReady && exploreShelves.isEmpty() && moodShelves.isEmpty() && (charts == null || charts.shelves.isEmpty())

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_explore"),
    ) {
        Text(
            text = tr(R.string.explore),
            style = MaterialTheme.typography.displaySmall,
            color = colors.material.onSurface,
        )
        Spacer(Modifier.height(spacing.md))

        when {
            allFailed -> {
                val message = chartsError?.message?.takeIf { it.isNotBlank() }
                    ?: exploreError?.message?.takeIf { it.isNotBlank() }
                    ?: moodsError?.message.orEmpty()
                ScreenErrorState(
                    title = tr(R.string.d_explore_error),
                    message = message,
                    onRetry = { exploreRetry++; moodsRetry++; chartsRetry++ },
                    tag = "explore_error",
                    retryTag = "explore_retry",
                    modifier = Modifier.weight(1f),
                )
            }

            allEmpty -> {
                ExploreEmpty(
                    tag = "explore_empty", chartsEmptyTag = "explore_charts_empty", noChartsTag = "explore_no_charts",
                    modifier = Modifier.weight(1f),
                )
            }

            else -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(spacing.lg),
                ) {
                    if (showFeed) FeedEntryCard(onOpen = openFeed)
                    // Explore's own shelves (new releases, trending).
                    when (val s = exploreState) {
                        SectionState.Loading -> ExploreSectionLoading("explore_loading", tr(R.string.d_explore_loading))
                        is SectionState.Error -> ExploreSectionError(
                            tag = "explore_error", retryTag = "explore_retry", title = tr(R.string.d_explore_error),
                            message = s.message, onRetry = { exploreRetry++ },
                        )
                        is SectionState.Ready<*> -> exploreShelves.forEachIndexed { idx, shelf ->
                            if (Explore.isMoods(shelf)) ExploreMoodShelfSection(
                                shelf = shelf,
                                tagPrefix = "explore_shelf_$idx",
                                onMore = openMoods,
                                onNavigate = onNavigate,
                            ) else ShelfSection(
                                shelf = shelf,
                                tagPrefix = "explore_shelf_$idx",
                                onPlaySongs = onPlaySongs,
                                onNavigate = onNavigate,
                            )
                        }
                    }

                    // Moods & genres.
                    when (val s = moodsState) {
                        SectionState.Loading -> ExploreSectionLoading("explore_moods_loading", tr(R.string.d_explore_loading))
                        is SectionState.Error -> ExploreSectionError(
                            tag = "explore_moods_error", retryTag = "explore_moods_retry", title = tr(R.string.d_explore_error),
                            message = s.message, onRetry = { moodsRetry++ },
                        )
                        is SectionState.Ready<*> -> moodShelves.forEachIndexed { idx, shelf ->
                            if (Explore.isMoods(shelf)) ExploreMoodShelfSection(
                                shelf = shelf,
                                tagPrefix = "explore_moods_$idx",
                                onMore = openMoods,
                                onNavigate = onNavigate,
                            ) else ShelfSection(
                                shelf = shelf,
                                tagPrefix = "explore_moods_$idx",
                                onPlaySongs = onPlaySongs,
                                onNavigate = onNavigate,
                            )
                        }
                    }

                    // Charts.
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = tr(R.string.explore_charts),
                            style = MaterialTheme.typography.headlineSmall,
                            color = colors.material.onSurface,
                            modifier = Modifier.testTag("explore_charts_title"),
                        )
                        when (val s = chartsState) {
                            SectionState.Loading -> ExploreSectionLoading("explore_charts_loading", tr(R.string.d_explore_loading))
                            is SectionState.Error -> ExploreSectionError(
                                tag = "explore_charts_error", retryTag = "explore_charts_retry", title = tr(R.string.d_explore_error),
                                message = s.message, onRetry = { chartsRetry++ },
                            )
                            is SectionState.Ready<*> -> charts?.let { page ->
                                val activeCode = selectedCountry ?: page.selected?.code
                                if (page.countries.size > 1) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        page.countries.take(20).forEach { country ->
                                            FilterPill(
                                                label = country.name,
                                                active = activeCode == country.code,
                                                onClick = { selectedCountry = country.code },
                                                tag = "explore_country_${country.code}",
                                            )
                                        }
                                        FilterPill(
                                            label = tr(R.string.explore_pick_country),
                                            active = false,
                                            onClick = { countryPickerOpen = true },
                                            tag = "explore_country_picker",
                                        )
                                    }
                                }
                                if (page.shelves.isEmpty()) {
                                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("explore_charts_empty")) {
                                        Text(
                                            tr(R.string.explore_no_charts),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.material.onSurfaceVariant,
                                            modifier = Modifier.testTag("explore_no_charts"),
                                        )
                                    }
                                } else {
                                    page.shelves.forEachIndexed { idx, shelf ->
                                        ShelfSection(
                                            shelf = shelf,
                                            tagPrefix = "explore_charts_$idx",
                                            onPlaySongs = onPlaySongs,
                                            onNavigate = onNavigate,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(spacing.lg))
                }
            }
        }
    }

    if (countryPickerOpen) {
        val countries = charts?.countries.orEmpty()
        ExploreCountryDialog(
            countries = countries,
            selected = selectedCountry ?: charts?.selected?.code,
            onDismiss = { countryPickerOpen = false },
            onPick = { country ->
                selectedCountry = country.code
                countryPickerOpen = false
            },
        )
    }
}

@Composable
private fun ExploreEmpty(tag: String, chartsEmptyTag: String, noChartsTag: String, modifier: Modifier = Modifier) {
    val colors = PrismDesktopTheme.colors
    Column(
        modifier = modifier.fillMaxWidth().testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = tr(R.string.d_explore_empty_title),
            style = MaterialTheme.typography.titleLarge,
            color = colors.material.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = tr(R.string.d_explore_empty_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.material.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Box(Modifier.testTag(chartsEmptyTag)) {
            Text(
                tr(R.string.explore_no_charts),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.material.onSurfaceVariant,
                modifier = Modifier.testTag(noChartsTag),
            )
        }
    }
}

@Composable
private fun ExploreSectionLoading(tag: String, label: String) {
    val colors = PrismDesktopTheme.colors
    Box(
        modifier = Modifier.fillMaxWidth().height(110.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp, color = colors.material.primary)
            Text(label, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
        }
    }
}

@Composable
private fun ExploreSectionError(tag: String, retryTag: String, title: String, message: String, onRetry: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Column(
        modifier = Modifier.fillMaxWidth().clip(shapes.rounded(16.dp)).background(colors.tileSurface)
            .padding(horizontal = 16.dp, vertical = 14.dp).testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = colors.material.onSurface)
        if (message.isNotBlank()) {
            Text(
                message, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        TextButton(onClick = onRetry, modifier = Modifier.testTag(retryTag)) { Text(tr(R.string.d_retry)) }
    }
}

/** A mood shelf on Explore: its heading with the way to the full Moods page, then its tiles. */
@Composable
private fun ExploreMoodShelfSection(
    shelf: Shelf,
    tagPrefix: String,
    onMore: (() -> Unit)?,
    onNavigate: (Route) -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag(tagPrefix)) {
        SectionTitle(shelf.title, shelf.strapline, onOpen = onMore, tag = "${tagPrefix}_title")
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            shelf.items.forEach { item ->
                if (item is MoodItem) {
                    MoodTile(
                        mood = item,
                        onClick = { onNavigate(Route.Mood(item.id, item.params, item.title)) },
                        modifier = Modifier.testTag("${tagPrefix}_item_${item.id}"),
                    )
                }
            }
        }
    }
}

private sealed interface MoodUiState {
    data object Loading : MoodUiState
    data class Ready(val shelves: List<Shelf>) : MoodUiState
    data class Error(val message: String) : MoodUiState
}

/** Mood / genre category page opened from Explore's mood tiles. */
@Composable
fun MoodScreen(
    browseId: String,
    params: String?,
    title: String,
    musicSource: MusicSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing

    var retryTick by remember { mutableIntStateOf(0) }
    var uiState by remember(browseId, params, musicSource) { mutableStateOf<MoodUiState>(MoodUiState.Loading) }

    LaunchedEffect(browseId, params, musicSource, retryTick) {
        uiState = MoodUiState.Loading
        uiState = loadResult { musicSource.browseMood(browseId, params) }
            .fold(
                onSuccess = { MoodUiState.Ready(it.filter { s -> s.items.isNotEmpty() }) },
                onFailure = { MoodUiState.Error(desktop.offline.offlineErrorMessage(it, tr(R.string.d_explore_category_error))) },
            )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_mood"),
    ) {
        Text(
            text = title.ifBlank { tr(R.string.moods_genres) },
            style = MaterialTheme.typography.displaySmall,
            color = colors.material.onSurface,
        )
        Spacer(Modifier.height(spacing.md))

        when (val state = uiState) {
            MoodUiState.Loading -> ScreenLoadingState(tr(R.string.d_loading), "mood_loading", Modifier.weight(1f))
            is MoodUiState.Error -> ScreenErrorState(
                title = tr(R.string.d_explore_category_error),
                message = state.message,
                onRetry = { retryTick++ },
                tag = "mood_error",
                retryTag = "mood_retry",
                modifier = Modifier.weight(1f),
            )
            is MoodUiState.Ready -> {
                if (state.shelves.isEmpty()) {
                    ScreenEmptyState(tr(R.string.nothing_here_yet), tag = "mood_empty", modifier = Modifier.weight(1f))
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(spacing.lg),
                    ) {
                        state.shelves.forEachIndexed { idx, shelf ->
                            ShelfSection(
                                shelf = shelf,
                                tagPrefix = "mood_shelf_$idx",
                                onPlaySongs = onPlaySongs,
                                onNavigate = onNavigate,
                            )
                        }
                        Spacer(Modifier.height(spacing.lg))
                    }
                }
            }
        }
    }
}
