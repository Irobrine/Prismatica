package desktop.app

import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SettingsRepository
import desktop.test.TestSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** First-run route policy and step helpers (the phone's FirstRunSetup, pure). */
class DesktopFirstRunTest {
    @Test fun dueOnlyForAFreshFirstInstallOrAnUnfinishedSetup() {
        // Never opened, not updated, not returning: due.
        assertTrue(DesktopFirstRun.due(returning = false, setupStep = 0, neverOpened = true, updated = false))
        // Updated over an older install: not due.
        assertFalse(DesktopFirstRun.due(returning = false, setupStep = 0, neverOpened = true, updated = true))
        // Opened before, never set up: the old welcome screen, not the set-up.
        assertFalse(DesktopFirstRun.due(returning = false, setupStep = 0, neverOpened = false, updated = false))
        // A set-up under way continues, whatever the other flags say.
        assertTrue(DesktopFirstRun.due(returning = false, setupStep = 2, neverOpened = false, updated = true))
        // Returning (already onboarded or signed in) never starts it.
        assertFalse(DesktopFirstRun.due(returning = true, setupStep = 2, neverOpened = true, updated = false))
        assertEquals(false, DesktopFirstRun.due(returning = true, setupStep = 0, neverOpened = true))
    }

    @Test fun dueReadsTheSettingsModel() {
        val fresh = AppSettings()
        assertFalse(fresh.onboarded)
        assertTrue(DesktopFirstRun.due(fresh, returning = false, neverOpened = true))
        val mid = fresh.copy(behavior = fresh.behavior.copy(setupStep = 3))
        assertTrue(DesktopFirstRun.due(mid, returning = false, neverOpened = false, updated = true))
        assertFalse(DesktopFirstRun.due(fresh, returning = true, neverOpened = true))
    }

    @Test fun startRouteChoosesSetupWelcomeOrRoot() {
        val root = "home"
        assertEquals(root, DesktopFirstRun.start(onboarded = true, loggedIn = false, setUp = true, root = root))
        assertEquals(root, DesktopFirstRun.start(onboarded = false, loggedIn = true, setUp = true, root = root))
        assertEquals(DesktopFirstRun.SETUP_ROUTE, DesktopFirstRun.start(onboarded = false, loggedIn = false, setUp = true, root = root))
        assertEquals(DesktopFirstRun.WELCOME_ROUTE, DesktopFirstRun.start(onboarded = false, loggedIn = false, setUp = false, root = root))
        // Settings overload: a fresh install isn't onboarded or signed in.
        assertEquals(DesktopFirstRun.SETUP_ROUTE, DesktopFirstRun.start(AppSettings(), setUp = true, root = root))
        assertEquals(DesktopFirstRun.WELCOME_ROUTE, DesktopFirstRun.start(AppSettings(), setUp = false, root = root))
        val onboarded = AppSettings().copy(onboarded = true)
        assertEquals(root, DesktopFirstRun.start(onboarded, setUp = true, root = root))
    }

    @Test fun stepHelpersClampAndMoveWithinTheThreeSteps() {
        assertEquals(1, DesktopFirstRun.LANGUAGE)
        assertEquals(3, DesktopFirstRun.STEPS)
        assertEquals(1, DesktopFirstRun.stepOf(0))
        assertEquals(1, DesktopFirstRun.stepOf(-5))
        assertEquals(3, DesktopFirstRun.stepOf(99))
        assertEquals(2, DesktopFirstRun.stepOf(2))

        assertFalse(DesktopFirstRun.canGoBack(1))
        assertTrue(DesktopFirstRun.canGoBack(2))
        assertTrue(DesktopFirstRun.canGoBack(3))

        assertEquals(2, DesktopFirstRun.nextStep(1))
        assertEquals(3, DesktopFirstRun.nextStep(2))
        assertNull(DesktopFirstRun.nextStep(3))

        assertNull(DesktopFirstRun.previousStep(1))
        assertEquals(1, DesktopFirstRun.previousStep(2))
        assertEquals(2, DesktopFirstRun.previousStep(3))

        assertFalse(DesktopFirstRun.isLast(1))
        assertTrue(DesktopFirstRun.isLast(3))
    }

    @Test fun initialSetupStepStoresOneOnlyWhenDueAndNotOnboarded() {
        assertEquals(1, DesktopFirstRun.initialSetupStep(setUpDue = true, onboarded = false, storedStep = 0))
        assertEquals(2, DesktopFirstRun.initialSetupStep(setUpDue = true, onboarded = false, storedStep = 2))
        assertEquals(1, DesktopFirstRun.initialSetupStep(setUpDue = false, onboarded = true, storedStep = 0))
        assertEquals(1, DesktopFirstRun.initialSetupStep(setUpDue = true, onboarded = true, storedStep = 0))
    }

    @Test fun finishOnboardingMarksThenGoesRoot() {
        val order = ArrayList<String>()
        DesktopFirstRun.finishOnboarding({ order += "marked" }, { order += "root" })
        assertEquals(listOf("marked", "root"), order)

        val repo: SettingsRepository = TestSettings.fresh()
        var root = 0
        runBlocking { repo.keepSetupStep(2) }
        DesktopFirstRun.finishOnboarding(repo) { root++ }
        assertEquals(1, root)
        runBlocking { repo.editNow { } } // let the write land
        val stored = repo.stored.value
        assertTrue(stored.onboarded)
        assertEquals(0, stored.behavior.setupStep)
    }
}
