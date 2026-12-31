package desktop.scan

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import desktop.test.TestSettings
import desktop.ui.settings.SettingsActions
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsScreen
import desktop.ui.settings.SettingsScreenTags
import desktop.ui.settings.SettingsSearch
import desktop.ui.settings.pages.ScansPage
import desktop.ui.settings.resetKeys
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** A fake ScanUi for the Scans page: all rows at rest and actions recorded. */
private class FakeScanUi : ScanUi {
    override val fullRunning: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val fullState: MutableStateFlow<FullScan.State?> = MutableStateFlow(null)
    override val keptMarked: MutableStateFlow<Set<MeasureScope>> = MutableStateFlow(emptySet())
    override val measureRunning: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val measureProgress: MutableStateFlow<Pair<Int, Int>?> = MutableStateFlow(null)
    override val measureCouldnt: MutableStateFlow<List<Pair<String, String>>?> = MutableStateFlow(null)
    override val analyseRunning: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val analyseProgress: MutableStateFlow<Pair<Int, Int>?> = MutableStateFlow(null)
    override val analyseCouldnt: MutableStateFlow<List<Pair<String, String>>?> = MutableStateFlow(null)
    override val lyricsRunning: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val lyricsPaused: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val lyricsPass: MutableStateFlow<Pair<Int, Int>?> = MutableStateFlow(null)
    override val videoRunning: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val videoProgress: MutableStateFlow<Pair<Int, Int>?> = MutableStateFlow(null)

    var online = true
    val startedFull = mutableListOf<MeasureScope>()
    var stoppedFull = 0
    var resumedFull = 0
    var toggledLyrics = 0
    var startedVideos = 0
    val idsMap = mutableMapOf<MeasureScope, List<String>>()
    val leftMap = mutableMapOf<MeasureScope, Int>()
    val action = mutableListOf<String>()

    override fun online(): Boolean = online
    override fun startFull(set: MeasureScope) { startedFull += set; action += "startFull:$set" }
    override fun stopFull() { stoppedFull++; action += "stopFull" }
    override fun resumeFull() { resumedFull++; action += "resumeFull" }
    override fun stepsFor(set: MeasureScope): List<FullScan.Step> = listOf(FullScan.Step.VIDEOS, FullScan.Step.LYRICS)
    override suspend fun ids(set: MeasureScope): List<String> = idsMap[set].orEmpty()
    override suspend fun left(set: MeasureScope, lyricsDue: MutableMap<com.prism.music.data.model.Song, Boolean>): Int =
        leftMap[set] ?: 0
    override fun markScanned(set: MeasureScope, ids: List<String>) { action += "mark:$set" }
    override suspend fun pendingMeasure(ids: List<String>): List<Pair<String, String>> = ids.map { "f$it" to it }
    override suspend fun pendingAnalyse(ids: List<String>): List<Pair<String, String>> = ids.map { "a$it" to it }
    override fun keptMeasure(ids: List<String>): Int = 0
    override fun keptAnalyse(ids: List<String>): Int = 0
    override fun startMeasure(pairs: List<Pair<String, String>>, network: Boolean) { action += "startMeasure:${pairs.size}" }
    override fun stopMeasure() { action += "stopMeasure" }
    override fun resumeMeasure() { action += "resumeMeasure" }
    override fun skipFailedMeasure(form: String, song: String) { action += "skipMeasure:$form" }
    override fun scanAgainMeasure() { action += "againMeasure" }
    override fun startAnalyse(pairs: List<Pair<String, String>>, network: Boolean) { action += "startAnalyse:${pairs.size}" }
    override fun stopAnalyse() { action += "stopAnalyse" }
    override fun resumeAnalyse() { action += "resumeAnalyse" }
    override fun skipFailedAnalyse(form: String, song: String) { action += "skipAnalyse:$form" }
    override fun scanAgainAnalyse() { action += "againAnalyse" }
    override suspend fun songsByIds(ids: List<String>): List<com.prism.music.data.model.Song> = emptyList()
    override fun toggleLyrics() { toggledLyrics++; action += "toggleLyrics" }
    override fun stopLyrics() { action += "stopLyrics" }
    override suspend fun videos(scope: VideoScope): List<com.prism.music.data.model.Song> = emptyList()
    override fun startVideos(videos: List<com.prism.music.data.model.Song>) { startedVideos++; action += "startVideos" }
    override fun stopVideos() { action += "stopVideos" }
    override fun resumeVideos() { action += "resumeVideos" }
}

/** Desktop Scans settings page: groups and rows, settings writes, reset, search, navigation and no Android-only rows. */
class ScansPageUiTest {
    @get:Rule val rule = createComposeRule()

    private fun show(repo: SettingsRepository, ui: ScanUi, onOpen: (SettingsPage) -> Unit = {}) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            var page by remember { mutableStateOf(SettingsPage.SCANS) }
            PrismDesktopTheme(settings = s) {
                CompositionLocalProvider(LocalScanUi provides ui) {
                    SettingsScreen(
                        prefs = repo, page = page, onPage = { page = it },
                        actions = SettingsActions(openPage = onOpen),
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun waitUntil(check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!check() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("condition held", check())
    }

    @Test
    fun scansPageShowsPhoneGroupsAndItsRowsWithoutAndroidOnlyOnes() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            val ui = FakeScanUi()
            show(repo, ui)
            rule.onNodeWithTag(SettingsScreenTags.PAGE_TITLE).assertIsDisplayed()
            for (title in listOf(
                tr(R.string.scans_everything_at_once), tr(R.string.full_scan), tr(R.string.keep_sets_scanned),
                tr(R.string.measure_songs_now), tr(R.string.get_missing_lyrics), tr(R.string.update_music_videos),
            )) {
                rule.onAllNodesWithText(title)[0].performScrollTo().assertIsDisplayed()
            }
            // The groups of the other two owners are drawn too (their composables are called in order).
            for (group in listOf(
                tr(R.string.analysis_group), tr(R.string.loudness), tr(R.string.lyrics),
                tr(R.string.music_videos_label), tr(R.string.dedup_settings),
            )) {
                rule.onAllNodesWithText(group)[0].performScrollTo().assertIsDisplayed()
            }
            // Wave 5 parity: downloading each music video's song is a desktop feature now, so its switch is shown.
            rule.onAllNodesWithText(tr(R.string.download_video_songs)).assertCountEquals(1)
            // Rows at rest say nothing; no dead actions.
            ui.action.clear()
            rule.onNodeWithText(tr(R.string.get_missing_lyrics)).performScrollTo().performClick()
            rule.waitForIdle()
            assertEquals(listOf("toggleLyrics"), ui.action)
        }
    }

    @Test
    fun keepSetsSwitchWritesItsKeyAndResetRestoresIt() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            show(repo, FakeScanUi())
            rule.onNodeWithText(tr(R.string.keep_sets_scanned)).performScrollTo().performClick()
            waitUntil { repo.current.behavior.keepSetsScanned }
            runBlocking { resetKeys(repo, ScansPage.keys) }
            waitUntil { !repo.current.behavior.keepSetsScanned }
            runBlocking { withTimeout(3_000) { repo.flow.first { !it.behavior.keepSetsScanned } } }
            assertFalse(repo.current.behavior.keepSetsScanned)
        }
    }

    @Test
    fun searchFindsScansRowsAndNormalizeOffLeadsToSoundQuality() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            runBlocking {
                repo.setNormalize(false)
                withTimeout(3_000) { repo.flow.first { !it.normalize } }
            }
            var opened: SettingsPage? = null
            show(repo, FakeScanUi()) { opened = it }
            val hits = listOf("Keep sets scanned", "Scan a set of songs", "Get missing lyrics", "Update music videos")
            for (q in hits) {
                val found = SettingsSearch.find(q)
                assertTrue("search finds '$q': $found", found.any { it.page == SettingsPage.SCANS })
            }
            rule.onNodeWithText(tr(R.string.scans_measure_normalize_off)).performScrollTo().assertIsDisplayed()
            rule.onAllNodesWithText(tr(R.string.measure_songs_now))[0].performScrollTo().performClick()
            rule.waitForIdle()
            assertEquals(SettingsPage.SOUND_QUALITY, opened)
        }
    }

    @Test
    fun fullScanRowStartsStopsAndShowsOfflineState() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            val ui = FakeScanUi()
            ui.online = false
            ui.idsMap[MeasureScope.LIKED] = listOf("a", "b")
            ui.leftMap[MeasureScope.LIKED] = 1
            show(repo, ui)
            rule.onNodeWithText(tr(R.string.you_re_offline_check_your_connection)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.full_scan)).performScrollTo().performClick()
            rule.waitForIdle()
            rule.onNodeWithText(MeasureScope.LIKED.title).performScrollTo().performClick()
            waitUntil { ui.startedFull == listOf(MeasureScope.LIKED) }
            ui.fullRunning.value = true
            ui.fullState.value = FullScan.State(MeasureScope.LIKED, FullScan.Step.ANALYSE, 1, 3, 0 to 2)
            rule.waitForIdle()
            rule.onAllNodesWithText(tr(R.string.full_scan))[0].performScrollTo().performClick()
            waitUntil { ui.stoppedFull == 1 }
        }
    }
}
