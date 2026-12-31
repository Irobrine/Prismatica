package desktop.ui.screens

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.rightClick
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.innertube.ChartCountry
import com.prism.music.data.innertube.ChartsPage
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.MoodItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeSectionConfig
import com.prism.music.data.prefs.HomeSections
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import desktop.data.EmptyMusicSource
import desktop.data.MusicSource
import desktop.offline.DesktopDownloads
import desktop.offline.DesktopNetwork
import desktop.offline.DownloadEntry
import desktop.offline.DownloadIndex
import desktop.offline.DownloadState
import desktop.offline.FileFetcher
import desktop.offline.LocalLibrary
import desktop.offline.LocalOffline
import desktop.offline.LocalTrack
import desktop.offline.Offline
import desktop.offline.OfflineCovers
import desktop.offline.SongSource
import desktop.recognize.DesktopRecognizer
import desktop.recognize.LocalRecognize
import desktop.recognize.MicProblem
import desktop.recognize.Microphone
import desktop.recognize.RecognizeParts
import desktop.recognize.RecognizeTags
import desktop.test.TestSettings
import desktop.ui.homelib.HomeLibKit.song
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Wave 5 C: Home's search, offers, speed-dial removal, downloads/local files; Explore's sections and picker; Moods. */
class HomeExploreWave5UiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private val opened = ArrayList<AutoCloseable>()

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        OfflineMode.active = false
    }

    @After fun tearDown() {
        OfflineMode.active = false
        opened.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private class WaveSource(
        var onHome: suspend (Boolean) -> List<Shelf> = { emptyList() },
        var onExplore: suspend () -> List<Shelf> = { emptyList() },
        var onMoods: suspend () -> List<Shelf> = { emptyList() },
        var onCharts: suspend (String?) -> ChartsPage = { ChartsPage(null, emptyList(), emptyList()) },
        var onBrowseMood: suspend (String, String?) -> List<Shelf> = { _, _ -> emptyList() },
    ) : MusicSource by EmptyMusicSource {
        override suspend fun home(forceRefresh: Boolean): List<Shelf> = onHome(forceRefresh)
        override suspend fun explore(): List<Shelf> = onExplore()
        override suspend fun moodsAndGenres(): List<Shelf> = onMoods()
        override suspend fun charts(country: String?): ChartsPage = onCharts(country)
        override suspend fun browseMood(browseId: String, params: String?): List<Shelf> = onBrowseMood(browseId, params)
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun textExists(text: String) = rule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun awaitRepo(repo: SettingsRepository, what: String = "", predicate: (AppSettings) -> Boolean) {
        val got = runBlocking { withTimeout(5_000) { repo.flow.first(predicate) } }
        assertTrue(what, predicate(got))
    }

    private fun homeLayout(vararg sections: HomeSectionConfig) = AppSettings().let { base ->
        base.copy(
            performanceOffered = true,
            home = base.home.copy(layout = sections.toList(), customizeButton = false),
            autoAddSections = false,
        )
    }

    // ------------------------------------------------------------------ Home: Search

    @Test fun homeSearchSectionOpensSearchWithTheSectionsNameAsPlaceholder() {
        Strings.withLanguage("en") {
            val state = mutableStateOf(homeLayout(HomeSectionConfig(HomeSections.SEARCH, "Search")))
            val navigated = mutableListOf<Route>()
            rule.setContent {
                PrismDesktopTheme(settings = state.value, systemDark = false) {
                    HomeScreen(
                        musicSource = WaveSource(),
                        onPlaySongs = { _, _ -> },
                        onNavigate = { navigated += it },
                    )
                }
            }
            rule.waitUntil(5_000) { exists("homeSearchBar") }
            assertTrue(textExists(tr(R.string.songs_albums_artists_lyrics)))
            assertFalse("no recognizer in this test", exists("homeSearchRecognize"))
            rule.onNodeWithTag("homeSearchBar").performClick()
            assertEquals(listOf<Route>(Route.Search("")), navigated)

            // Renaming the section changes the pill's placeholder.
            state.value = homeLayout(HomeSectionConfig(HomeSections.SEARCH, "Search", name = "Find music"))
            rule.waitUntil(5_000) { textExists("Find music") }
            assertTrue(textExists("Find music"))
            rule.onNodeWithTag("homeSearchBar").performClick()
            assertEquals(Route.Search(""), navigated.last())
        }
    }

    @Test fun homeSearchPillShowsRecognizeOnlyWhenThisRunHasIt() {
        Strings.withLanguage("en") {
            val recognizer = DesktopRecognizer(
                Microphone { throw MicProblem.Blocked() }, { com.prism.music.data.recognize.ShazamResult.NoMatch },
                findSong = { null }, history = { null }, scope = scope,
            )
            val settings = homeLayout(HomeSectionConfig(HomeSections.SEARCH, "Search"))
            rule.setContent {
                CompositionLocalProvider(LocalRecognize provides RecognizeParts(recognizer, play = { _, _ -> })) {
                    PrismDesktopTheme(settings = settings, systemDark = false) {
                        HomeScreen(
                            musicSource = WaveSource(), onPlaySongs = { _, _ -> }, onNavigate = {},
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { exists("homeSearchRecognize") }
            rule.onNodeWithTag("homeSearchRecognize", useUnmergedTree = true).assertIsDisplayed()
            assertFalse("the old shared tag is not used on Home", exists(RecognizeTags.BUTTON))
        }
    }

    // ------------------------------------------------------------------ Home: offers and offline note

    @Test fun performanceAndSmartDownloadsOffersPersistTheirAnswers() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            repo.setOnboarded(true)
            awaitRepo(repo, "onboarded") { it.onboarded }
            rule.setContent {
                val s by repo.flow.collectAsState()
                PrismDesktopTheme(settings = s, systemDark = false) {
                    HomeScreen(
                        musicSource = WaveSource(), onPlaySongs = { _, _ -> }, onNavigate = {},
                        prefs = repo, offersWait = false,
                    )
                }
            }
            rule.waitUntil(5_000) { exists("home_performance_offer") && exists("home_smart_downloads_offer") }

            rule.onNodeWithTag("home_performance_no_thanks").performClick()
            awaitRepo(repo, "performance offered recorded") { it.performanceOffered }
            rule.waitUntil(5_000) { !exists("home_performance_offer") }

            rule.onNodeWithTag("home_smart_downloads_not_now").performClick()
            rule.waitUntil(5_000) { !exists("home_smart_downloads_offer") }
            runBlocking { withTimeout(5_000) { while (!repo.smartDownloadsChosen()) delay(10) } }
            assertTrue("the answer is stored", runBlocking { repo.smartDownloadsChosen() })
            assertFalse(repo.current.smartDownloads)
        }
    }

    @Test fun performanceOfferTurnOnSetsPerformanceModeAndClosesTheOffer() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            rule.setContent {
                val s by repo.flow.collectAsState()
                PrismDesktopTheme(settings = s, systemDark = false) {
                    HomeScreen(
                        musicSource = WaveSource(), onPlaySongs = { _, _ -> }, onNavigate = {},
                        prefs = repo, offersWait = false,
                    )
                }
            }
            rule.waitUntil(5_000) { exists("home_performance_offer") }
            rule.onNodeWithTag("home_performance_turn_on").performClick()
            awaitRepo(repo, "performance mode on") { it.performanceMode && it.performanceOffered }
            rule.waitUntil(5_000) { !exists("home_performance_offer") }
        }
    }

    @Test fun offersWaitHidesBothOfferCards() {
        Strings.withLanguage("en") {
            // offersWait (First steps pending) keeps both cards away even on an eligible fresh store.
            val waiting = TestSettings.fresh()
            waiting.setOnboarded(true)
            awaitRepo(waiting, "onboarded") { it.onboarded }
            rule.setContent {
                val s by waiting.flow.collectAsState()
                PrismDesktopTheme(settings = s, systemDark = false) {
                    HomeScreen(
                        musicSource = WaveSource(), onPlaySongs = { _, _ -> }, onNavigate = {},
                        prefs = waiting, offersWait = true,
                    )
                }
            }
            rule.waitForIdle()
            assertFalse(exists("home_performance_offer"))
            assertFalse(exists("home_smart_downloads_offer"))
        }
    }

    @Test fun smartDownloadsOfferStaysAwayInOfflineModeAndWithoutCrashingWithoutPrefs() {
        Strings.withLanguage("en") {
            val offlineMode = AppSettings().let { it.copy(onboarded = true, behavior = it.behavior.copy(offlineMode = true)) }
            rule.setContent {
                PrismDesktopTheme(settings = offlineMode, systemDark = false) {
                    SmartDownloadsOffer(answered = false) {}
                }
            }
            rule.waitForIdle()
            assertFalse(exists("home_smart_downloads_offer"))
        }
    }

    @Test fun offlineNoteShowsFromLocalOfflineAndTurnOffClearsOfflineMode() {
        Strings.withLanguage("en") {
            val data = tmp.newFolder("offline-note")
            val downloads = DesktopDownloads(
                data,
                FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }, retryPausesMs = listOf(10)),
                scope,
            ).also { opened += it }
            val network = DesktopNetwork(scope, probe = { false }, initialOffline = true)
            val offline = Offline(downloads, network, OfflineCovers(File(data, "covers"), OkHttpClient()), scope = scope, dataDir = data)
                .also { opened += it }
            val repo = TestSettings.fresh()
            repo.setOfflineMode(true)
            awaitRepo(repo, "offline mode on") { it.behavior.offlineMode }
            rule.setContent {
                val s by repo.flow.collectAsState()
                CompositionLocalProvider(LocalOffline provides offline) {
                    PrismDesktopTheme(settings = s, systemDark = false) {
                        HomeScreen(
                            musicSource = WaveSource(), onPlaySongs = { _, _ -> }, onNavigate = {},
                            prefs = repo,
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { exists("home_offline_note") && exists("home_offline_turn_off") }
            assertTrue(textExists(tr(R.string.offline_mode)))
            rule.onNodeWithTag("home_offline_turn_off").performClick()
            rule.waitUntil(5_000) { !network.isOfflineMode() }
            awaitRepo(repo, "offline mode saved off") { !it.behavior.offlineMode }
            rule.waitUntil(5_000) { !exists("home_offline_turn_off") }
        }
    }

    // ------------------------------------------------------------------ Home: speed dial removal

    @Test fun removedSpeedDialTilesAreFilteredAndTheTileMenuCallsBack() {
        val dial = Shelf("Speed dial", items = (1..4).map { AlbumItem("dial$it", "Made-up dial $it", "Album", null) })
        val source = WaveSource(onHome = { listOf(dial) })
        val removed = mutableStateOf(setOf("dial2"))
        val removedCalls = mutableListOf<String>()
        val settings = homeLayout(HomeSectionConfig(HomeSections.SPEED_DIAL, "Speed dial"))
        rule.setContent {
            PrismDesktopTheme(settings = settings, systemDark = false) {
                HomeScreen(
                    musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = {},
                    speedDialRemoved = removed.value,
                    onRemoveFromSpeedDial = { item -> removedCalls += item.id; removed.value = removed.value + item.id },
                )
            }
        }
        rule.waitUntil(5_000) { exists("home_speed_dial") && exists("home_dial_tile_dial1") }
        assertFalse("removed tile stays away", exists("home_dial_tile_dial2"))

        rule.onNodeWithTag("home_dial_tile_dial1", useUnmergedTree = true).performScrollTo()
            .performMouseInput { moveTo(center); rightClick(center) }
        rule.waitUntil(5_000) { exists("home_dial_remove_dial1") }
        rule.onNodeWithTag("home_dial_remove_dial1", useUnmergedTree = true).performClick()
        rule.waitUntil(3_000) { removedCalls == listOf("dial1") }
        rule.waitUntil(3_000) { !exists("home_dial_tile_dial1") }
    }

    @Test fun speedDialTilesFilterRemovedIds() {
        val items = (1..5).map { AlbumItem("dial$it", "Made-up dial $it", "Album", null) }
        assertEquals(
            listOf("dial1", "dial3", "dial4", "dial5"),
            speedDialTiles(items, emptyList(), emptyList(), youtubeOnly = true, removed = setOf("dial2"), rows = 3).map { it.id },
        )
    }

    // ------------------------------------------------------------------ Home: Downloads and Local files

    private fun offlineWithDownloadsAndLocal(): Offline {
        val data = tmp.newFolder("home-downloads-local")
        val folder = File(data, "downloads").apply { mkdirs() }
        val index = DownloadIndex(File(data, "downloads.json"))
        (1..25).forEach { i ->
            val s = song(i, title = "Downloaded $i")
            val file = File(folder, "${s.id}.webm").apply { writeBytes(ByteArray(16)) }
            index.put(DownloadEntry(s.id, s, DownloadState.DONE, file = file.path, length = 16, bytes = 16, addedAt = i.toLong()))
        }
        val downloads = DesktopDownloads(
            data,
            FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }, retryPausesMs = listOf(10)),
            scope,
        ).also { opened += it }
        val tracks = (1..25).map { i ->
            LocalTrack(
                path = "C:\\Music\\Imaginary\\Local $i.mp3", size = 100, modified = 1000, title = "Local $i",
                artist = "Made-up Artist", album = "Imaginary Album", albumArtist = "Made-up Artist",
                durationMs = 180_000, track = 1, mime = "audio/mpeg",
            )
        }
        File(data, "local_files.json").writeText(Json.encodeToString(ListSerializer(LocalTrack.serializer()), tracks))
        val lib = LocalLibrary(data, scope, watch = false).also { opened += it }
        runCatching { lib.trackOf("local:none/load") }
        val network = DesktopNetwork(scope, probe = { false }, initialOffline = false)
        return Offline(
            downloads, network, OfflineCovers(File(data, "covers"), OkHttpClient()),
            scope = scope, dataDir = data, local = lib,
        ).also { opened += it }
    }

    @Test fun homeDownloadsAndLocalFilesShowTopTwentyAndOpenTheirPages() {
        val offline = offlineWithDownloadsAndLocal()
        val settings = homeLayout(
            HomeSectionConfig(HomeSections.DOWNLOADS, "Downloads"),
            HomeSectionConfig(HomeSections.LOCAL_FILES, "Local files"),
        )
        var openedDownloads = 0
        var openedLocal = 0
        rule.setContent {
            CompositionLocalProvider(LocalOffline provides offline) {
                PrismDesktopTheme(settings = settings, systemDark = false) {
                    HomeScreen(
                        musicSource = WaveSource(), onPlaySongs = { _, _ -> }, onNavigate = {},
                        onOpenDownloads = { openedDownloads++ },
                        onOpenLocalFiles = { openedLocal++ },
                    )
                }
            }
        }
        rule.waitUntil(5_000) { exists("home_downloads") && exists("home_local_files") }
        // Newest downloads first: s25..s6 are the top 20; s1 is left out.
        assertTrue(exists("home_downloads_row_item_s25"))
        assertFalse(exists("home_downloads_row_item_s1"))
        // Local tracks in order, 20 at most: the 21st is left out.
        val localSongs = offline.local!!.tracks.value.map { it.song }
        rule.waitUntil(5_000) { exists("home_local_files_row_item_${localSongs.first().id}") }
        rule.waitUntil(5_000) { exists("home_local_files_row_item_${localSongs[19].id}") }
        assertFalse(exists("home_local_files_row_item_${localSongs[20].id}"))

        rule.onNodeWithTag("home_downloads_title", useUnmergedTree = true).performScrollTo().performClick()
        rule.onNodeWithTag("home_local_files_title", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(1, openedDownloads)
        assertEquals(1, openedLocal)
    }

    // ------------------------------------------------------------------ Explore

    private val moodFocus = MoodItem("mFocus", "Focus", "p_focus", 0xFF3FA7FF)
    private val moodRegional = MoodItem("mBollywood", "Bollywood & Indian", "p_bolly", 0xFFAA3355)
    private val moodChill = MoodItem("mChill", "Chill", "p_chill", 0xFF33AA88)
    private val exploreAlbums = Shelf("New releases", items = listOf(AlbumItem("alb1", "New Dawn", "Album", null)))
    private val chartSongs = Shelf("Top songs", items = listOf(SongItem(song(1)), SongItem(song(2))))
    private val manyCountries =
        listOf(ChartCountry("US", "United States"), ChartCountry("GB", "United Kingdom")) +
            (1..23).map { i -> ChartCountry(if (i == 23) "ZA" else "C$i", if (i == 23) "South Africa" else "Country $i") }

    @Test fun exploreSectionsLoadRetryIndependentlyAndFilterRegionalMoods() {
        Strings.withLanguage("en") {
            var exploreFails = true
            var chartsFail = true
            var exploreCalls = 0
            var moodsCalls = 0
            var chartsCalls = 0
            var lastCountry: String? = null
            val source = WaveSource(
                onExplore = { exploreCalls++; if (exploreFails) error("explore down") else listOf(exploreAlbums) },
                onMoods = { moodsCalls++; listOf(Shelf("Moods & genres", items = listOf(moodFocus, moodRegional, moodChill))) },
                onCharts = { country ->
                    chartsCalls++; lastCountry = country
                    if (chartsFail) error("charts down")
                    ChartsPage(
                        ChartCountry("US", "United States"), listOf(ChartCountry("US", "United States"), ChartCountry("GB", "United Kingdom")),
                        listOf(chartSongs),
                    )
                },
            )
            var moodsMenuOpened = 0
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    ExploreScreen(
                        musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = {},
                        onOpenMoods = { moodsMenuOpened++ },
                    )
                }
            }
            rule.waitUntil(5_000) { exists("explore_error") && exists("explore_charts_error") && exists("explore_moods_0_item_mFocus") }
            assertFalse("regional mood tile is filtered out", exists("explore_moods_0_item_mBollywood"))
            assertFalse(textExists("Bollywood & Indian"))
            rule.onNodeWithTag("explore_moods_0_title", useUnmergedTree = true).performScrollTo().performClick()
            assertEquals(1, moodsMenuOpened)

            // Explore retries alone: moods isn't loaded again.
            exploreFails = false
            rule.onNodeWithTag("explore_retry", useUnmergedTree = true).performClick()
            rule.waitUntil(5_000) { exists("explore_shelf_0") }
            assertEquals(2, exploreCalls)
            assertEquals(1, moodsCalls)

            // Charts retries alone.
            chartsFail = false
            rule.onNodeWithTag("explore_charts_retry", useUnmergedTree = true).performScrollTo().performClick()
            rule.waitUntil(5_000) { exists("explore_charts_0_item_s1") }
            assertEquals(2, chartsCalls)
            assertEquals(null, lastCountry)
        }
    }

    @Test fun exploreCountryPickerListsEveryCountryAndChecksTheSelectedOne() {
        Strings.withLanguage("en") {
            var lastCountry: String? = null
            var chartsCalls = 0
            val source = WaveSource(
                onExplore = { listOf(Shelf("New releases", items = listOf(AlbumItem("alb1", "New Dawn", "Album", null)))) },
                onMoods = { emptyList() },
                onCharts = { country ->
                    chartsCalls++; lastCountry = country
                    ChartsPage(ChartCountry("US", "United States"), manyCountries, listOf(chartSongs))
                },
            )
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    ExploreScreen(musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = {})
                }
            }
            rule.waitUntil(5_000) { exists("explore_country_picker") }
            rule.onNodeWithTag("explore_country_picker").performScrollTo().performClick()
            rule.waitUntil(5_000) { exists("explore_country_dialog") }
            // More than 20 countries, and all of them are offered in the dialog (not cut at 20).
            assertTrue(exists("explore_country_option_C1"))
            assertTrue(exists("explore_country_option_ZA"))
            assertTrue(exists("explore_country_check_US"))
            assertFalse("only the selected country is checked", exists("explore_country_check_C1"))
            assertTrue(textExists("South Africa"))

            rule.onNodeWithTag("explore_country_option_ZA", useUnmergedTree = true).performScrollTo().performClick()
            rule.waitUntil(5_000) { lastCountry == "ZA" && chartsCalls >= 2 }
            rule.waitUntil(3_000) { !exists("explore_country_dialog") }
        }
    }

    @Test fun exploreChartsEmptyShowsNoChartsTextAndKeepsTheOtherSections() {
        Strings.withLanguage("en") {
            val source = WaveSource(
                onExplore = { listOf(exploreAlbums) },
                onMoods = { listOf(Shelf("Moods & genres", items = listOf(moodFocus))) },
                onCharts = { ChartsPage(ChartCountry("US", "United States"), listOf(ChartCountry("US", "United States")), emptyList()) },
            )
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    ExploreScreen(musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = {})
                }
            }
            rule.waitUntil(5_000) { exists("explore_charts_empty") && exists("explore_shelf_0") && exists("explore_moods_0_item_mFocus") }
            assertTrue(exists("explore_no_charts"))
            assertTrue(textExists(tr(R.string.explore_no_charts)))
            assertFalse(exists("explore_empty"))
        }
    }

    @Test fun exploreShowsPerSectionLoadingTags() {
        Strings.withLanguage("en") {
            val gate = CompletableDeferred<Unit>()
            val source = WaveSource(
                onExplore = { gate.await(); error("down") },
                onMoods = { gate.await(); listOf(Shelf("Moods & genres", items = listOf(moodFocus))) },
                onCharts = { gate.await(); ChartsPage(null, emptyList(), emptyList()) },
            )
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    ExploreScreen(musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = {})
                }
            }
            rule.waitUntil(5_000) { exists("explore_loading") && exists("explore_moods_loading") && exists("explore_charts_loading") }
            gate.complete(Unit)
            rule.waitUntil(5_000) { exists("explore_moods_0_item_mFocus") }
        }
    }

    @Test fun exploreAllEmptyShowsTheEmptyStateAndNoChartsText() {
        Strings.withLanguage("en") {
            val emptySource = WaveSource()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    ExploreScreen(musicSource = emptySource, onPlaySongs = { _, _ -> }, onNavigate = {})
                }
            }
            rule.waitUntil(5_000) { exists("explore_empty") }
            assertTrue(exists("explore_charts_empty"))
            assertTrue(exists("explore_no_charts"))
        }
    }

    // ------------------------------------------------------------------ Moods page

    @Test fun moodsPageShowsGroupsTwoAcrossAndOpensMoods() {
        Strings.withLanguage("en") {
            val source = WaveSource(
                onMoods = {
                    listOf(
                        Shelf("Moods", items = listOf(moodFocus, moodChill, MoodItem("mParty", "Party", "p_party", 0xFFAA33AA))),
                        Shelf("Genres", items = listOf(MoodItem("mPop", "Pop", "p_pop", 0xFF6633AA), MoodItem("mRock", "Rock", "p_rock", 0xFF333333))),
                    )
                },
            )
            val navigated = mutableListOf<Route>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    MoodsScreen(musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = { navigated += it })
                }
            }
            rule.waitUntil(5_000) { exists("moods_1_item_mPop") }
            rule.onNodeWithTag("screen_moods").assertIsDisplayed()
            assertTrue(textExists("Moods"))
            assertTrue(textExists("Genres"))
            assertTrue(exists("moods_0_row_0"))
            assertTrue(exists("moods_0_row_1"))
            rule.onNodeWithTag("moods_0_item_mFocus", useUnmergedTree = true).performScrollTo().performClick()
            assertEquals(Route.Mood("mFocus", "p_focus", "Focus"), navigated.last())
            rule.onNodeWithTag("moods_1_item_mPop", useUnmergedTree = true).performScrollTo().performClick()
            assertEquals(Route.Mood("mPop", "p_pop", "Pop"), navigated.last())
        }
    }

    @Test fun moodsPageLoadingErrorAndRetry() {
        Strings.withLanguage("en") {
            val gate = CompletableDeferred<Unit>()
            var fail = true
            val source = WaveSource(
                onMoods = {
                    if (fail) {
                        gate.await()
                        error("moods down")
                    }
                    listOf(Shelf("Moods", items = listOf(moodFocus)))
                },
            )
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    MoodsScreen(musicSource = source, onPlaySongs = { _, _ -> }, onNavigate = {})
                }
            }
            rule.waitUntil(5_000) { exists("moods_loading") }
            gate.complete(Unit)
            rule.waitUntil(5_000) { exists("moods_error") && exists("moods_retry") }
            fail = false
            rule.onNodeWithTag("moods_retry", useUnmergedTree = true).performClick()
            rule.waitUntil(5_000) { exists("moods_0_item_mFocus") }
        }
    }

    @Test fun moodsPageEmpty() {
        Strings.withLanguage("en") {
            val emptySource = WaveSource()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(performanceOffered = true), systemDark = false) {
                    MoodsScreen(musicSource = emptySource, onPlaySongs = { _, _ -> }, onNavigate = {})
                }
            }
            rule.waitUntil(5_000) { exists("moods_empty") }
        }
    }
}
