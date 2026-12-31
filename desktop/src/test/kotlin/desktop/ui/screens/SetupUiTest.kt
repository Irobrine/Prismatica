package desktop.ui.screens

import android.content.FilePrefsContext
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.looks.LookStore
import com.prism.music.data.prefs.SettingsRepository
import desktop.data.DesktopLanguage
import desktop.test.TestSettings
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Welcome and set-up on the desktop: the three steps, their callbacks, language pick and look cards. */
class SetupUiTest {
    @get:Rule val rule = createComposeRule()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun close() = scope.cancel()

    private fun lookStore(repo: SettingsRepository): LookStore =
        LookStore(FilePrefsContext.shared(File(Files.createTempDirectory("setup-looks-").toFile(), "looks")), repo, scope)

    private fun show(
        repo: SettingsRepository,
        looks: LookStore? = null,
        onAccount: () -> Unit = {},
        onSignIn: () -> Unit = {},
        onImport: () -> Unit = {},
        onRestore: () -> Unit = {},
        onDone: () -> Unit = {},
        onPickLanguage: (String) -> Unit = {},
        onPickLook: ((com.prism.music.data.looks.Look) -> Unit)? = null,
        initialLanguage: String = "",
    ) {
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = true) {
                SetupScreen(
                    prefs = repo, looks = looks,
                    onAccount = onAccount, onSignIn = onSignIn, onImport = onImport, onRestore = onRestore, onDone = onDone,
                    onPickLanguage = onPickLanguage, onPickLook = onPickLook, initialLanguage = initialLanguage,
                )
            }
        }
        rule.waitForIdle()
    }

    @Test fun walksLanguageLookAndMusicWithBackSkipAndNext() {
        val repo = TestSettings.fresh()
        var account = 0
        var signIn = 0
        var import = 0
        var restore = 0
        var done = 0
        show(
            repo, lookStore(repo),
            onAccount = { account++ }, onSignIn = { signIn++ }, onImport = { import++ }, onRestore = { restore++ },
            onDone = { done++ },
        )
        // Step 1: language.
        rule.onNodeWithTag(SETUP_LANGUAGES_TAG).assertIsDisplayed()
        // Next moves to the Look step.
        rule.onNodeWithTag(SETUP_NEXT_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(setupLookTag("prism")).assertIsDisplayed()
        rule.onNodeWithTag(setupLookTag("paper")).assertIsDisplayed()
        // Back returns to the language step; Skip moves past it.
        rule.onNodeWithTag(SETUP_BACK_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(SETUP_LANGUAGES_TAG).assertIsDisplayed()
        rule.onNodeWithTag(SETUP_SKIP_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(setupLookTag("soft")).assertIsDisplayed()
        // Step 3: the music choices call their callbacks.
        rule.onNodeWithTag(SETUP_NEXT_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(SETUP_MUSIC_ACCOUNT_TAG).performScrollTo().performClick()
        rule.onNodeWithTag(SETUP_MUSIC_SIGNIN_TAG).performScrollTo().performClick()
        rule.onNodeWithTag(SETUP_MUSIC_IMPORT_TAG).performScrollTo().performClick()
        rule.onNodeWithTag(SETUP_MUSIC_RESTORE_TAG).performScrollTo().performClick()
        assertEquals(1, account)
        assertEquals(1, signIn)
        assertEquals(1, import)
        assertEquals(1, restore)
        // The last step's button is Skip for now -> onDone.
        rule.onNodeWithTag(SETUP_SKIP_TAG).performClick()
        rule.waitUntil(5_000) { done == 1 }
    }

    @Test fun pickingALanguageCallsBackAndKeepsTheLanguageStep() = kotlinx.coroutines.runBlocking {
        val repo = TestSettings.fresh()
        var picked: String? = null
        show(repo, initialLanguage = "en", onPickLanguage = { picked = it })
        rule.onNodeWithTag(SETUP_LANGUAGES_TAG).assertIsDisplayed()
        // First option is "Your computer's language" (the tag ""), different from "en".
        rule.onAllNodesWithTag(SETUP_LANGUAGE_TAG)[0].performClick()
        rule.waitUntil(5_000) { picked != null }
        assertEquals(DesktopLanguage.PHONE, picked)
        // keepSetupStep(LANGUAGE) ran before the callback, so a restart comes back to the language step.
        repo.editNow { }
        assertEquals(1, repo.stored.value.behavior.setupStep)
    }

    @Test fun pickingALookCallsTheInjectedApply() {
        val repo = TestSettings.fresh()
        var picked: String? = null
        show(repo, lookStore(repo), onPickLook = { picked = it.id })
        rule.onNodeWithTag(SETUP_NEXT_TAG).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(setupLookTag("paper")).performClick()
        rule.waitUntil(5_000) { picked != null }
        assertEquals("paper", picked)
        assertNotNull(BuiltInLooks.of("paper"))
    }

    @Test fun welcomeButtonsCallTheirCallbacks() {
        var signIn = 0
        var account = 0
        var skip = 0
        var restore = 0
        rule.setContent {
            PrismDesktopTheme {
                WelcomeScreen(
                    onSignIn = { signIn++ }, onAccount = { account++ }, onSkip = { skip++ }, onRestore = { restore++ },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(WelcomeTags.SCREEN).assertIsDisplayed()
        rule.onNodeWithTag(WelcomeTags.ACCOUNT).performClick()
        rule.onNodeWithTag(WelcomeTags.SIGN_IN).performClick()
        rule.onNodeWithTag(WelcomeTags.SKIP).performClick()
        rule.onNodeWithTag(WelcomeTags.RESTORE).performClick()
        assertEquals(1, account)
        assertEquals(1, signIn)
        assertEquals(1, skip)
        assertEquals(1, restore)
    }

    @Test fun welcomeHidesRestoreWhenNoCallback() {
        rule.setContent { PrismDesktopTheme { WelcomeScreen(onSignIn = {}, onAccount = {}, onSkip = {}) } }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(WelcomeTags.RESTORE).fetchSemanticsNodes().isEmpty())
    }
}
