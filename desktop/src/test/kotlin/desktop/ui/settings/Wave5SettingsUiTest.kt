package desktop.ui.settings

import android.content.FilePrefs
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.imports.ImportSource
import com.prism.music.data.prefs.PipMode
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer
import desktop.data.DesktopDatabase
import desktop.data.PrismAccount
import desktop.data.imports.DesktopImports
import desktop.soundproof.SoundProofRepository
import desktop.test.TestSettings
import desktop.ui.settings.pages.BringHistoryTags
import desktop.ui.settings.pages.DesktopShellSettings
import desktop.ui.settings.pages.ImportActions
import desktop.ui.settings.pages.RecommendationsHistoryPage
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Wave 5 Settings integration: the new links, switches and desktop-only shell rows, their stored keys and reset, and
 * the Prism Account / Bring history reminder rows.
 */
class Wave5SettingsUiTest {
    @get:Rule val rule = createComposeRule()

    private fun show(
        repo: com.prism.music.data.prefs.SettingsRepository,
        page: SettingsPage,
        actions: SettingsActions = SettingsActions(),
        container: Boolean = false,
    ) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = false) {
                if (container) CompositionLocalProvider(LocalContainer provides remember { AppContainer() }) {
                    SettingsScreen(repo, page, {}, actions = actions)
                } else SettingsScreen(repo, page, {}, actions = actions)
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun recommendationsLinksAndWave5SwitchesWriteAndReset() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            var artists = 0
            var exclusions = 0
            var genre = 0
            var soundProof = 0
            show(
                repo, SettingsPage.RECOMMENDATIONS_HISTORY,
                SettingsActions(
                    openPickArtists = { artists++ },
                    openExclusions = { exclusions++ },
                    openGenrePlaylists = { genre++ },
                    genrePlaylistCount = 2,
                    openSoundProof = { soundProof++ },
                ),
            )
            rule.onNodeWithText(tr(R.string.your_artists)).performScrollTo().performClick()
            rule.onNodeWithText(tr(R.string.genre_playlists_title)).performScrollTo().performClick()
            rule.onNodeWithText(tr(R.string.exclusions)).performScrollTo().performClick()
            rule.onNodeWithText(tr(R.string.soundproof_title)).performScrollTo().performClick()
            assertEquals(1, artists)
            assertEquals(1, exclusions)
            assertEquals(1, genre)
            assertEquals(1, soundProof)

            rule.onNode(isToggleable() and hasText(tr(R.string.feed_setting_title))).performScrollTo().performClick()
            rule.waitUntil(5_000) { repo.current.behavior.swipeFeed }
            rule.onNode(isToggleable() and hasText(tr(R.string.replay_show_title))).performScrollTo().performClick()
            rule.waitUntil(5_000) { repo.current.behavior.replayHidesMilestones }

            // Reset this page's keys include the new switches and the SoundProof sub-page keys.
            val keys = RecommendationsHistoryPage.keys
            assertTrue("swipe_feed in keys", "swipe_feed" in keys)
            assertTrue("replay_hide_milestones in keys", "replay_hide_milestones" in keys)
            assertTrue("soundproof_enabled in keys", "soundproof_enabled" in keys)
            runBlocking { resetKeys(repo, keys) }
            rule.waitUntil(5_000) { !repo.current.behavior.swipeFeed && !repo.current.behavior.replayHidesMilestones }
        }
    }

    @Test
    fun soundProofOpensInlineFromRecommendationsAndWritesKeys() {
        Strings.withLanguage("en") {
            val dir = Files.createTempDirectory("wave5-soundproof-").toFile()
            try {
                val repo = TestSettings.fresh()
                val sp = SoundProofRepository(OkHttpClient(), dir, settings = { repo.current.soundProof }, online = { false })
                var scheduled: Boolean? = null
                show(
                    repo, SettingsPage.RECOMMENDATIONS_HISTORY,
                    SettingsActions(soundProof = sp, onSoundProofEnabled = { scheduled = it }),
                )
                rule.onNodeWithText(tr(R.string.soundproof_title)).performScrollTo().performClick()
                rule.onNodeWithTag("soundproof_page").assertIsDisplayed()
                rule.onNode(isToggleable() and hasText(tr(R.string.soundproof_enable))).performScrollTo().performClick()
                rule.waitUntil(5_000) { repo.current.soundProof.enabled }
                assertTrue(scheduled == true)
                rule.onNodeWithTag("soundproof_back").performClick()
                rule.onNodeWithTag(SettingsScreenTags.PAGE_TITLE).assertIsDisplayed()
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun keysMouseAddsPipModeAndDesktopShellPrefs() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            show(repo, SettingsPage.KEYS_MOUSE)
            // Auto-PiP shares the phone's pip_mode setting. The group heading has the same name as the row; assert the first.
            rule.onAllNodesWithText(tr(R.string.picture_in_picture)).onFirst().performScrollTo().assertIsDisplayed()
            rule.onNodeWithText(PipMode.MENU.label).performScrollTo().performClick()
            rule.waitUntil(5_000) { repo.current.behavior.pip == PipMode.MENU }

            rule.onNode(isToggleable() and hasText("Global hotkeys")).performScrollTo().performClick()
            rule.waitUntil(5_000) { repo.prefsNow.value[DesktopShellSettings.hotkeys] == true }

            rule.onNodeWithText(tr(R.string.tv_ambient_screen)).performScrollTo()
            rule.onNodeWithText("5 min").performScrollTo().performClick()
            rule.waitUntil(5_000) { repo.prefsNow.value[DesktopShellSettings.ambientIdleMinutes] == 5 }

            val screensaverRow = rule.onNode(isToggleable() and hasText("Use Prism as the Windows screensaver"))
            screensaverRow.performScrollTo()
            rule.waitForIdle()
            screensaverRow.performSemanticsAction(SemanticsActions.OnClick)
            rule.waitUntil(5_000) { repo.prefsNow.value[DesktopShellSettings.screensaver] == true }

            val jumpListRow = rule.onNode(isToggleable() and hasText("Tasks in the Windows Jump List"))
            jumpListRow.performScrollTo()
            rule.waitForIdle()
            jumpListRow.performSemanticsAction(SemanticsActions.OnClick)
            rule.waitUntil(5_000) { repo.prefsNow.value[DesktopShellSettings.jumplist] == false }

            val taskbarRow = rule.onNode(isToggleable() and hasText("Progress on the taskbar button"))
            taskbarRow.performScrollTo()
            rule.waitForIdle()
            taskbarRow.performSemanticsAction(SemanticsActions.OnClick)
            rule.waitUntil(5_000) { repo.prefsNow.value[DesktopShellSettings.taskbarProgress] == false }

            // The desktop-only keys are not part of PageSpec.keys (they aren't phone settings).
            assertTrue(DesktopShellSettings.HOTKEYS !in SettingsReachTestAccess.keysOf(SettingsPage.KEYS_MOUSE))
        }
    }

    @Test
    fun lyricsSingHasVocabMiningSwitchAndKeepsInstalledFonts() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            show(repo, SettingsPage.LYRICS_SING)
            rule.onNode(isToggleable() and hasText(tr(R.string.vocab_mining))).performScrollTo().performClick()
            rule.waitUntil(5_000) { repo.current.behavior.lyricsVocabMining }
            rule.onNodeWithText(tr(R.string.installed_fonts_for_lyrics)).performScrollTo().assertIsDisplayed()
            val keys = SettingsReachTestAccess.keysOf(SettingsPage.LYRICS_SING)
            assertTrue("lyrics_vocab_mining in keys", "lyrics_vocab_mining" in keys)
        }
    }

    @Test
    fun accountsShowsPrismAccountAndBringHistoryReminders() {
        Strings.withLanguage("en") {
            val dir = Files.createTempDirectory("wave5-settings-").toFile()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val db = DesktopDatabase.open(File(dir, "prism.db"))
            try {
                val account = PrismAccount(dir).also { it.create("Mira") }
                val prefs = FilePrefs(File(dir, "prefs/imports.json"))
                prefs.edit().putString(
                    DesktopImports.lastKey(ImportSource.SPOTIFY),
                    (System.currentTimeMillis() - 120L * 86_400_000L).toString(),
                ).apply()
                val imports = DesktopImports(db, prefs, { emptyList() }, scope, pause = {}, autoMatch = false)
                val repo = TestSettings.fresh()
                var openedAccount = 0
                val openedLinks = ArrayList<String>()
                rule.setContent {
                    val s by repo.flow.collectAsState()
                    PrismDesktopTheme(settings = s, systemDark = false) {
                        CompositionLocalProvider(LocalContainer provides remember { AppContainer() }) {
                            SettingsScreen(
                                repo, SettingsPage.ACCOUNTS_SHARING, {},
                                actions = SettingsActions(
                                    prismAccount = account,
                                    openAccount = { openedAccount++ },
                                    imports = ImportActions(imports) { emptyList() },
                                    openLink = { openedLinks += it },
                                ),
                            )
                        }
                    }
                }
                rule.waitForIdle()
                rule.onNodeWithText(tr(R.string.prism_account)).performScrollTo().assertIsDisplayed()
                rule.onNodeWithText("Mira").assertIsDisplayed()
                rule.onNodeWithText(tr(R.string.prism_account)).performClick()
                assertEquals(1, openedAccount)

                rule.onNodeWithTag(BringHistoryTags.OPEN).performScrollTo().performClick()
                rule.waitForIdle()
                rule.onNodeWithText(tr(R.string.imp_keep_current)).performScrollTo().assertIsDisplayed()
                rule.onNodeWithTag(BringHistoryTags.requestFresh(ImportSource.SPOTIFY)).performScrollTo().performClick()
                assertEquals("https://www.spotify.com/account/privacy/", openedLinks.last())
                rule.onNodeWithText(tr(R.string.imp_remind)).performScrollTo().assertIsDisplayed()
                rule.onNodeWithText("6 months").performScrollTo().performClick()
                rule.waitUntil(5_000) { imports.remindMonths.value == 6 }
            } finally {
                scope.cancel()
                db.close()
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun homeLibraryOffersLastUsedForLibraryStart() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            show(repo, SettingsPage.HOME_LIBRARY)
            rule.onNodeWithText(tr(R.string.open_library_on)).performScrollTo().performClick()
            // The pick list is a lazy sheet; the last row ("Last used") is below the fold until scrolled to.
            rule.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(tr(R.string.last_used)))
            rule.onNodeWithText(tr(R.string.last_used)).performClick()
            rule.waitUntil(5_000) { repo.current.library.startTab == "LAST" }
        }
    }
}

/** Reading a page's declared keys without exposing page internals. */
private object SettingsReachTestAccess {
    fun keysOf(page: SettingsPage): List<String> = desktop.ui.settings.pages.pageSpec(page).keys
}
