package desktop.data.imports

import android.content.FilePrefs
import com.prism.music.Strings
import com.prism.music.data.imports.ImportSource
import desktop.data.DesktopDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.ZoneOffset

/** Fresh-download reminders: the phone's calendar rules over the desktop `imports` preferences. */
class DesktopImportRemindersTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var db: DesktopDatabase
    private lateinit var prefsFile: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Before fun open() {
        db = DesktopDatabase.open(File(tmp.root, "prism.db"))
        prefsFile = File(tmp.root, "prefs/imports.json")
    }

    @After fun close() {
        scope.cancel()
        db.close()
    }

    private fun at(iso: String): Long = Instant.parse(iso).toEpochMilli()

    @Test fun theCalendarRuleIsThePhones() {
        val last = at("2025-01-15T12:00:00Z")
        val dueAt = at("2025-04-15T12:00:00Z")
        val months = 3
        assertTrue(DesktopImportReminders.due(dueAt, months, mapOf(ImportSource.SPOTIFY to last), emptyMap(), ZoneOffset.UTC).isEmpty() == false)
        assertTrue(DesktopImportReminders.due(dueAt - 1, months, mapOf(ImportSource.SPOTIFY to last), emptyMap(), ZoneOffset.UTC).isEmpty())
        // A reminder resets the wait from when it was shown.
        val reminded = at("2025-03-01T00:00:00Z")
        assertTrue(DesktopImportReminders.due(dueAt, months, mapOf(ImportSource.SPOTIFY to last), mapOf(ImportSource.SPOTIFY to reminded), ZoneOffset.UTC).isEmpty())
        assertFalse(DesktopImportReminders.due(at("2025-06-01T00:00:00Z"), months, mapOf(ImportSource.SPOTIFY to last), mapOf(ImportSource.SPOTIFY to reminded), ZoneOffset.UTC).isEmpty())
        // Never (0), never imported, or Last.fm (not a download) never remind.
        assertTrue(DesktopImportReminders.due(dueAt, 0, mapOf(ImportSource.SPOTIFY to last), emptyMap(), ZoneOffset.UTC).isEmpty())
        assertTrue(DesktopImportReminders.due(dueAt, months, emptyMap(), emptyMap(), ZoneOffset.UTC).isEmpty())
        assertTrue(DesktopImportReminders.due(dueAt, months, mapOf(ImportSource.LASTFM to last), emptyMap(), ZoneOffset.UTC).isEmpty())
    }

    @Test fun monthsChoicesAndWantedFollowThePrefs() {
        val prefs = FilePrefs(prefsFile)
        assertEquals(3, DesktopImportReminders.months(prefs))
        assertFalse(DesktopImportReminders.wanted(prefs))
        prefs.edit().putInt(DesktopImportReminders.MONTHS, 6).apply()
        assertEquals(6, DesktopImportReminders.months(prefs))
        prefs.edit().putInt(DesktopImportReminders.MONTHS, 2).apply()
        assertEquals("not a choice: default", 3, DesktopImportReminders.months(prefs))
        prefs.edit().putInt(DesktopImportReminders.MONTHS, 1).putLong(DesktopImportReminders.lastKey(ImportSource.TAKEOUT), at("2025-01-01T00:00:00Z")).apply()
        assertTrue(DesktopImportReminders.wanted(prefs))
        assertNotNull(DesktopImportReminders.requestUrl(ImportSource.SPOTIFY))
        assertNotNull(DesktopImportReminders.requestUrl(ImportSource.TAKEOUT))
        assertEquals(null, DesktopImportReminders.requestUrl(ImportSource.LASTFM))
    }

    @Test fun remindDueBuildsPostsAndMarksReminded() {
        Strings.withLanguage("en") {
            val prefs = FilePrefs(prefsFile)
            val last = at("2025-01-15T12:00:00Z")
            prefs.edit()
                .putInt(DesktopImportReminders.MONTHS, 3)
                .putLong(DesktopImportReminders.lastKey(ImportSource.SPOTIFY), last)
                .putLong(DesktopImportReminders.lastKey(ImportSource.TAKEOUT), last)
                .apply()
            val now = at("2025-05-01T00:00:00Z")
            val posted = ArrayList<DesktopImportReminders.Reminder>()
            val first = DesktopImportReminders.remindDue(prefs, now, ZoneOffset.UTC) { r -> posted += r; true }
            assertEquals(2, first.size)
            assertEquals(setOf(ImportSource.SPOTIFY, ImportSource.TAKEOUT), first.map { it.source }.toSet())
            assertTrue(first.all { it.link == "prism://bring" })
            assertTrue(first.any { it.title.contains("Spotify") })
            assertTrue(first.any { it.title.contains("YouTube Music") })
            assertEquals(2, posted.size)
            assertEquals(now, prefs.getLong(DesktopImportReminders.remindedKey(ImportSource.SPOTIFY), 0))
            // Marked: nothing due again at once.
            assertTrue(DesktopImportReminders.remindDue(prefs, now, ZoneOffset.UTC) { posted += it; true }.isEmpty())
            assertEquals(2, posted.size)
        }
    }

    @Test fun desktopImportsExposesTheFlowSetterAndRemindDue() {
        val i = DesktopImports(db, FilePrefs(prefsFile), { emptyList() }, scope, pause = {}, now = { at("2025-05-01T00:00:00Z") }, autoMatch = false)
        assertEquals(3, i.remindMonths.value)
        i.setRemindMonths(6)
        assertEquals(6, i.remindMonths.value)
        assertEquals("6", FilePrefs(prefsFile).getString(DesktopImportReminders.MONTHS, null))
        i.setRemindMonths(99)
        assertEquals(3, i.remindMonths.value)
        FilePrefs(prefsFile).edit().putLong(DesktopImportReminders.lastKey(ImportSource.SPOTIFY), at("2025-01-15T12:00:00Z")).apply()
        // DesktopImports holds its own prefs instance: read through a fresh one for the due check would differ; use its
        // flow/setter above and the policy's own prefs test for remindDue. Here check the forwarder with the same prefs.
        val posted = ArrayList<DesktopImportReminders.Reminder>()
        // Put the last import in DesktopImports' own FilePrefs by using a fresh DesktopImports on the same file.
        val i2 = DesktopImports(db, FilePrefs(prefsFile), { emptyList() }, scope, pause = {}, now = { at("2025-05-01T00:00:00Z") }, autoMatch = false)
        val due = i2.remindDue { r -> posted += r; true }
        assertEquals(1, due.size)
        assertEquals(ImportSource.SPOTIFY, due.single().source)
    }
}
