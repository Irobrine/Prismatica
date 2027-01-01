package desktop.data.backup

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import desktop.data.DesktopSettings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Desktop-only settings across restores: preserved on a phone's backup, missing keys kept on a desktop's, exact undo. */
class PendingRestoreDesktopSettingsTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun reset() {
        PendingRestore.onStep = {}
        PendingRestore.cutOff = false
    }

    private fun settingsOf(dir: File): Map<String, String> =
        runBlocking { DesktopSettings.open(dir).forBackup(settings = true, accounts = false) }

    private fun setLocal(dir: File, vararg values: Pair<String, String>) {
        val s = DesktopSettings.open(dir)
        runBlocking {
            s.editNow { p ->
                for ((k, v) in values) {
                    when (v) {
                        "true", "false" -> p[booleanPreferencesKey(k)] = v.toBoolean()
                        else -> p[stringPreferencesKey(k)] = v
                    }
                }
            }
        }
    }

    private fun zip(dir: File, app: String, settingsJson: String): File = BackupKit.zip(
        File(tmp.root, "backup-${System.nanoTime()}.zip"),
        "prism-backup.json" to """{"format":2,"app":"$app","parts":["SETTINGS"]}""".toByteArray(),
        "settings.json" to settingsJson.toByteArray(),
    )

    @Test fun aPhoneRestoreKeepsThisComputersDesktopSettings() {
        val dir = tmp.newFolder("phone-restore")
        setLocal(
            dir,
            "made_up" to "local",
            "platform_only_setting" to "keep-me",
            "desktop_keep_playing_in_tray" to "true",
            "desktop_queue_panel_hidden" to "true",
        )
        val z = zip(dir, "com.prism.music", """{"made_up":"s:phone","dark_mode":"b:true","desktop_queue_panel_hidden":"b:false"}""")
        assertTrue(BackupKit.restore(z, dir) is PendingRestore.Result.Done)
        val s = settingsOf(dir)
        assertEquals("s:phone", s["made_up"])
        assertEquals("b:true", s["dark_mode"])
        assertEquals("a setting the phone backup lacks stays", "s:keep-me", s["platform_only_setting"])
        assertEquals("phone restore keeps desktop_* as they were", "b:true", s["desktop_keep_playing_in_tray"])
        assertEquals("a phone backup never overwrites desktop_*", "b:true", s["desktop_queue_panel_hidden"])
    }

    @Test fun aDesktopMadeRestoreKeepsKeysTheBackupDoesNotHold() {
        val dir = tmp.newFolder("desktop-restore")
        setLocal(dir, "made_up" to "local", "desktop_new_setting" to "true")
        val z = zip(dir, DesktopBackup.APP, """{"made_up":"s:backup","desktop_old":"b:false"}""")
        assertTrue(BackupKit.restore(z, dir) is PendingRestore.Result.Done)
        val s = settingsOf(dir)
        assertEquals("s:backup", s["made_up"])
        assertEquals("b:false", s["desktop_old"])
        assertEquals("a key the older desktop backup lacks stays", "b:true", s["desktop_new_setting"])
    }

    @Test fun undoAfterAStoppedPhoneRestorePutsDesktopSettingsBackExactly() {
        val dir = tmp.newFolder("undo")
        setLocal(dir, "made_up" to "local", "desktop_keep_playing_in_tray" to "true")
        val before = settingsOf(dir)
        val z = zip(dir, "com.prism.music", """{"made_up":"s:phone","dark_mode":"b:true"}""")
        BackupRestore.stage(z, dir)
        PendingRestore.cutOff = true
        PendingRestore.onStep = { if (it == "done") throw IllegalStateException("power cut") }
        try {
            PendingRestore.apply(dir)
            throw AssertionError("should have stopped")
        } catch (_: IllegalStateException) {
        }
        PendingRestore.cutOff = false
        PendingRestore.onStep = {}
        assertTrue(PendingRestore.apply(dir) is PendingRestore.Result.Failed)
        assertEquals(before, settingsOf(dir))
        assertFalse(File(dir, PendingRestore.PREVIOUS).exists())
    }
}
