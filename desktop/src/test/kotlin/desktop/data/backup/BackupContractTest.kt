package desktop.data.backup

import android.content.FilePrefsContext
import desktop.scan.KeptScans
import desktop.scan.MeasureScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Backup preference contracts shared with the phone: download_lyrics longs, kept_scans typed XML, sleep_timer prefs. */
class BackupContractTest {
    /** A desktop-made backup with its desktop-only copies removed, so a restore reads the phone-side XML. */
    private fun withoutDesktop(zip: File, out: File): File {
        val entries = BackupKit.entries(zip).filterKeys { !it.startsWith("${DesktopBackup.DESKTOP}/") }
            .map { (name, bytes) -> name to bytes.toByteArray() }
        return BackupKit.zip(out, *entries.toTypedArray())
    }

    private fun restoredFromPhoneSide(zip: File): File {
        val dir = BackupKit.newDataDir("contract-restored")
        val phoneSide = withoutDesktop(zip, File(dir.parentFile, "phone-side-${dir.name}.zip"))
        val r = BackupKit.restore(phoneSide, dir)
        assertTrue("restored: $r", r is PendingRestore.Result.Done)
        return dir
    }

    @Test
    fun downloadLyricsGoOutAsLongsAndComeBackAsDesktopJson() {
        val dir = BackupKit.newDataDir("download-lyrics")
        File(dir, "prefs").mkdirs()
        val original = linkedMapOf("aaaaaaaaaaa" to "1700000000000", "roman:bbbbbbbbbbb" to "1700000000123")
        File(dir, "prefs/download_lyrics.json").writeText(
            """{"aaaaaaaaaaa":"1700000000000","roman:bbbbbbbbbbb":"1700000000123"}""",
        )
        val zip = File(dir.parentFile, "download-lyrics-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, setOf(BackupPart.SCANS))

        val xmlBytes = BackupKit.entries(zip).getValue("shared_prefs/download_lyrics.xml").toByteArray()
        val xml = AndroidPrefs.read(xmlBytes.inputStream())
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000000"), xml["aaaaaaaaaaa"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000123"), xml["roman:bbbbbbbbbbb"])
        // The phone reads every value with getLong; the desktop reads the same XML back as its JSON text.
        assertEquals(original, AndroidPrefs.toDesktop(xml))

        val restored = restoredFromPhoneSide(zip)
        assertEquals(original, DesktopBackup.readPrefs(File(restored, "prefs/download_lyrics.json")))
    }

    @Test
    fun keptScansGoOutWithBooleanMarksAndStringSetsAndRestore() {
        val dir = BackupKit.newDataDir("kept-scans")
        val prefs = FilePrefsContext.shared(File(dir, "prefs")).getSharedPreferences(KeptScans.PREFS, 0)
        val kept = KeptScans(prefs)
        val liked = listOf("aaaaaaaaaaa", "bbbbbbbbbbb")
        kept.mark(MeasureScope.LIKED, liked)
        kept.mark(MeasureScope.DOWNLOADED, emptyList())

        val zip = File(dir.parentFile, "kept-scans-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, setOf(BackupPart.SCANS))

        val xml = AndroidPrefs.read(BackupKit.entries(zip).getValue("shared_prefs/kept_scans.xml").toByteArray().inputStream())
        assertEquals(AndroidPrefs.Kind.BOOLEAN, xml["marked_LIKED"]?.kind)
        assertEquals("true", xml["marked_LIKED"]?.text)
        assertEquals(AndroidPrefs.Kind.SET, xml["ids_LIKED"]?.kind)
        assertEquals(liked.toSet(), xml["ids_LIKED"]?.set?.toSet())
        assertEquals(AndroidPrefs.Kind.BOOLEAN, xml["marked_DOWNLOADED"]?.kind)
        assertEquals(AndroidPrefs.Kind.SET, xml["ids_DOWNLOADED"]?.kind)
        assertEquals(emptySet<String>(), xml["ids_DOWNLOADED"]?.set?.toSet())
        assertFalse("marked_LIKED is a boolean, not text", xml["marked_LIKED"]?.kind == AndroidPrefs.Kind.STRING)

        val restored = restoredFromPhoneSide(zip)
        val restoredPrefs = FilePrefsContext.shared(File(restored, "prefs"))
            .getSharedPreferences(KeptScans.PREFS, 0)
        val keptBack = KeptScans(restoredPrefs)
        assertEquals(setOf(MeasureScope.LIKED, MeasureScope.DOWNLOADED), keptBack.marked.value)
        assertFalse(keptBack.isMarked(MeasureScope.LIBRARY))
        assertEquals(liked.toSet(), keptBack.snapshot(MeasureScope.LIKED))
        assertEquals(emptySet<String>(), keptBack.snapshot(MeasureScope.DOWNLOADED))
    }

    @Test
    fun sleepTimerChoicesKeepTheirPhoneKindsAndRestore() {
        val dir = BackupKit.newDataDir("sleep-timer")
        File(dir, "prefs").mkdirs()
        val original = linkedMapOf(
            "minutes" to "45",
            "max_bpm" to "120",
            "finish_song" to "true",
            "volume" to "0.4",
            "after_song" to """{"id":"song-x"}""",
            "fade_in" to "10",
            "loop_after" to "false",
            "min_sleep_score" to "35",
        )
        File(dir, "prefs/sleep_timer.json").writeText(
            """{"minutes":"45","max_bpm":"120","finish_song":"true","volume":"0.4",""" +
                """"after_song":"{\"id\":\"song-x\"}","fade_in":"10","loop_after":"false","min_sleep_score":"35"}""",
        )
        val zip = File(dir.parentFile, "sleep-timer-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, setOf(BackupPart.SETTINGS))

        val xml = AndroidPrefs.read(BackupKit.entries(zip).getValue("shared_prefs/sleep_timer.xml").toByteArray().inputStream())
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.INT, "45"), xml["minutes"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.INT, "120"), xml["max_bpm"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.BOOLEAN, "true"), xml["finish_song"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.FLOAT, "0.4"), xml["volume"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.STRING, """{"id":"song-x"}"""), xml["after_song"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.INT, "10"), xml["fade_in"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.BOOLEAN, "false"), xml["loop_after"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.INT, "35"), xml["min_sleep_score"])

        val restored = restoredFromPhoneSide(zip)
        assertEquals(original, DesktopBackup.readPrefs(File(restored, "prefs/sleep_timer.json")))
    }
}
