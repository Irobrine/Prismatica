package com.prism.music

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import com.prism.music.data.Backup
import com.prism.music.data.BackupCrypto
import com.prism.music.data.BackupPart
import com.prism.music.data.BackupScans
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BackupDownloadsRecoveryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val data = files.parentFile!!

    private fun container(): AppContainer = AppContainer(app)
    private fun close(c: AppContainer) = lazyOf(c).closeAfterTest()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun createWalExoDb(dbFile: File, rowKey: String, keepOpen: Boolean = false): SQLiteDatabase? {
        dbFile.parentFile?.mkdirs()
        listOf("", "-wal", "-shm", "-journal").forEach { File(dbFile.path + it).delete() }
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        db.execSQL("CREATE TABLE IF NOT EXISTS test_downloads (id TEXT PRIMARY KEY)")
        db.execSQL("INSERT INTO test_downloads (id) VALUES (?)", arrayOf(rowKey))
        if (keepOpen) return db
        db.close()
        return null
    }

    @Test
    fun exportSnapshotsAllDatabasesWithoutWalOrShm() = runBlocking {
        val c = container()
        try {
            val db = c.db.openHelper.writableDatabase
            db.execSQL("INSERT INTO play_events (songId, timestamp, playedMs, excluded) VALUES ('wal-song', 12345, 50000, 0)")

            val exoFile = File(data, "databases/exoplayer_internal.db")
            val exoDb = createWalExoDb(exoFile, "dl-wal-1", keepOpen = true)!!

            val outZip = File(app.cacheDir, "accounts-downloads.zip").apply { delete() }
            val pw = "secret123".toCharArray()
            c.backup.export(
                Uri.fromFile(outZip),
                setOf(BackupPart.ACCOUNTS, BackupPart.DOWNLOADS, BackupPart.HISTORY, BackupPart.SCANS),
                password = pw,
            )
            exoDb.close()

            val entries = mutableListOf<String>()
            val extractedPrism = File(app.cacheDir, "extracted-prism.db").apply { delete() }
            val extractedExo = File(app.cacheDir, "extracted-exo.db").apply { delete() }
            val opened = BackupCrypto.open(outZip.inputStream(), "secret123".toCharArray())
            ZipInputStream(opened.stream).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    entries += e.name
                    if (e.name == "databases/prism.db") extractedPrism.outputStream().use { zip.copyTo(it) }
                    if (e.name == "databases/exoplayer_internal.db") extractedExo.outputStream().use { zip.copyTo(it) }
                }
                opened.drain()
            }

            assertTrue("prism.db in zip", "databases/prism.db" in entries)
            assertTrue("exoplayer_internal.db in zip", "databases/exoplayer_internal.db" in entries)
            assertFalse("no -wal in zip", entries.any { it.startsWith("databases/") && it.endsWith("-wal") })
            assertFalse("no -shm in zip", entries.any { it.startsWith("databases/") && it.endsWith("-shm") })
            assertFalse("no -journal in zip", entries.any { it.startsWith("databases/") && it.endsWith("-journal") })

            assertTrue("prism.db healthy", BackupScans.isHealthy(extractedPrism))
            assertTrue("exo.db healthy", BackupScans.isHealthy(extractedExo))

            SQLiteDatabase.openDatabase(extractedExo.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
                d.rawQuery("SELECT COUNT(*) FROM test_downloads WHERE id = 'dl-wal-1'", null).use { cur ->
                    assertTrue(cur.moveToFirst())
                    assertEquals(1, cur.getInt(0))
                }
            }
        } finally {
            close(c)
        }
    }

    @Test
    fun applyPendingStripsShmAndSettlesWalFromLegacyBackup() {
        val staging = File(files, "restore_pending").apply { deleteRecursively(); mkdirs() }
        val exoInStaging = File(staging, "databases/exoplayer_internal.db")
        val openDb = createWalExoDb(exoInStaging, "legacy-wal-row", keepOpen = true)!!
        val shmFile = File(exoInStaging.path + "-shm")
        val walFile = File(exoInStaging.path + "-wal")
        // Copy main, -wal, and -shm while open, then close and restore them to simulate a 1.7.0 backup with sidecars.
        val tmpMain = exoInStaging.readBytes()
        val tmpWal = if (walFile.exists()) walFile.readBytes() else ByteArray(0)
        val tmpShm = if (shmFile.exists()) shmFile.readBytes() else byteArrayOf(9, 8, 7, 6)
        openDb.close()
        exoInStaging.writeBytes(tmpMain)
        if (tmpWal.isNotEmpty()) walFile.writeBytes(tmpWal)
        shmFile.writeBytes(tmpShm)

        val manifestJson = """{"format":2,"app":"${app.packageName}","withDownloads":true,"parts":["DOWNLOADS"],"integrity":1}"""
        File(staging, "prism-backup.json").writeText(manifestJson)
        val integrityEntries = buildMap {
            put("databases/exoplayer_internal.db", sha256(exoInStaging.readBytes()))
            if (walFile.exists()) put("databases/exoplayer_internal.db-wal", sha256(walFile.readBytes()))
            if (shmFile.exists()) put("databases/exoplayer_internal.db-shm", sha256(shmFile.readBytes()))
        }
        val entriesJson = integrityEntries.entries.joinToString(",") { (k, v) -> "\"$k\":\"$v\"" }
        File(staging, "prism-integrity.json").writeText(
            """{"version":1,"entries":{$entriesJson},"manifest":"${sha256(manifestJson.toByteArray())}"}""",
        )
        File(staging, ".complete").writeText("1")

        Backup.applyPending(app)

        val restoredExo = File(data, "databases/exoplayer_internal.db")
        assertTrue(restoredExo.isFile)
        assertTrue(BackupScans.isHealthy(restoredExo))
        assertFalse(File(restoredExo.path + "-shm").exists())
        assertFalse(File(restoredExo.path + "-wal").exists())
        SQLiteDatabase.openDatabase(restoredExo.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
            d.rawQuery("SELECT COUNT(*) FROM test_downloads WHERE id = 'legacy-wal-row'", null).use { cur ->
                assertTrue(cur.moveToFirst())
                assertEquals(1, cur.getInt(0))
            }
        }
    }

    @Test
    fun applyPendingDropsCorruptExoDbAndKeepsOtherParts() {
        val staging = File(files, "restore_pending").apply { deleteRecursively(); mkdirs() }
        val exoInStaging = File(staging, "databases/exoplayer_internal.db").apply { parentFile?.mkdirs() }
        val corruptBytes = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(512) { 0x5A }
        exoInStaging.writeBytes(corruptBytes)

        val settingsBytes = """{"pure_black":"b:true"}""".toByteArray()
        File(staging, "settings.json").writeBytes(settingsBytes)

        val manifestJson =
            """{"format":2,"app":"${app.packageName}","withDownloads":true,"downloads":[{"id":"song-1","title":"Song 1","artists":[],"durationMs":1000}],"parts":["SETTINGS","DOWNLOADS"],"integrity":1}"""
        File(staging, "prism-backup.json").writeText(manifestJson)
        File(staging, "prism-integrity.json").writeText(
            """{"version":1,"entries":{"databases/exoplayer_internal.db":"${sha256(corruptBytes)}","settings.json":"${sha256(settingsBytes)}"},"manifest":"${sha256(manifestJson.toByteArray())}"}""",
        )
        File(staging, ".complete").writeText("1")

        File(data, "databases/exoplayer_internal.db").delete()
        Backup.applyPending(app)

        assertFalse("corrupt exoplayer_internal.db should not be installed", File(data, "databases/exoplayer_internal.db").exists())
        assertTrue("settings should still be staged", File(files, "restore_settings.json").isFile)
        assertTrue("downloads should be queued for redownload", File(files, "restore_downloads.json").isFile)
    }

    @Test
    fun databaseProviderRecoversFromCorruptExoDbOnDisk() {
        val exoFile = app.getDatabasePath("exoplayer_internal.db")
        exoFile.parentFile?.mkdirs()
        exoFile.writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(512) { 0x42 })
        File(exoFile.path + "-shm").writeBytes(byteArrayOf(1, 2, 3))

        val c = container()
        try {
            val db = c.databaseProvider.writableDatabase
            assertTrue(db.isOpen)
            assertTrue(BackupScans.isHealthy(exoFile))
        } finally {
            close(c)
        }
    }

    @Test
    fun applyPendingAbortsInsteadOfLoopingWhenApplyingSentinelExists() {
        val staging = File(files, "restore_pending").apply { deleteRecursively(); mkdirs() }
        val settingsBytes = """{"pure_black":"b:true"}""".toByteArray()
        File(staging, "settings.json").writeBytes(settingsBytes)
        val manifestJson = """{"format":2,"app":"${app.packageName}","parts":["SETTINGS"],"integrity":1}"""
        File(staging, "prism-backup.json").writeText(manifestJson)
        File(staging, "prism-integrity.json").writeText(
            """{"version":1,"entries":{"settings.json":"${sha256(settingsBytes)}"},"manifest":"${sha256(manifestJson.toByteArray())}"}""",
        )
        File(staging, ".complete").writeText("1")
        File(staging, ".applying").createNewFile()

        File(files, "restore_settings.json").delete()
        Backup.applyPending(app)

        assertFalse("staging should be deleted on interrupted apply", staging.exists())
        assertFalse("restore_settings.json should not be written", File(files, "restore_settings.json").exists())
    }

    @Test
    fun applyPendingRejectsCorruptPrismDbInsteadOfInstallingIt() {
        val staging = File(files, "restore_pending").apply { deleteRecursively(); mkdirs() }
        val prismInStaging = File(staging, "databases/prism.db").apply { parentFile?.mkdirs() }
        val corruptBytes = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(512) { 0x33 }
        prismInStaging.writeBytes(corruptBytes)
        val manifestJson = """{"format":2,"app":"${app.packageName}","parts":["HISTORY","SCANS"],"integrity":1}"""
        File(staging, "prism-backup.json").writeText(manifestJson)
        File(staging, "prism-integrity.json").writeText(
            """{"version":1,"entries":{"databases/prism.db":"${sha256(corruptBytes)}"},"manifest":"${sha256(manifestJson.toByteArray())}"}""",
        )
        File(staging, ".complete").writeText("1")

        File(data, "databases/prism.db").delete()
        Backup.applyPending(app)

        assertFalse("corrupt prism.db should not be installed", File(data, "databases/prism.db").exists())
        assertFalse("staging should be cleaned up", staging.exists())
    }

    @Test
    fun applyPendingSkipsMergeWhenPhoneDbHasNoScanRows() {
        val phoneDbFile = File(data, "databases/prism.db").apply { parentFile?.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(phoneDbFile, null).use { d ->
            d.execSQL("CREATE TABLE IF NOT EXISTS lyrics (songId TEXT PRIMARY KEY, source TEXT, synced INTEGER, content TEXT, fetchedAt INTEGER)")
        }

        val staging = File(files, "restore_pending").apply { deleteRecursively(); mkdirs() }
        val stagedDbFile = File(staging, "databases/prism.db").apply { parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(stagedDbFile, null).use { d ->
            d.execSQL("CREATE TABLE IF NOT EXISTS play_events (songId TEXT, timestamp INTEGER, playedMs INTEGER, excluded INTEGER)")
            d.execSQL("INSERT INTO play_events (songId, timestamp, playedMs, excluded) VALUES ('hist-1', 1000, 5000, 0)")
        }
        val dbBytes = stagedDbFile.readBytes()
        val manifestJson = """{"format":2,"app":"${app.packageName}","parts":["ACCOUNTS","HISTORY"],"scans":1,"integrity":1}"""
        File(staging, "prism-backup.json").writeText(manifestJson)
        File(staging, "prism-integrity.json").writeText(
            """{"version":1,"entries":{"databases/prism.db":"${sha256(dbBytes)}"},"manifest":"${sha256(manifestJson.toByteArray())}"}""",
        )
        File(staging, ".complete").writeText("1")

        Backup.applyPending(app)

        assertTrue(phoneDbFile.isFile)
        SQLiteDatabase.openDatabase(phoneDbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
            d.rawQuery("SELECT COUNT(*) FROM play_events WHERE songId = 'hist-1'", null).use { cur ->
                assertTrue(cur.moveToFirst())
                assertEquals(1, cur.getInt(0))
            }
        }
    }

    @Test
    fun backupCryptoCustomChunkSizeRoundTrips() {
        val payload = ByteArray(300 * 1024) { (it % 251).toByte() }
        val out = java.io.ByteArrayOutputStream()
        BackupCrypto.seal(out, "pw123".toCharArray(), chunkSize = 256 * 1024).use { it.write(payload) }
        val opened = BackupCrypto.open(out.toByteArray().inputStream(), "pw123".toCharArray())
        val readBack = opened.stream.use { s ->
            val buf = s.readBytes()
            opened.drain()
            buf
        }
        assertTrue(payload.contentEquals(readBack))
    }

    @Test
    fun devicePowerDoesNotFlag12GbFlagshipWith256MbMemoryClassAsConstrained() {
        assertFalse(
            com.prism.music.data.DevicePower.isConstrained(
                sdkInt = 34,
                lowRam = false,
                totalMem = 12_000_000_000L,
                cores = 8,
                memoryClass = 256,
            ),
        )
        assertTrue(
            com.prism.music.data.DevicePower.isConstrained(
                sdkInt = 34,
                lowRam = false,
                totalMem = 6_000_000_000L,
                cores = 8,
                memoryClass = 256,
            ),
        )
    }
}
