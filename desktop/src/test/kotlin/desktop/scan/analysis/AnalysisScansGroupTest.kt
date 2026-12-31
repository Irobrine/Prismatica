package desktop.scan.analysis

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.analysis.SongFeatures
import com.prism.music.data.db.SongAutoTagEntity
import com.prism.music.data.db.SongEntity
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import desktop.data.DesktopDatabase
import desktop.test.TestSettings
import desktop.ui.settings.PageContext
import desktop.ui.settings.SettingsActions
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The Scans page's sound analysis group: rows write settings, tagger downloads/rolls back, Analyse now walks, review sheet. */
class AnalysisScansGroupTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var database: DesktopDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var repo: SettingsRepository
    private lateinit var model: FakeTaggerModel
    private lateinit var store: AnalysisStore
    private lateinit var service: AnalysisScanService
    private lateinit var controller: AnalysisController
    private val features = SongFeatures(seconds = 180f, lufs = -18f, bpm = 90f, pulseClarity = 0.5f, onsetRate = 2f)

    @Before fun setUp() {
        database = DesktopDatabase.open(File(tmp.newFolder(), "prism.db"))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repo = TestSettings.fresh()
        model = FakeTaggerModel(false)
        store = AnalysisStore(
            database.db.analysis(), model, { repo.current.behavior.analysis }, scope,
            makeTagger = { null }, normalizeTarget = { -14f },
        )
        service = AnalysisScanService(
            scope, store,
            measure = { form, song, source, _, _ ->
                store.record(form, source, features, emptyList())
                if (source != null && source != form) store.record(song, null, features, emptyList())
            },
            formOf = { it }, width = { 1 },
            reviewCountFlow = database.db.analysis().reviewCount(),
        )
        controller = AnalysisController(
            store, service, model,
            AnalysisScopes(library = { listOf("u1", "u2") }),
            titleOf = { id -> "Title $id" },
        )
        runBlocking { store.load() }
    }

    @After fun tearDown() {
        scope.cancel()
        database.close()
    }

    private fun show(ctrl: AnalysisController? = controller) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s) {
                val content: @androidx.compose.runtime.Composable () -> Unit = {
                    AnalysisScansGroup(PageContext(s, repo, null, SettingsActions()))
                }
                if (ctrl != null) CompositionLocalProvider(LocalAnalysis provides ctrl) { content() } else content()
            }
        }
        rule.waitForIdle()
    }

    private fun await(timeoutMs: Long = 5_000, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            rule.waitForIdle()
        }
        assertTrue("timed out", done())
    }

    @Test fun rowsWriteSettingsAndTaggerDownloadsOrRollsBack() = Strings.withLanguage("en") {
        show()
        rule.onNodeWithText(tr(R.string.analysis_group)).assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.analysis_background)).assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.analysis_tagger)).assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.analysis_vocals_count)).assertIsDisplayed()
        // charging is honestly omitted on the desktop.
        assertTrue(rule.onAllNodesWithTextSafe(tr(R.string.analysis_charging)).isEmpty())

        rule.onNodeWithText(tr(R.string.analysis_background)).performClick()
        await { !repo.current.behavior.analysis.background }
        assertFalse(repo.current.behavior.analysis.background)

        rule.onNodeWithText(tr(R.string.analysis_vocals_count)).performClick()
        await { !repo.current.behavior.analysis.vocalsCount }
        assertFalse(repo.current.behavior.analysis.vocalsCount)

        rule.onNodeWithText(tr(R.string.analysis_tagger)).performClick()
        await { repo.current.behavior.analysis.tagger && model.ready }
        assertEquals(1, model.downloads)
        assertTrue(model.ready)

        rule.onNodeWithText(tr(R.string.analysis_tagger)).performClick()
        await { !repo.current.behavior.analysis.tagger && !model.ready }
        assertFalse(model.ready)
    }

    @Test fun taggerDownloadFailureRollsTheSwitchBack(): Unit = Strings.withLanguage("en") {
        model.downloadWorks = false
        show()
        rule.onNodeWithText(tr(R.string.analysis_tagger)).performClick()
        await { model.downloads == 1 && !repo.current.behavior.analysis.tagger }
        rule.onNodeWithText(tr(R.string.download_failed)).assertIsDisplayed()
    }

    @Test fun analyseNowWalksTheChosenSetAndShowsTheCount(): Unit = Strings.withLanguage("en") {
        show()
        rule.onNodeWithText(tr(R.string.analysis_now)).performClick()
        rule.onNodeWithText(tr(R.string.library)).assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.library)).performClick()
        await { service.status.value == AnalysisStatus.DONE && !service.running.value }
        assertTrue(store.has("u1") && store.has("u2"))
        assertEquals(2, store.count.value)
        await { rule.onAllNodesWithTextSafe(tr(R.string.analysis_count, 2)).isNotEmpty() }
        rule.onNodeWithText(tr(R.string.analysis_count, 2)).assertIsDisplayed()
    }

    @Test fun suggestedTagsCanBeReviewedAndAccepted(): Unit = Strings.withLanguage("en") {
        database.write { db ->
            db.songs().upsert(SongEntity(id = "u1", title = "Calm Song", artistName = "Artist", artistId = null, albumTitle = null, albumId = null, durationSec = 180, thumbnail = null))
            db.analysis().replaceMachineTags("u1", listOf(
                SongAutoTagEntity("u1", "mood:tender", "MOOD", 0.2f, "yamnet:1", 1, 1L),
            ))
        }
        show()
        await { service.reviewCount.value == 1 }
        await { rule.onAllNodesWithTextSafe("1").isNotEmpty() }
        rule.onNodeWithText(tr(R.string.analysis_review_tags)).performClick()
        await { rule.onAllNodesWithTextSafe("Calm Song", substring = true).isNotEmpty() }
        rule.onNodeWithText("Calm Song", substring = true).assertIsDisplayed()
        await { rule.onAllNodesWithContentDescriptionSafe(tr(R.string.analysis_accept)).isNotEmpty() }
        rule.onNodeWithContentDescription(tr(R.string.analysis_accept)).performClick()
        await { runCatching { database.read { db -> db.analysis().tags("u1").first().status } }.getOrNull() == TagStatus.ACCEPTED.ordinal }
        assertEquals(TagStatus.ACCEPTED.ordinal, runBlocking { database.read { db -> db.analysis().tags("u1").first().status } })
    }

    @Test fun withoutAControllerTheGroupSaysSoHonestly(): Unit = Strings.withLanguage("en") {
        show(null)
        rule.onNodeWithText(tr(R.string.d_analysis_unavailable)).assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.analysis_background)).assertIsDisplayed()
    }

    /** Node lookups that return nodes; avoid a failure when there are no matches. */
    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextSafe(text: String, substring: Boolean = false) =
        onAllNodesWithText(text, substring = substring).fetchSemanticsNodes()

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithContentDescriptionSafe(text: String) =
        onAllNodesWithContentDescription(text).fetchSemanticsNodes()
}
