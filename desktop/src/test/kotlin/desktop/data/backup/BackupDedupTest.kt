package desktop.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.DedupStore
import com.prism.music.data.dedup.RelationSet
import desktop.data.DesktopDatabase
import desktop.data.TestDatabases
import desktop.scan.dedup.DesktopDedupDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The duplicate-songs database through backups, restores and bringing a phone's library over. */
class BackupDedupTest {
    @get:Rule val tmp = TemporaryFolder()

    private data class DedupRows(
        val fingerprints: List<String>,
        val relations: List<String>,
        val pins: List<String>,
        val exclusions: List<String>,
        val meta: List<String>,
    )

    private fun seedDedup(file: File, prefix: String) {
        file.parentFile?.mkdirs()
        val db = DesktopDedupDatabase.open(file)
        try {
            runBlocking {
                val store = DedupStore(db.dao())
                val fp = AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, longArrayOf(1L, 2L, 3L))
                store.putFingerprint("$prefix:fp", fp, 100, 200, 300)
                val set = RelationSet()
                set.confirm("$prefix:a", "$prefix:b", 9.0, 1L)
                set.addManual("$prefix:c", "$prefix:d", 2L)
                set.separate("$prefix:e", "$prefix:f", 3L)
                store.saveRelations(set)
                store.setPin("$prefix:pin", true, 4L)
                store.setExclusion("$prefix:ex", true, "made-up", 5L)
                store.setMeta(DedupStore.META_INDEX_OUTDATED, "$prefix-meta")
            }
        } finally {
            db.close()
        }
    }

    private fun rows(file: File): DedupRows {
        val db = DesktopDedupDatabase.open(file)
        try {
            return runBlocking {
                val store = DedupStore(db.dao())
                val set = store.relationSet()
                DedupRows(
                    fingerprints = store.fingerprints().map { it.key }.sorted(),
                    relations = set.all().map { "${it.a}|${it.b}|${it.source.name}" }.sorted(),
                    pins = store.pins().sorted(),
                    exclusions = store.exclusions().sorted(),
                    meta = listOfNotNull(store.meta(DedupStore.META_INDEX_OUTDATED)),
                )
            }
        } finally {
            db.close()
        }
    }

    private fun quickCheck(file: File): List<String> = TestDatabases.peek(file) {
        prepare("PRAGMA quick_check").use { st -> buildList { while (st.step()) add(st.getText(0)) } }
    }

    @Test
    fun backupOfLiveDedupWithWalWritesIsConsistentAndClean() {
        val dir = BackupKit.newDataDir("dedup-wal")
        val live = File(dir, "prism_dedup.db")
        seedDedup(live, "base")
        val zip = File(dir.parentFile, "dedup-wal-${dir.name}.zip")
        val c = BundledSQLiteDriver().open(live.absolutePath)
        try {
            c.prepare("PRAGMA journal_mode=WAL").use { it.step() }
            c.prepare("PRAGMA wal_autocheckpoint=0").use { it.step() }
            c.prepare(
                "INSERT INTO dedup_fingerprints (key, blob, version, sizeBytes, modifiedMs, durationMs, state, error, updatedAt) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { st ->
                st.bindText(1, "base:wal-fp")
                st.bindBlob(2, byteArrayOf(1, 2, 3))
                st.bindLong(3, AudioFingerprint.VERSION.toLong())
                st.bindLong(4, 10)
                st.bindLong(5, 20)
                st.bindLong(6, 30)
                st.bindText(7, "ok")
                st.bindNull(8)
                st.bindLong(9, 40)
                st.step()
            }
            c.prepare("INSERT INTO dedup_pins (songId, at) VALUES (?, ?)").use { st ->
                st.bindText(1, "base:wal-pin")
                st.bindLong(2, 50)
                st.step()
            }
            assertTrue("the write-ahead log holds the writes", File(live.path + "-wal").length() > 0L)
            DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(
                zip,
                setOf(BackupPart.HISTORY, BackupPart.SCANS),
            )
        } finally {
            c.close()
        }

        val exported = File(dir, "exported-prism_dedup.db")
        exported.writeBytes(BackupKit.entries(zip).getValue(PhoneBackup.DEDUP_DB_ENTRY).toByteArray())
        DedupBackup.validate(exported)
        assertEquals(listOf("ok"), quickCheck(exported))
        val exportedRows = rows(exported)
        assertEquals(listOf("base:fp", "base:wal-fp"), exportedRows.fingerprints)
        assertTrue("base:wal-pin" in exportedRows.pins)

        val restored = BackupKit.newDataDir("dedup-wal-restored")
        assertTrue(BackupKit.restore(zip, restored) is PendingRestore.Result.Done)
        val restoredRows = rows(File(restored, "prism_dedup.db"))
        assertEquals(listOf("base:fp", "base:wal-fp"), restoredRows.fingerprints)
        assertTrue("base:wal-pin" in restoredRows.pins)
        assertTrue("base:a|base:b|CONFIRMED" in restoredRows.relations)
    }

    @Test
    fun corruptTruncatedOrNewerDedupIsRefusedAndLeavesLiveDatabaseIntact() {
        val goodDir = BackupKit.newDataDir("dedup-good")
        val goodDedup = File(goodDir, "prism_dedup.db")
        seedDedup(goodDedup, "good")
        val goodZip = File(goodDir.parentFile, "dedup-good-${goodDir.name}.zip")
        DesktopBackup(goodDir, null, BackupKit.settingsWithChoices(goodDir)).export(
            goodZip,
            setOf(BackupPart.HISTORY, BackupPart.SCANS),
        )
        val entries = BackupKit.entries(goodZip).mapValues { it.value.toByteArray() }

        val liveDir = BackupKit.newDataDir("dedup-live")
        val liveDedup = File(liveDir, "prism_dedup.db")
        seedDedup(liveDedup, "live")

        fun badZip(name: String, bytes: ByteArray): File {
            val out = File(liveDir.parentFile, "$name-${liveDir.name}.zip")
            val replaced = entries.map { (n, b) -> n to (if (n == PhoneBackup.DEDUP_DB_ENTRY) bytes else b) }
            return BackupKit.zip(out, *replaced.toTypedArray())
        }
        val newer = File(liveDir.parentFile, "newer-${liveDir.name}.db")
        goodDedup.copyTo(newer, overwrite = true)
        val c = BundledSQLiteDriver().open(newer.absolutePath)
        try {
            c.execSQL("PRAGMA user_version = 2")
        } finally {
            c.close()
        }
        val cases = listOf(
            "garbage" to badZip("garbage", ByteArray(4096) { 7 }),
            "truncated" to badZip("truncated", goodDedup.readBytes().copyOf(120)),
            "newer" to badZip("newer", newer.readBytes()),
        )
        for ((name, zip) in cases) {
            val before = liveDedup.readBytes()
            try {
                BackupRestore.stage(zip, liveDir)
                fail("the $name dedup database was staged")
            } catch (e: PhoneBackupException) {
                if (name == "newer") assertEquals("That backup is from a newer Prism; update first", e.message)
                else assertEquals("That file isn't a Prism backup", e.message)
            }
            assertFalse(name, BackupRestore.isPending(liveDir))
            assertFalse(name, File(liveDir, BackupRestore.PENDING).exists())
            assertArrayEquals(name, before, liveDedup.readBytes())
            assertEquals(name, listOf("live:fp"), rows(liveDedup).fingerprints)
        }

        // A waiting restore whose staged dedup database is damaged is refused before it touches the live one.
        val liveBefore = liveDedup.readBytes()
        BackupRestore.stage(goodZip, liveDir)
        val stagedDedup = File(liveDir, "${BackupRestore.PENDING}/db/prism_dedup.db")
        assertTrue(stagedDedup.isFile)
        stagedDedup.writeBytes(ByteArray(4096) { 3 })
        assertTrue(PendingRestore.apply(liveDir) is PendingRestore.Result.Failed)
        assertFalse(File(liveDir, BackupRestore.PENDING).exists())
        assertFalse(File(liveDir, PendingRestore.PREVIOUS).exists())
        assertArrayEquals("live dedup kept", liveBefore, liveDedup.readBytes())
        assertEquals(listOf("live:fp"), rows(liveDedup).fingerprints)
    }

    @Test
    fun aFailedRestorePutsTheLiveDedupDatabaseAndItsLogBackTogether() {
        val aDir = BackupKit.newDataDir("dedup-undo-a")
        seedDedup(File(aDir, "prism_dedup.db"), "a")
        val zip = File(aDir.parentFile, "dedup-undo-${aDir.name}.zip")
        DesktopBackup(aDir, null, BackupKit.settingsWithChoices(aDir)).export(
            zip,
            setOf(BackupPart.HISTORY, BackupPart.SCANS),
        )

        val bDir = BackupKit.newDataDir("dedup-undo-b")
        val bDedup = File(bDir, "prism_dedup.db")
        seedDedup(bDedup, "live")
        val source = File(tmp.newFolder("source"), "prism_dedup.db")
        seedDedup(source, "live")
        TestDatabases.withRowsInTheLog(source, bDedup) {
            execSQL("INSERT INTO dedup_pins (songId, at) VALUES ('live:wal-pin', 50)")
        }
        val liveWal = File(bDedup.path + "-wal")
        assertTrue("the live database has a log", liveWal.isFile && liveWal.length() > 0L)
        val beforeDb = bDedup.readBytes()
        val beforeWal = liveWal.readBytes()
        val livePinsBefore = TestDatabases.peek(bDedup) {
            prepare("SELECT songId FROM dedup_pins ORDER BY songId").use { st ->
                buildList { while (st.step()) add(st.getText(0)) }
            }
        }
        assertTrue("live:wal-pin" in livePinsBefore)

        BackupRestore.stage(zip, bDir)
        PendingRestore.onStep = { if (it == "prefs") throw java.io.IOException("made-up failure after the dedup swap") }
        try {
            assertTrue(PendingRestore.apply(bDir) is PendingRestore.Result.Failed)
        } finally {
            PendingRestore.onStep = {}
        }
        assertFalse(File(bDir, PendingRestore.PREVIOUS).exists())
        assertFalse(File(bDir, BackupRestore.PENDING).exists())
        assertArrayEquals(beforeDb, bDedup.readBytes())
        assertTrue(liveWal.isFile)
        assertArrayEquals(beforeWal, liveWal.readBytes())
        val back = rows(bDedup)
        assertEquals(listOf("live:fp"), back.fingerprints)
        assertTrue("live:wal-pin" in back.pins)
    }

    @Test
    fun historyAndScansSplitDedupTablesAndMergeWithTheLiveDatabase() {
        val aDir = BackupKit.newDataDir("dedup-split-a")
        seedDedup(File(aDir, "prism_dedup.db"), "a")
        val settings = BackupKit.settingsWithChoices(aDir)
        val historyZip = File(aDir.parentFile, "split-history-${aDir.name}.zip")
        DesktopBackup(aDir, null, settings).export(historyZip, setOf(BackupPart.HISTORY))
        val scansZip = File(aDir.parentFile, "split-scans-${aDir.name}.zip")
        DesktopBackup(aDir, null, settings).export(scansZip, setOf(BackupPart.SCANS))
        val fullZip = File(aDir.parentFile, "split-full-${aDir.name}.zip")
        DesktopBackup(aDir, null, settings).export(fullZip, setOf(BackupPart.HISTORY, BackupPart.SCANS))

        // History keeps the live fingerprints and takes the backup's decisions, pins, exclusions and meta.
        val bDir = BackupKit.newDataDir("dedup-split-b")
        seedDedup(File(bDir, "prism_dedup.db"), "b")
        assertTrue(BackupKit.restore(historyZip, bDir) is PendingRestore.Result.Done)
        val afterHistory = rows(File(bDir, "prism_dedup.db"))
        assertEquals(listOf("b:fp"), afterHistory.fingerprints)
        assertEquals(
            listOf("a:a|a:b|CONFIRMED", "a:c|a:d|MANUAL", "a:e|a:f|SEPARATED"),
            afterHistory.relations,
        )
        assertEquals(listOf("a:pin"), afterHistory.pins)
        assertEquals(listOf("a:ex"), afterHistory.exclusions)
        assertEquals(listOf("a-meta"), afterHistory.meta)

        // Scan results take only the backup's fingerprints; the live decisions stay.
        val cDir = BackupKit.newDataDir("dedup-split-c")
        seedDedup(File(cDir, "prism_dedup.db"), "c")
        assertTrue(BackupKit.restore(scansZip, cDir) is PendingRestore.Result.Done)
        val afterScans = rows(File(cDir, "prism_dedup.db"))
        assertEquals(listOf("a:fp"), afterScans.fingerprints)
        assertEquals(
            listOf("c:a|c:b|CONFIRMED", "c:c|c:d|MANUAL", "c:e|c:f|SEPARATED"),
            afterScans.relations,
        )
        assertEquals(listOf("c:pin"), afterScans.pins)
        assertEquals(listOf("c:ex"), afterScans.exclusions)
        assertEquals(listOf("c-meta"), afterScans.meta)

        // Both parts together replace the whole database.
        val dDir = BackupKit.newDataDir("dedup-split-d")
        seedDedup(File(dDir, "prism_dedup.db"), "d")
        assertTrue(BackupKit.restore(fullZip, dDir) is PendingRestore.Result.Done)
        val afterFull = rows(File(dDir, "prism_dedup.db"))
        assertEquals(listOf("a:fp"), afterFull.fingerprints)
        assertEquals(
            listOf("a:a|a:b|CONFIRMED", "a:c|a:d|MANUAL", "a:e|a:f|SEPARATED"),
            afterFull.relations,
        )
        assertEquals(listOf("a:pin"), afterFull.pins)
        assertEquals(listOf("a:ex"), afterFull.exclusions)
        assertEquals(listOf("a-meta"), afterFull.meta)
    }

    @Test
    fun bringingAPhoneLibraryInstallsItsDedupDatabaseAndLog() {
        val work = BackupKit.newDataDir("bring-dedup-work")
        val phoneDb = TestDatabases.phoneBuilt(File(work, "phone/prism.db"))
        val phoneDedup = File(work, "phone/prism_dedup.db")
        seedDedup(phoneDedup, "phone")
        val dedupWithWal = TestDatabases.withRowsInTheLog(
            phoneDedup,
            File(work, "phone-wal/prism_dedup.db"),
        ) {
            execSQL("INSERT INTO dedup_pins (songId, at) VALUES ('phone:wal-pin', 50)")
        }
        val zip = BackupKit.zip(
            File(work, "phone-bring.zip"),
            PhoneBackup.MANIFEST to (
                """{"format":2,"app":"com.prism.music","versionCode":72,"versionName":"1.8.9.5","createdAt":1,""" +
                    """"withDownloads":false,"downloads":[],"parts":["SETTINGS","HISTORY"]}"""
                ).toByteArray(),
            "settings.json" to "{}".toByteArray(),
            PhoneBackup.DB_ENTRY to phoneDb.readBytes(),
            PhoneBackup.DEDUP_DB_ENTRY to dedupWithWal.readBytes(),
            PhoneBackup.DEDUP_WAL_ENTRY to File(dedupWithWal.path + "-wal").readBytes(),
        )
        val desktopDir = BackupKit.newDataDir("bring-dedup-desktop")
        val liveDedup = File(desktopDir, "prism_dedup.db")
        seedDedup(liveDedup, "desktop")
        DesktopDatabase.open(File(desktopDir, "prism.db")).use { desktop ->
            val result = PhoneBackup.read(zip, work).use { b ->
                importLibrary(b, desktop, keepIn = File(work, "kept"))
            }
            assertTrue("imported: $result", result is LibraryImport.Imported)
            assertEquals(1, runBlocking { desktop.db.desktopLibrary().songCount() })
        }
        assertFalse(File(liveDedup.path + "-wal").exists())
        val restored = rows(liveDedup)
        assertEquals(listOf("phone:fp"), restored.fingerprints)
        assertTrue("phone:pin" in restored.pins)
        assertTrue("phone:wal-pin" in restored.pins)
        assertFalse("desktop:fp" in restored.fingerprints)
    }

    @Test
    fun bringingALibraryRefusesCorruptOrNewerDedupAndLeavesTheDesktopAlone() {
        val work = BackupKit.newDataDir("bring-bad-work")
        val phoneDb = TestDatabases.phoneBuilt(File(work, "phone/prism.db"))
        fun zip(name: String, dedupBytes: ByteArray): File = BackupKit.zip(
            File(work, "phone-$name.zip"),
            PhoneBackup.MANIFEST to (
                """{"format":2,"app":"com.prism.music","versionCode":72,"versionName":"1.8.9.5","createdAt":1,""" +
                    """"withDownloads":false,"downloads":[],"parts":["SETTINGS","HISTORY"]}"""
                ).toByteArray(),
            "settings.json" to "{}".toByteArray(),
            PhoneBackup.DB_ENTRY to phoneDb.readBytes(),
            PhoneBackup.DEDUP_DB_ENTRY to dedupBytes,
        )
        val newerFile = File(work, "newer.db")
        seedDedup(newerFile, "newer")
        val c = BundledSQLiteDriver().open(newerFile.absolutePath)
        try {
            c.execSQL("PRAGMA user_version = 2")
        } finally {
            c.close()
        }
        val cases = listOf(
            Triple("garbage", zip("garbage", ByteArray(4096) { 7 }), "That file isn't a Prism backup"),
            Triple("newer", zip("newer", newerFile.readBytes()), "That backup is from a newer Prism; update first"),
        )
        val desktopDir = BackupKit.newDataDir("bring-bad-desktop")
        val liveDedup = File(desktopDir, "prism_dedup.db")
        seedDedup(liveDedup, "desktop")
        DesktopDatabase.open(File(desktopDir, "prism.db")).use { desktop ->
            runBlocking { desktop.db.songs().upsert(BackupKit.song("mine", "My own song")) }
            for ((name, zip, message) in cases) {
                val liveBefore = liveDedup.readBytes()
                try {
                    PhoneBackup.read(zip, work).use { b ->
                        importLibrary(b, desktop, replace = true, keepIn = File(work, "kept"))
                    }
                    fail("$name dedup database was brought in")
                } catch (e: PhoneBackupException) {
                    assertEquals(name, message, e.message)
                }
                assertEquals("My own song", runBlocking { desktop.db.songs().get("mine")?.title })
                assertNull(name, runBlocking { desktop.db.songs().get("base") })
                assertArrayEquals(name, liveBefore, liveDedup.readBytes())
            }
            assertEquals(listOf("desktop:fp"), rows(liveDedup).fingerprints)
        }
    }
}
