package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.formatDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import desktop.ui.components.CoverArt
import desktop.ui.components.SongActions
import desktop.ui.components.SongMenuButton
import desktop.ui.components.loadResult
import desktop.ui.components.onSecondaryClick
import desktop.ui.state.Route
import desktop.ui.state.SearchSections
import com.prism.music.R
import com.prism.music.data.ExplicitFilter
import com.prism.music.tr
import desktop.search.LYRICS_MODE_HITS
import desktop.search.LyricHit
import desktop.search.LyricSearch
import desktop.search.LyricsModeToggle
import desktop.search.LyricsSearchService
import desktop.search.OfflineOnThisPhone
import desktop.search.OnThisPhoneData
import desktop.search.OnThisPhoneResults
import desktop.search.OnThisPhoneSource
import desktop.search.PhoneSearchIndex
import desktop.search.SavedLyricMatch
import desktop.search.lyricsHitsForResults
import desktop.search.onThisPhoneResults
import desktop.search.onThisPhoneTopHits
import desktop.search.rememberLyricsMode
import desktop.search.resolveSavedLyricHits
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme

internal enum class SearchTab(private val labelId: Int) {
    ALL(R.string.all),
    SONGS(R.string.songs),
    ALBUMS(R.string.albums),
    ARTISTS(R.string.artists),
    PLAYLISTS(R.string.playlists),
    PHONE(R.string.on_this_phone);

    val label: String get() = tr(labelId)
}

private sealed interface SearchUiState {
    data object Idle : SearchUiState
    data object Loading : SearchUiState
    data class Ready(val sections: SearchSections) : SearchUiState
    data class Error(val message: String) : SearchUiState
}

/** Search's results as shown: without explicit songs when "Hide them" is set (#216, the phone's ExplicitFilter.items). */
internal fun searchShown(sections: SearchSections, explicit: com.prism.music.data.prefs.ExplicitContent): SearchSections =
    sections.copy(songs = com.prism.music.data.ExplicitFilter.shown(explicit, sections.songs))

/** Live Search screen backed by [SearchSource] (Prism's `YouTubeMusic.search` in production). */
@Composable
fun SearchScreen(
    query: String,
    searchSource: SearchSource,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onNavigate: (Route) -> Unit = {},
    songActions: SongActions = SongActions.None,
    modifier: Modifier = Modifier,
    /** Moods & genres and your artists for the page before you type (Settings → Home & library → Arrange Search). */
    musicSource: desktop.data.MusicSource = desktop.data.EmptyMusicSource,
    listening: desktop.data.ListeningData = desktop.data.ListeningData.None,
    signedIn: Boolean = false,
    /** Recent searches (kept as the phone keeps them), shown before you type; null shows none. */
    recentSearches: desktop.data.RecentSearches? = null,
    /** A recent search clicked: search for it again (the search box takes it too). */
    onSearchFor: (String) -> Unit = {},
    /** Whether YouTube Music is reachable; offline opens Search on "On this phone" (when false). */
    online: Boolean = true,
    /** The songs on this computer (music folders and finished downloads); null: LocalOffline's when present. */
    onThisPhone: OnThisPhoneSource? = null,
    /** Line hits and saved-lyrics matches; null: none (Main passes the production service). */
    lyricsSearch: LyricsSearchService? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val spacing = PrismDesktopTheme.spacing
    val settings = PrismDesktopTheme.settings
    val offline = desktop.offline.LocalOffline.current
    val onlineNow = online && (offline?.network?.isOnline() ?: true)
    val scope = rememberCoroutineScope()
    val lyricsMode = rememberLyricsMode()
    val trimmed = query.trim()
    val lyricsOn = lyricsMode.active(query)
    val explicit = settings.behavior.explicitContent

    // The filters in the listener's order (Search chips); Search opens on the first one (On this phone when offline).
    val tabs = remember(settings.searchChips) { searchTabOrder(settings.searchChips) }
    var selectedTab by remember(tabs, onlineNow) { mutableStateOf(defaultSearchTab(tabs, onlineNow)) }
    var retryTick by remember { mutableIntStateOf(0) }
    var uiState by remember { mutableStateOf<SearchUiState>(SearchUiState.Idle) }
    var searchedQuery by remember { mutableStateOf<String?>(null) }
    var searchedTick by remember { mutableIntStateOf(-1) }
    val fallbackPhone = remember(offline, scope) { offline?.let { OfflineOnThisPhone(it, scope) } }
    val phoneSource = onThisPhone ?: fallbackPhone
    val emptyPhone = remember { MutableStateFlow(OnThisPhoneData()) }
    val phoneData by (phoneSource?.data ?: emptyPhone).collectAsState()
    val noLyricsVersion = remember { MutableStateFlow(0) }
    val lyricsVersion by (lyricsSearch?.version ?: noLyricsVersion).collectAsState()
    LaunchedEffect(lyricsSearch) { lyricsSearch?.warm() }
    LaunchedEffect(query) { if (query.isBlank()) lyricsMode.clear() }
    // A search is kept once something it found is played or opened (the box searches as you type, so not each letter);
    // Enter in the box keeps it too (the shell). Not while history is paused.
    val paused = com.prism.music.data.HistoryPause.paused(settings.behavior)
    fun keep() { recentSearches?.add(query, paused) }
    val playKept: (List<Song>, Int) -> Unit = { list, i -> keep(); onPlaySongs(list, i) }
    val openKept: (Route) -> Unit = { r -> keep(); onNavigate(r) }

    LaunchedEffect(query, retryTick, selectedTab) {
        val q = query.trim()
        if (q.isEmpty()) {
            uiState = SearchUiState.Idle
            searchedQuery = null
            searchedTick = -1
            return@LaunchedEffect
        }
        // On this phone needs no network: no search, no spinner, no retry while it is the filter.
        if (selectedTab == SearchTab.PHONE) {
            if (searchedQuery != q) uiState = SearchUiState.Idle
            return@LaunchedEffect
        }
        // Switching between the online filters keeps the results already found for this query.
        if (searchedQuery == q && searchedTick == retryTick &&
            (uiState is SearchUiState.Ready || uiState is SearchUiState.Error)
        ) return@LaunchedEffect
        uiState = SearchUiState.Loading
        // The box searches as you type: only a pause asks YouTube.
        delay(250)
        val result = loadResult { searchSource.search(q) }
            .fold(
                onSuccess = { SearchUiState.Ready(it) },
                onFailure = { SearchUiState.Error(desktop.offline.offlineErrorMessage(it, tr(R.string.d_search_unreachable))) },
            )
        searchedQuery = q
        searchedTick = retryTick
        uiState = result
    }

    // Pre-indexed songs for "On this phone": built off the main thread when the files or downloads change.
    val fileIndex by produceState<PhoneSearchIndex?>(null, phoneData.files) {
        value = withContext(Dispatchers.Default) { PhoneSearchIndex(phoneData.files) }
    }
    val downloadIndex by produceState<PhoneSearchIndex?>(null, phoneData.downloads) {
        value = withContext(Dispatchers.Default) { PhoneSearchIndex(phoneData.downloads) }
    }
    // Your music files and downloads that match, a few of them at the top of All results (all under "On this phone").
    val onPhoneHits by produceState(emptyList<Song>(), trimmed, selectedTab, fileIndex, downloadIndex) {
        val fi = fileIndex
        val di = downloadIndex
        value = if (trimmed.isEmpty() || selectedTab != SearchTab.ALL || fi == null || di == null) emptyList()
        else withContext(Dispatchers.Default) { onThisPhoneTopHits(fi.find(trimmed), di.find(trimmed)) }
    }
    // A line of the lyrics finds its song: only queries that read like a line (four words or more) are asked, after a
    // pause, off the main thread; a cancelled search is dropped, never shown as an error.
    val lineHits by produceState(emptyList<LyricHit>(), trimmed, selectedTab, lyricsSearch) {
        value = emptyList()
        val service = lyricsSearch ?: return@produceState
        if (trimmed.isEmpty() || selectedTab != SearchTab.ALL) return@produceState
        if (!LyricSearch.readsLikeALine(LyricSearch.words(trimmed))) return@produceState
        delay(250)
        value = try {
            withContext(Dispatchers.Default) { service.find(trimmed) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }
    // Lyrics mode (saved lyrics, any query length) in All results: files and downloads here, other songs by id.
    val savedAllHits by produceState(
        emptyList<LyricHit>(), trimmed, selectedTab, lyricsOn, phoneData, lyricsVersion, lyricsSearch, explicit,
    ) {
        value = emptyList()
        val service = lyricsSearch ?: return@produceState
        if (trimmed.isEmpty() || selectedTab != SearchTab.ALL || !lyricsOn) return@produceState
        delay(120)
        value = try {
            resolveSavedLyricHits(
                service = service,
                query = trimmed,
                known = phoneData.all.associateBy { it.id },
                explicit = explicit,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }
    val lineHitsShown = remember(lineHits, explicit) { lineHits.filter { ExplicitFilter.shows(explicit, it.song) } }
    val allLyricHits = if (lyricsOn) (savedAllHits + lineHitsShown).distinctBy { it.song.id } else lineHitsShown

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_search"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = if (query.isBlank()) tr(R.string.search) else tr(R.string.d_search_results_for, query),
                style = MaterialTheme.typography.headlineMedium,
                color = colors.material.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (query.isNotBlank() || lyricsMode.on) LyricsModeToggle(lyricsMode, query)
        }
        Spacer(Modifier.height(10.dp))

        // Filter pills
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.horizontalScroll(rememberScrollState()),
        ) {
            tabs.forEach { tab ->
                val active = selectedTab == tab
                Box(
                    modifier = Modifier
                        .clip(shapes.pill)
                        .then(
                            if (active) Modifier.background(colors.chipActiveBg)
                            else Modifier.border(1.dp, colors.chipBorder, shapes.pill)
                        )
                        .clickable { selectedTab = tab }
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                        .testTag("search_tab_${tab.name.lowercase()}"),
                ) {
                    Text(
                        text = tab.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (active) colors.chipActiveText else colors.navText,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        if (query.isBlank()) {
            SearchLanding(musicSource, listening, signedIn, onNavigate, recentSearches, paused, onSearchFor)
        } else if (selectedTab == SearchTab.PHONE) {
            PhoneResults(
                query = trimmed,
                data = phoneData,
                fileIndex = fileIndex,
                downloadIndex = downloadIndex,
                lyricsOn = lyricsOn,
                lyricsSearch = lyricsSearch,
                lyricsVersion = lyricsVersion,
                onPlaySongs = playKept,
                songActions = songActions,
            )
        } else when (val state = uiState) {
            SearchUiState.Idle -> SearchLanding(musicSource, listening, signedIn, onNavigate, recentSearches, paused, onSearchFor)

            SearchUiState.Loading -> {
                Box(Modifier.fillMaxSize().testTag("search_loading"), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(color = colors.material.primary)
                        Text(
                            text = tr(R.string.d_search_searching),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.material.onSurfaceVariant,
                        )
                    }
                }
            }

            is SearchUiState.Error -> {
                Box(Modifier.fillMaxSize().testTag("search_error"), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = tr(R.string.d_search_failed),
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.material.onSurface,
                        )
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.material.onSurfaceVariant,
                        )
                        Button(onClick = { retryTick++ }, modifier = Modifier.testTag("search_retry")) {
                            Text(tr(R.string.d_retry))
                        }
                    }
                }
            }

            is SearchUiState.Ready -> {
                // #216: "Hide them" leaves explicit songs out of the results (albums, artists and playlists stay).
                val sections = remember(state.sections, explicit) { searchShown(state.sections, explicit) }
                val topTitle = sections.songs.firstOrNull()?.title
                val shownIds = remember(sections) {
                    HashSet<String>().apply {
                        sections.songs.forEach { add(it.id) }
                        sections.albums.forEach { add(it.id) }
                        sections.artists.forEach { add(it.id) }
                        sections.playlists.forEach { add(it.id) }
                    }
                }
                val shownTitles = remember(sections) {
                    sections.songs.map { it.title } + sections.albums.map { it.title } +
                        sections.artists.map { it.title } + sections.playlists.map { it.title }
                }
                val lyricHits = remember(allLyricHits, trimmed, topTitle, shownIds, shownTitles, lyricsOn, selectedTab) {
                    if (selectedTab == SearchTab.ALL) {
                        lyricsHitsForResults(allLyricHits, trimmed, topTitle, shownIds, shownTitles, lyricsOn, LYRICS_MODE_HITS)
                    } else emptyList()
                }
                val phoneHits = if (selectedTab == SearchTab.ALL) onPhoneHits else emptyList()
                val hitSongs = lyricHits.map { it.song }
                if (sections.isEmpty && phoneHits.isEmpty() && lyricHits.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = tr(R.string.d_search_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.material.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Top of All results: the songs on this computer that match, up to three, with "See all" going to
                        // the On this phone chip for the full list.
                        if (selectedTab == SearchTab.ALL && phoneHits.isNotEmpty()) {
                            item("hdr_phone") {
                                SectionHeading(
                                    title = tr(R.string.on_this_phone),
                                    action = tr(R.string.see_all),
                                    actionTag = "search_on_this_phone_more",
                                    onAction = { selectedTab = SearchTab.PHONE },
                                )
                            }
                            itemsIndexed(phoneHits, key = { idx, s -> "phone_${s.id}_$idx" }) { idx, song ->
                                SearchSongRow(
                                    song = song,
                                    onClick = { playKept(phoneHits, idx) },
                                    songActions = songActions,
                                    modifier = Modifier.testTag("search_phone_song_${song.id}"),
                                )
                            }
                        }

                        // "From the lyrics": line hits (normal mode) or saved-lyrics matches in lyrics mode, with the
                        // quoted line under each row.
                        if (selectedTab == SearchTab.ALL && lyricHits.isNotEmpty()) {
                            item("hdr_lyrics") {
                                SectionHeading(tr(R.string.from_the_lyrics))
                            }
                            itemsIndexed(lyricHits, key = { idx, h -> "lyric_${h.song.id}_$idx" }) { idx, hit ->
                                SearchSongRow(
                                    song = hit.song,
                                    onClick = { playKept(hitSongs, idx) },
                                    songActions = songActions,
                                    lyricLine = hit.line,
                                    modifier = Modifier.testTag("search_lyric_song_${hit.song.id}"),
                                )
                            }
                        }

                        val showSongs = (selectedTab == SearchTab.ALL || selectedTab == SearchTab.SONGS) && sections.songs.isNotEmpty()
                        val showAlbums = (selectedTab == SearchTab.ALL || selectedTab == SearchTab.ALBUMS) && sections.albums.isNotEmpty()
                        val showArtists = (selectedTab == SearchTab.ALL || selectedTab == SearchTab.ARTISTS) && sections.artists.isNotEmpty()
                        val showPlaylists = (selectedTab == SearchTab.ALL || selectedTab == SearchTab.PLAYLISTS) && sections.playlists.isNotEmpty()

                        if (showSongs) {
                            item("hdr_songs") {
                                SectionHeading(tr(R.string.songs))
                            }
                            val visibleSongs = if (selectedTab == SearchTab.ALL) sections.songs.take(8) else sections.songs
                            itemsIndexed(visibleSongs, key = { idx, s -> "song_${s.id}_$idx" }) { idx, song ->
                                SearchSongRow(
                                    song = song,
                                    onClick = { playKept(sections.songs, idx) },
                                    songActions = songActions,
                                    modifier = Modifier.testTag("search_song_${song.id}"),
                                )
                            }
                        }

                        if (showAlbums) {
                            item("hdr_albums") {
                                Spacer(Modifier.height(8.dp))
                                SectionHeading(tr(R.string.albums))
                                BrowseCardsRow(sections.albums, circular = false, onNavigate = openKept)
                            }
                        }

                        if (showArtists) {
                            item("hdr_artists") {
                                Spacer(Modifier.height(8.dp))
                                SectionHeading(tr(R.string.artists))
                                BrowseCardsRow(sections.artists, circular = true, onNavigate = openKept)
                            }
                        }

                        if (showPlaylists) {
                            item("hdr_playlists") {
                                Spacer(Modifier.height(8.dp))
                                SectionHeading(tr(R.string.playlists))
                                BrowseCardsRow(sections.playlists, circular = false, onNavigate = openKept)
                            }
                        }

                        item("bottom_pad") { Spacer(Modifier.height(24.dp)) }
                    }
                }
            }
        }
    }
}

/**
 * Search on this phone/computer (#46): your music files and downloads whose title, artist or album has every word
 * typed, the best matches first. Files and downloads are grouped under their headings; in lyrics mode saved-lyric
 * matches among them are added after the name matches, each with its quoted line. Empty shows the phone's words.
 */
@Composable
private fun PhoneResults(
    query: String,
    data: OnThisPhoneData,
    fileIndex: PhoneSearchIndex?,
    downloadIndex: PhoneSearchIndex?,
    lyricsOn: Boolean,
    lyricsSearch: LyricsSearchService?,
    lyricsVersion: Int,
    onPlaySongs: (List<Song>, Int) -> Unit,
    songActions: SongActions,
) {
    val allIds = remember(data) { data.all.mapTo(HashSet()) { it.id } }
    // Lyrics mode: the files and downloads whose saved lyrics have what's typed, after those found by name.
    val lyricMatches by produceState(emptyList<SavedLyricMatch>(), query, lyricsOn, allIds, lyricsVersion, lyricsSearch) {
        value = emptyList()
        val service = lyricsSearch ?: return@produceState
        if (!lyricsOn || query.isBlank() || allIds.isEmpty()) return@produceState
        delay(120)
        value = try {
            withContext(Dispatchers.Default) { service.saved(query, among = allIds) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }
    val results by produceState<OnThisPhoneResults?>(null, query, data, fileIndex, downloadIndex, lyricMatches) {
        val fi = fileIndex
        val di = downloadIndex
        value = if (fi == null || di == null) null else withContext(Dispatchers.Default) {
            onThisPhoneResults(data, query, fi, di, lyricMatches)
        }
    }
    val found = results ?: return
    if (found.isEmpty) {
        Box(Modifier.fillMaxSize().testTag("search_phone_empty"), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = tr(R.string.nothing_on_this_phone_matches),
                    style = MaterialTheme.typography.titleMedium,
                    color = PrismDesktopTheme.colors.material.onSurface,
                )
                Text(
                    text = tr(R.string.your_music_files_and_downloads_are),
                    style = MaterialTheme.typography.bodyMedium,
                    color = PrismDesktopTheme.colors.material.onSurfaceVariant,
                )
            }
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("search_phone_results"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(tr(R.string.your_music_files) to found.files, tr(R.string.downloads) to found.downloads)
            .forEachIndexed { g, (title, songs) ->
                if (songs.isEmpty()) return@forEachIndexed
                item(key = "phone_h_$g") { SectionHeading(title) }
                itemsIndexed(songs, key = { idx, song -> "phone_${g}_${song.id}_$idx" }) { idx, song ->
                    SearchSongRow(
                        song = song,
                        onClick = { onPlaySongs(songs, idx) },
                        songActions = songActions,
                        lyricLine = found.lyricLines[song.id],
                        modifier = Modifier.testTag("search_phone_song_${song.id}"),
                    )
                }
            }
        item("phone_bottom_pad") { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun SectionHeading(
    title: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    actionTag: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = PrismDesktopTheme.colors
    if (onAction != null) {
        Row(
            modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = colors.material.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = action ?: tr(R.string.see_all),
                style = MaterialTheme.typography.labelLarge,
                color = colors.material.primary,
                modifier = Modifier
                    .clip(PrismDesktopTheme.shapes.rounded(8.dp))
                    .clickable(onClick = onAction)
                    .then(if (actionTag != null) Modifier.testTag(actionTag) else Modifier)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    } else {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = colors.material.onSurface,
            modifier = modifier.padding(vertical = 4.dp),
        )
    }
}

@Composable
private fun SearchSongRow(
    song: Song,
    onClick: () -> Unit,
    songActions: SongActions = SongActions.None,
    modifier: Modifier = Modifier,
    lyricLine: String? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    var menuExpanded by remember(song.id) { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shapes.rounded(12.dp))
            .background(colors.tileSurface)
            .clickable(onClick = onClick)
            .then(
                if (songActions.enabled && !song.unavailable) {
                    Modifier.onSecondaryClick { menuExpanded = true }
                } else Modifier,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CoverArt(
            thumbnail = song.thumbnail,
            seedKey = song.id,
            shape = shapes.smallArt,
            modifier = Modifier.size(46.dp),
            contentDescription = song.title,
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = song.title,
                style = MaterialTheme.typography.titleSmall,
                color = colors.material.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOfNotNull(song.artistText, song.album?.title?.takeIf { it.isNotBlank() }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.material.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (lyricLine != null) {
                Text(
                    text = "“$lyricLine”",
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                    ),
                    color = colors.material.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("search_lyric_line_${song.id}"),
                )
            }
        }
        val dur = formatDuration(song.durationSec)
        if (dur.isNotEmpty()) {
            Text(
                text = dur,
                style = MaterialTheme.typography.labelMedium,
                color = colors.material.onSurfaceVariant,
            )
        }
        if (songActions.enabled && !song.unavailable) {
            SongMenuButton(
                song = song,
                actions = songActions,
                expanded = menuExpanded,
                onExpandedChange = { menuExpanded = it },
            )
        }
    }
}

@Composable
private fun BrowseCardsRow(
    items: List<BrowseItem>,
    circular: Boolean,
    onNavigate: (Route) -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val artShape = if (circular) shapes.pill else shapes.art
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items.take(12).forEach { item ->
            Column(
                modifier = Modifier
                    .width(140.dp)
                    .clickable {
                        when (item) {
                            is AlbumItem -> onNavigate(Route.Album(item.id, item.title))
                            is ArtistItem -> onNavigate(Route.Artist(item.id, item.title))
                            is PlaylistItem -> onNavigate(Route.PlaylistPage(item.id, item.title))
                            else -> Unit
                        }
                    },
            ) {
                CoverArt(
                    thumbnail = item.thumbnail,
                    seedKey = item.id,
                    shape = artShape,
                    modifier = Modifier.size(140.dp),
                    contentDescription = item.title,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.material.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.subtitle.isNotBlank()) {
                    Text(
                        text = item.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.material.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The saved name of the "On this phone" chip (the phone's PHONE_CHIP). */
internal const val PHONE_CHIP = "PHONE"

/**
 * Which chip Search opens on: the first in the listener's order, or "On this phone" when offline (the phone's
 * default: firstChip == PHONE || !online).
 */
internal fun defaultSearchTab(tabs: List<SearchTab>, online: Boolean): SearchTab =
    if (!online) SearchTab.PHONE else tabs.firstOrNull() ?: SearchTab.PHONE

/**
 * The desktop's filters in the order of Search chips (the phone's filter names: Top results is All; community and
 * featured playlists are Playlists; Videos, podcasts and the rest have no filter of their own here and are left out).
 * The saved order is kept, including "PHONE" where the listener put it; when it isn't saved, "On this phone" comes
 * last, as on the phone.
 */
internal fun searchTabOrder(saved: List<String>): List<SearchTab> {
    val names = com.prism.music.data.innertube.SearchFilter.entries.map { it.name }
    val all = names + PHONE_CHIP
    val order = saved.filter { it in all }.distinct().let { it + all.filter { n -> n !in it } }
    return order.mapNotNull { n ->
        when (n) {
            "TOP" -> SearchTab.ALL
            "SONGS" -> SearchTab.SONGS
            "ALBUMS" -> SearchTab.ALBUMS
            "ARTISTS" -> SearchTab.ARTISTS
            "PLAYLISTS", "FEATURED_PLAYLISTS" -> SearchTab.PLAYLISTS
            PHONE_CHIP -> SearchTab.PHONE
            else -> null
        }
    }.distinct()
}

/**
 * What Search shows before you type, in the order of Arrange Search, the ones left out hidden: your recent searches, your
 * artists, Moods & genres and the line to Explore. (Recently opened, the phone's other half of Recent, waits for the
 * desktop to keep what was opened.)
 */
@Composable
private fun SearchLanding(
    musicSource: desktop.data.MusicSource, listening: desktop.data.ListeningData, signedIn: Boolean, onNavigate: (Route) -> Unit,
    recentSearches: desktop.data.RecentSearches?, paused: Boolean, onSearchFor: (String) -> Unit,
) {
    val settings = PrismDesktopTheme.settings
    val colors = PrismDesktopTheme.colors
    val sections = settings.searchSections
    val artists by androidx.compose.runtime.produceState(emptyList<ArtistItem>(), musicSource, listening, signedIn, sections) {
        if (com.prism.music.data.prefs.SearchSection.ARTISTS !in sections) return@produceState
        val fromLibrary = if (signedIn) runCatching { musicSource.library().artists }.getOrDefault(emptyList()) else emptyList()
        // The artists played most here, then the library's.
        val played = runCatching { desktop.data.playCounts(listening.plays()) }.getOrDefault(emptyList())
            .mapNotNull { (song, _) -> song.artists.firstOrNull { !it.id.isNullOrBlank() }?.let { ArtistItem(it.id!!, it.name, "", song.thumbnail) } }
        value = (played + fromLibrary).distinctBy { it.id }.take(20)
    }
    val moods by androidx.compose.runtime.produceState(emptyList<com.prism.music.data.model.MoodItem>(), musicSource, sections) {
        if (com.prism.music.data.prefs.SearchSection.MOODS !in sections) return@produceState
        value = runCatching { musicSource.moodsAndGenres() }.getOrDefault(emptyList()).flatMap { it.items }
            .filterIsInstance<com.prism.music.data.model.MoodItem>().take(24)
    }
    LazyColumn(Modifier.fillMaxSize().testTag("search_landing"), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        sections.forEach { section ->
            when (section) {
                com.prism.music.data.prefs.SearchSection.ARTISTS -> if (artists.isNotEmpty()) item("artists") {
                    Column(Modifier.testTag("search_landing_artists")) {
                        SectionHeading(tr(R.string.your_artists))
                        BrowseCardsRow(artists, circular = true, onNavigate = onNavigate)
                    }
                }
                com.prism.music.data.prefs.SearchSection.MOODS -> if (moods.isNotEmpty()) item("moods") {
                    Column(Modifier.testTag("search_landing_moods")) {
                        SectionHeading(tr(R.string.moods_genres))
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            moods.forEach { m -> desktop.ui.components.MoodTile(m, onClick = { onNavigate(Route.Mood(m.id, m.params, m.title)) }) }
                        }
                    }
                }
                com.prism.music.data.prefs.SearchSection.EXPLORE -> item("explore") {
                    Column(
                        Modifier.fillMaxWidth().clickable { onNavigate(Route.Explore) }.padding(vertical = 4.dp).testTag("search_landing_explore"),
                    ) {
                        SectionHeading(tr(R.string.explore))
                        Text(tr(R.string.explore_strapline), style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant)
                    }
                }
                com.prism.music.data.prefs.SearchSection.RECENT -> if (recentSearches != null) item("recent") {
                    val kept by recentSearches.items.collectAsState()
                    val shown = if (paused) emptyList() else kept
                    if (shown.isNotEmpty()) Column(Modifier.testTag("search_landing_recent")) {
                        SectionHeading(tr(R.string.recent_searches))
                        RecentSearchChips(shown, onPick = { q -> recentSearches.add(q, paused); onSearchFor(q) }, onRemove = recentSearches::remove, onClearAll = recentSearches::clear)
                    }
                }
            }
        }
        item("hint") {
            Text(tr(R.string.d_search_hint), style = MaterialTheme.typography.bodyMedium, color = colors.material.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

/**
 * Recent searches as chips (the phone's RecentSearchChips, #477): the newest [desktop.data.RecentSearches.SHOWN] first,
 * the rest behind "Show all"; each chip's × (or a right-click) takes it away, "Clear all" every one.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun RecentSearchChips(recents: List<String>, onPick: (String) -> Unit, onRemove: (String) -> Unit, onClearAll: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    var all by remember { mutableStateOf(false) }
    Column {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            (if (all) recents else recents.take(desktop.data.RecentSearches.SHOWN)).forEach { r ->
                Row(
                    Modifier.clip(shapes.pill).border(1.dp, colors.chipBorder, shapes.pill).clickable { onPick(r) }
                        .onSecondaryClick { onRemove(r) }
                        .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp).testTag("search_recent:$r"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.Icon(com.prism.music.ui.theme.PrismIcons.History, null, Modifier.size(15.dp), tint = colors.material.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Text(r, style = MaterialTheme.typography.labelLarge, color = colors.material.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(2.dp))
                    Box(
                        Modifier.size(22.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable { onRemove(r) }.testTag("search_recent_remove:$r"),
                        contentAlignment = Alignment.Center,
                    ) {
                        androidx.compose.material3.Icon(com.prism.music.ui.theme.PrismIcons.Close, tr(R.string.remove), Modifier.size(13.dp), tint = colors.material.onSurfaceVariant)
                    }
                }
            }
        }
        Row(Modifier.padding(top = 4.dp)) {
            if (!all && recents.size > desktop.data.RecentSearches.SHOWN) androidx.compose.material3.TextButton({ all = true }, Modifier.testTag("search_recent_show_all")) { Text(tr(R.string.show_all)) }
            androidx.compose.material3.TextButton(onClearAll, Modifier.testTag("search_recent_clear")) { Text(tr(R.string.clear_all)) }
        }
    }
}
