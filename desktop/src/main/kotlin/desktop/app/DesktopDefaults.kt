package desktop.app

import androidx.datastore.preferences.core.stringPreferencesKey
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.NewInstall
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.prefs.VolumeControl
import com.prism.music.data.prefs.asItComes

/**
 * Where Prism for Windows comes differently from the phone (owner 2026-12-14, the recommendations taken as they were):
 * the Previous button shows on the player bar. On the phone a swipe on the mini player goes back, so it hides there; a
 * mouse has only the button. The volume slider always controls Prism's own volume (its gain, squared; Windows' volume
 * is never touched), so the desktop comes with volume_control = PRISM rather than the phone's PHONE default. Everything
 * else comes as on the phone (floating sidebar, controls fading over the lyrics, the Ambient frost, "Download liked
 * songs automatically" on).
 *
 * It is one of the new install's own defaults ([NewInstall.platformOn]), so the phone's code writes it with the rest: at
 * the first run, in the same change that tells Looks the first run's look, and back on at Reset look and "Reset this
 * page". volume_control is a string setting, not one of NewInstall's boolean keys, so [normalizeVolumeControl] writes
 * the desktop's choice when an old/restored settings file still has PHONE (Main's startup/restore hook) and when
 * Settings resets the Player page (SettingsFrame.resetKeys' special case; see the report).
 */
object DesktopDefaults {
    const val PREVIOUS = "mini_prev_button"
    const val VOLUME_CONTROL = "volume_control"

    /** The desktop's own volume choice: Prism's gain, the only one the player bar can control on a computer. */
    val desktopVolumeDefault: VolumeControl = VolumeControl.PRISM

    /** Before any settings store is made (desktop.data.DesktopSettings.open). */
    fun install() { NewInstall.platformOn = listOf(PREVIOUS) }

    /** How Prism comes on this computer: what Settings' changed dots compare with. */
    fun comes(s: AppSettings): AppSettings {
        val base = s.asItComes()
        return base.copy(
            volumeControl = desktopVolumeDefault,
            miniPrevButton = base.miniPrevButton || s.behavior.newInstallLook,
        )
    }

    /** [s] with the desktop's always-Prism volume control (pure policy, for callers holding AppSettings). */
    fun normalizeVolumeControl(s: AppSettings): AppSettings =
        if (s.volumeControl == desktopVolumeDefault) s else s.copy(volumeControl = desktopVolumeDefault)

    /**
     * Writes the desktop's volume_control (PRISM) into the store when a restored phone backup, first run or older
     * settings left the phone's PHONE there; true when it changed the stored value. Call after a restore/at startup
     * (Main's settings hook) so the stored key matches what the desktop player and Settings actually do.
     */
    suspend fun normalizeVolumeControl(settings: SettingsRepository): Boolean {
        val key = stringPreferencesKey(VOLUME_CONTROL)
        if (settings.prefsNow.value[key] == desktopVolumeDefault.name) return false
        settings.editNow { p -> p[key] = desktopVolumeDefault.name }
        return true
    }
}
