package desktop.scan.dedup

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import desktop.test.TestSettings
import desktop.ui.library.DedupManagerDialog
import desktop.ui.settings.PageContext
import desktop.ui.settings.SettingsActions
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The Scans → Duplicate songs settings group and the manager sheet, with a fake controller and real settings. */
class DedupScansUiTest {
    @get:Rule val rule = createComposeRule()

    private class FakeController : DedupController {
        override val groups = MutableStateFlow<List<Grouping.Group>>(emptyList())
        override val suggestions = MutableStateFlow<List<Relation>>(emptyList())
        override val pins = MutableStateFlow<Set<String>>(emptySet())
        override val relations = MutableStateFlow<List<Relation>>(emptyList())
        override val exclusions = MutableStateFlow<Set<String>>(emptySet())
        override val running = MutableStateFlow(false)
        override val progress = MutableStateFlow<Pair<Int, Int>?>(null)
        override val indexOutdated = MutableStateFlow(false)
        override val failedCount = MutableStateFlow(0)
        val songsMap = HashMap<String, Song>()
        val infoMap = HashMap<String, DedupFileInfo>()
        val confirmed = ArrayList<Pair<String, String>>()
        val separated = ArrayList<Pair<String, String>>()
        val pinned = ArrayList<Pair<String, Boolean>>()
        val excluded = ArrayList<Pair<String, Boolean>>()
        val added = ArrayList<Pair<String, String>>()
        val merged = ArrayList<Pair<Collection<String>, Collection<String>>>()
        val moved = ArrayList<Triple<String, Collection<String>, Collection<String>>>()
        var started = 0
        var stopped = 0
        var closed = 0
        var playSupported = false

        override fun start(owner: String?, runId: String?) {
            started++
            running.value = true
            progress.value = 1 to 2
        }

        override fun stop(expectedRunId: String?, requireMatch: Boolean) {
            stopped++
            running.value = false
        }

        override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?) = false
        override suspend fun refresh() {}
        override suspend fun confirm(a: String, b: String) { confirmed += a to b }
        override suspend fun addManual(a: String, b: String) { added += a to b }
        override suspend fun separate(a: String, b: String) { separated += a to b }
        override suspend fun undoSeparation(a: String, b: String) {}
        override suspend fun removeMembership(a: String, b: String) {}
        override suspend fun mergeGroups(a: Collection<String>, b: Collection<String>) { merged += a to b }
        override suspend fun move(id: String, from: Collection<String>, to: Collection<String>) { moved += Triple(id, from, to) }
        override suspend fun setPin(songId: String, on: Boolean) {
            pinned += songId to on
            pins.value = if (on) pins.value + songId else pins.value - songId
        }
        override suspend fun setExclusion(key: String, on: Boolean) {
            excluded += key to on
            exclusions.value = if (on) exclusions.value + key else exclusions.value - key
        }

        override fun enabled(scope: DedupScope) = true
        override fun views(scope: DedupScope, candidates: List<Candidate>) = DedupViews(groups.value, candidates, true)
        override fun candidates(songs: List<Song>) = songs.map { Candidate(it.id, it.isVideo, infoMap[it.id]?.quality ?: Quality()) }
        override fun candidatesFor(ids: Collection<String>) =
            ids.map { Candidate(it, false, infoMap[it]?.quality ?: Quality(), pinned = it in pins.value) }
        override fun representative(members: Set<String>) =
            if (members.isEmpty()) null else Representative.select(candidatesFor(members), members)
        override fun knownSongs(): Map<String, Song> = songsMap.toMap()
        override suspend fun songsById(ids: List<String>): Map<String, Song> =
            ids.mapNotNull { id -> songsMap[id]?.let { id to it } }.toMap()
        override fun fileInfo(id: String) = infoMap[id]
        override fun fileKey(songId: String) = if (infoMap.containsKey(songId)) "local:$songId" else null
        override fun qualityOf(id: String) = infoMap[id]?.quality ?: Quality()
        override val canCompare get() = playSupported
        override fun comparePair(a: Song, b: Song) = playSupported
        override fun close() { closed++ }
    }

    private fun song(id: String, title: String) = Song(id, title, durationSec = 180)

    private fun setUpGroup(controller: DedupController?, repo: SettingsRepository) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s) {
                CompositionLocalProvider(LocalDedup provides controller) {
                    Box(Modifier.width(760.dp)) {
                        DedupScansGroup(PageContext(s, repo, null, SettingsActions()))
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun await(timeoutMs: Long = 3_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("condition not met in ${timeoutMs}ms", cond())
    }

    @Test
    fun groupShowsRowsStartsStopsAndHidesCellularRow() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            val fake = FakeController()
            setUpGroup(fake, repo)

            rule.onNodeWithText(tr(R.string.dedup_scan_now)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.dedup_hide)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.scans_dedup_per_section)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.scans_dedup_see)).assertIsDisplayed()
            assertTrue(
                "mobile data row must be omitted on desktop",
                rule.onAllNodesWithText(tr(R.string.dedup_scan_cellular)).fetchSemanticsNodes().isEmpty(),
            )

            rule.onNodeWithText(tr(R.string.dedup_scan_now)).performClick()
            rule.waitForIdle()
            assertEquals(1, fake.started)
            rule.onNodeWithText(tr(R.string.dedup_scan_progress, 1, 2)).assertIsDisplayed()

            rule.onNodeWithText(tr(R.string.dedup_scan_now)).performClick()
            rule.waitForIdle()
            assertEquals(1, fake.stopped)
            assertTrue(!fake.running.value)
        }
    }

    @Test
    fun groupShowsFailedFileCountAndOutdatedHint() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            val fake = FakeController()
            fake.failedCount.value = 2
            fake.indexOutdated.value = true
            setUpGroup(fake, repo)
            rule.onNodeWithText(tr(R.string.d_dedup_failed_files, 2)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.dedup_index_outdated)).assertIsDisplayed()
        }
    }

    @Test
    fun hideToggleAndPerSectionOverridesWriteSharedSettings() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            val fake = FakeController()
            setUpGroup(fake, repo)

            rule.onNodeWithText(tr(R.string.dedup_hide)).performClick()
            await { repo.current.behavior.dedup.enabled }
            assertTrue(repo.current.behavior.dedup.enabled)

            rule.onNodeWithText(tr(R.string.scans_dedup_per_section)).performClick()
            rule.waitForIdle()
            rule.onNodeWithText(tr(R.string.dedup_scope_songs)).assertIsDisplayed()
            val showOff = rule.onAllNodesWithText(tr(R.string.dedup_off))
            assertTrue(showOff.fetchSemanticsNodes().isNotEmpty())
            showOff[0].performClick()
            await { "songs:false" in repo.current.behavior.dedup.overrides }
            assertTrue("songs:false" in repo.current.behavior.dedup.overrides)
        }
    }

    @Test
    fun missingControllerShowsHonestStateInsteadOfDeadControls() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            setUpGroup(null, repo)
            rule.onNodeWithText(tr(R.string.d_dedup_unavailable)).assertIsDisplayed()
            assertTrue(
                "no scan link without a controller",
                rule.onAllNodesWithText(tr(R.string.dedup_scan_now)).fetchSemanticsNodes().isEmpty(),
            )
            assertTrue(
                "no manager link without a controller",
                rule.onAllNodesWithText(tr(R.string.scans_dedup_see)).fetchSemanticsNodes().isEmpty(),
            )
            // The stored switches still exist and work.
            rule.onNodeWithText(tr(R.string.dedup_hide)).assertIsDisplayed()
        }
    }

    @Test
    fun seeDuplicateSongsOpensTheManagerWithEmptyState() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            val fake = FakeController()
            setUpGroup(fake, repo)
            rule.onNodeWithText(tr(R.string.scans_dedup_see)).performClick()
            rule.waitForIdle()
            rule.onNodeWithText(tr(R.string.no_song_is_here_twice)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.close)).performClick()
            rule.waitForIdle()
            assertTrue(rule.onAllNodesWithText(tr(R.string.no_song_is_here_twice)).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test
    fun managerSheetListsVersionsMetadataAndRunsActions() {
        Strings.withLanguage("en") {
            val fake = FakeController()
            fake.groups.value = listOf(Grouping.Group("a", setOf("a", "b")))
            fake.suggestions.value = listOf(Relation("a", "c", com.prism.music.data.dedup.RelationSource.AUTO, 15.0))
            fake.songsMap["a"] = song("a", "Alpha")
            fake.songsMap["b"] = song("b", "Beta")
            fake.songsMap["c"] = song("c", "Gamma")
            fake.infoMap["a"] = DedupFileInfo("local:a", "/a.flac", 10_000_000, 180_000, Quality.of("FLAC", 900, 96_000, 24), "FLAC")
            fake.infoMap["b"] = DedupFileInfo("local:b", "/b.mp3", 5_000_000, 180_000, Quality.of("MP3", 128, 44_100, 16), "MP3")
            var dismissed = false
            rule.setContent {
                PrismDesktopTheme {
                    CompositionLocalProvider(LocalDedup provides fake) {
                        DedupManagerDialog(fake, onDismiss = { dismissed = true })
                    }
                }
            }
            rule.waitForIdle()

            rule.onNodeWithText("Alpha").assertIsDisplayed()
            rule.onNodeWithText("Beta").assertIsDisplayed()
            rule.onNodeWithText("FLAC · 900 kbps · 96 kHz · 24-bit", substring = true).assertIsDisplayed()
            rule.onNodeWithText("4.8 MB", substring = true).assertIsDisplayed()

            // The lossless FLAC version is the representative; its pin button toggles the pin.
            rule.onNodeWithText(tr(R.string.dedup_pin)).performClick()
            rule.waitForIdle()
            assertEquals(listOf("a" to true), fake.pinned)

            // The MP3 alternative can be excluded from future scans.
            rule.onNodeWithText(tr(R.string.dedup_exclude)).performClick()
            rule.waitForIdle()
            assertEquals(listOf("local:b" to true), fake.excluded)

            // The borderline suggestion can be confirmed.
            rule.onNodeWithText(tr(R.string.dedup_confirm)).performClick()
            rule.waitForIdle()
            assertEquals(listOf("a" to "c"), fake.confirmed)

            rule.onNodeWithText(tr(R.string.close)).performClick()
            assertTrue(dismissed)
        }
    }

    @Test
    fun managerSheetShowsScanningState() {
        Strings.withLanguage("en") {
            val fake = FakeController()
            fake.running.value = true
            fake.progress.value = 3 to 7
            rule.setContent {
                PrismDesktopTheme { DedupManagerDialog(fake, onDismiss = {}) }
            }
            rule.waitForIdle()
            rule.onNodeWithText(tr(R.string.dedup_scan_progress, 3, 7)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.stop)).assertIsDisplayed()
            rule.onNodeWithText(tr(R.string.stop)).performClick()
            rule.waitForIdle()
            assertEquals(1, fake.stopped)
        }
    }
}
