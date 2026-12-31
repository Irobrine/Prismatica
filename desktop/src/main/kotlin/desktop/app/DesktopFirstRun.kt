package desktop.app

import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SettingsRepository

/**
 * A new computer's set-up (the phone's FirstRunSetup, 1.9.1): language, look, music, then the artist picker and the
 * account. Installs that were there before never see it: not after an update, not after a restore, and not when the old
 * welcome screen was left half way. Those not set up yet get the welcome screen they had.
 *
 * Pure policy (no Android or file access), so it is tested directly; Main supplies the few facts it needs (whether this
 * install was opened before, whether it was updated over an older one).
 */
object DesktopFirstRun {
    const val LANGUAGE = 1
    const val LOOK = 2
    const val MUSIC = 3
    const val STEPS = 3

    /** Route names the shell can map to its own Route types. */
    const val SETUP_ROUTE = "setup"
    const val WELCOME_ROUTE = "welcome"
    const val ACCOUNT_ROUTE = "prism_account"
    const val PICK_ARTISTS_ROUTE = "pick_artists"

    /**
     * Whether this run starts on the set-up. [returning]: Prism was set up (or signed in) before. A set-up under way has
     * its step stored and goes on; otherwise only a first opening of a first install starts one. Ask before noting that
     * Prism was opened, as on the phone.
     */
    fun due(returning: Boolean, setupStep: Int, neverOpened: Boolean, updated: Boolean = false): Boolean {
        if (returning) return false
        if (setupStep > 0) return true
        return neverOpened && !updated
    }

    fun due(settings: AppSettings, returning: Boolean, neverOpened: Boolean, updated: Boolean = false): Boolean =
        due(returning, settings.behavior.setupStep, neverOpened, updated)

    /** The page Prism opens on: the set-up, the welcome screen (not set up, but not new either), or [root]. */
    fun start(onboarded: Boolean, loggedIn: Boolean, setUp: Boolean, root: String): String = when {
        onboarded || loggedIn -> root
        setUp -> SETUP_ROUTE
        else -> WELCOME_ROUTE
    }

    fun start(settings: AppSettings, setUp: Boolean, root: String): String =
        start(settings.onboarded, settings.isLoggedIn, setUp, root)

    /** The set-up's step, kept within 1..3. */
    fun stepOf(step: Int): Int = step.coerceIn(LANGUAGE, STEPS)

    fun canGoBack(step: Int): Boolean = stepOf(step) > LANGUAGE

    fun nextStep(step: Int): Int? = stepOf(step).let { if (it < STEPS) it + 1 else null }

    fun previousStep(step: Int): Int? = stepOf(step).let { if (it > LANGUAGE) it - 1 else null }

    fun isLast(step: Int): Boolean = stepOf(step) == STEPS

    /**
     * The step a due set-up starts or resumes on: 1 the first time (a stored step is kept), as MainActivity stores
     * LANGUAGE before the first frame on the phone.
     */
    fun initialSetupStep(setUpDue: Boolean, onboarded: Boolean, storedStep: Int): Int =
        if (setUpDue && storedStep <= 0 && !onboarded) LANGUAGE else stepOf(storedStep)

    /** Onboarding is over: record it, then go to the app's root. */
    fun finishOnboarding(markOnboarded: () -> Unit, goRoot: () -> Unit) {
        markOnboarded()
        goRoot()
    }

    fun finishOnboarding(settings: SettingsRepository, goRoot: () -> Unit) =
        finishOnboarding({ settings.setOnboarded(true) }, goRoot)
}
