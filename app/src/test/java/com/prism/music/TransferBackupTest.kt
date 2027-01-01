package com.prism.music

import com.prism.music.data.Backup
import com.prism.music.data.TransferWire
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File

/** USB transfer to the desktop: everything compatible, never Accounts or phone-only models, and only changed entries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TransferBackupTest {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val data = files.parentFile!!

    private data class Frame(val total: Long, val start: Long, val bytes: ByteArray)

    private fun put(rel: String, text: String) = File(data, rel).apply { parentFile?.mkdirs(); writeText(text) }
    private fun xml(body: String) = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n$body</map>\n"

    private fun sqliteDb(rel: String, table: String) {
        val f = File(data, rel).apply { parentFile?.mkdirs(); delete() }
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS `$table` (id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO `$table` (id) VALUES ('one')")
        }
        listOf("-wal", "-shm", "-journal").forEach { File(f.path + it).delete() }
    }

    private fun frames(bytes: ByteArray): Map<String, Frame> {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val magic = ByteArray(TransferWire.MAGIC.length)
        input.readFully(magic)
        assertArrayEquals(TransferWire.MAGIC.toByteArray(Charsets.UTF_8), magic)
        val out = LinkedHashMap<String, Frame>()
        while (true) {
            val nameLen = try {
                input.readInt()
            } catch (_: java.io.EOFException) {
                break
            }
            val name = String(ByteArray(nameLen).also(input::readFully), Charsets.UTF_8)
            val total = input.readLong()
            val start = input.readLong()
            val payload = ByteArray((total - start).toInt())
            input.readFully(payload)
            out[name] = Frame(total, start, payload)
        }
        return out
    }

    @Test fun transferManifestAndBundlesExcludeSignInsModelsAndOnlySendRequestedEntries(): Unit = runBlocking {
        val c = AppContainer(app)
        try {
            put("shared_prefs/looks.xml", xml("    <string name=\"basis\">phone-look</string>\n"))
            put("shared_prefs/spotify.xml", xml("    <string name=\"client_id\">made-up</string>\n"))
            put("shared_prefs/lastfm.xml", xml("    <string name=\"session\">made-up</string>\n"))
            put("files/library/prism.json", """{"playlists":[{"id":"PL1","name":"Mine"}]}""")
            put("files/account/prism-account.json", """{"secret":"made-up"}""")
            put("files/models/model.bin", "phone-only model")
            put("files/looks/my-one.json", """{"id":"my-one"}""")
            put("files/stems/song1.pcm", "stem")
            put("files/scan_files.json", """{"files":[]}""")
            put("files/lyrics-enhance/jobs.json", "in-progress")
            sqliteDb("databases/prism_dedup.db", "dedup_fingerprints")
            val manifest = c.backup.transferManifest()
            assertFalse("Accounts never travel", "ACCOUNTS" in manifest.parts)
            val names = manifest.entries.map { it.name }.toSet()
            assertTrue("files/library/prism.json" in names)
            assertTrue("shared_prefs/looks.xml" in names)
            assertTrue("files/looks/my-one.json" in names)
            assertTrue("files/stems/song1.pcm" in names)
            assertTrue("the dedup database travels with a transfer", "databases/prism_dedup.db" in names)
            val dedupEntry = manifest.entries.first { it.name == "databases/prism_dedup.db" }
            assertEquals(-1L, dedupEntry.size)
            assertTrue("dedup is fingerprinted like the other database: ${dedupEntry.sig}", dedupEntry.sig.startsWith("db:"))
            assertTrue("vocabulary bookmarks travel with the library", "files/library/vocab_bookmarks.json" in names)
            assertTrue("Canvas picks travel with the library", "files/library/canvas_clips.json" in names)
            for (bad in listOf(
                "files/account/prism-account.json", "shared_prefs/spotify.xml", "shared_prefs/lastfm.xml",
                "files/models/model.bin", "files/scan_files.json", "files/lyrics-enhance/jobs.json",
            )) {
                assertFalse("$bad is not compatible with a computer", bad in names)
            }

            // A subset bundle holds the manifest and only the entries asked for, raw and uncompressed.
            val subset = ByteArrayOutputStream()
            c.backup.exportTransfer(subset, setOf("files/library/prism.json"))
            val sub = frames(subset.toByteArray())
            assertEquals(setOf(TransferWire.MANIFEST_ENTRY, "files/library/prism.json"), sub.keys)
            val manifestText = sub.getValue(TransferWire.MANIFEST_ENTRY).bytes.decodeToString()
            assertFalse("the backup manifest never names Accounts", "\"ACCOUNTS\"" in manifestText)
            assertFalse("a transfer has no trailing integrity list to mismatch its subset", "\"integrity\":1" in manifestText)
            assertFalse("settings and sign-in files stay out of a subset", "settings.json" in sub)
            val libraryBytes = File(data, "files/library/prism.json").readBytes()
            assertArrayEquals(libraryBytes, sub.getValue("files/library/prism.json").bytes)

            // A resumed entry starts at the requested byte offset and carries the rest.
            val resumed = ByteArrayOutputStream()
            c.backup.exportTransfer(resumed, setOf("files/library/prism.json"), offset = 5)
            val part = frames(resumed.toByteArray()).getValue("files/library/prism.json")
            assertEquals(5L, part.start)
            assertEquals(libraryBytes.size.toLong(), part.total)
            assertArrayEquals(libraryBytes.copyOfRange(5, libraryBytes.size), part.bytes)

            // The first transfer (all entries) has the stems and looks, and still no sign-ins or models.
            val full = ByteArrayOutputStream()
            c.backup.exportTransfer(full, null)
            val all = frames(full.toByteArray())
            assertTrue("files/looks/my-one.json" in all)
            assertTrue("files/stems/song1.pcm" in all)
            assertTrue("shared_prefs/looks.xml" in all)
            assertTrue("the dedup database is sent", "databases/prism_dedup.db" in all)
            assertTrue("the library sends vocabulary bookmarks", "files/library/vocab_bookmarks.json" in all)
            assertTrue("the library sends Canvas picks", "files/library/canvas_clips.json" in all)
            assertFalse(all.keys.any { it.startsWith("files/account/") || it.startsWith("files/models/") || it == "shared_prefs/spotify.xml" })
            // The snapshot of the dedup database is a whole SQLite database, and its frame matches the byte length sent.
            val dedupFrame = all.getValue("databases/prism_dedup.db")
            assertEquals(dedupFrame.total, dedupFrame.start + dedupFrame.bytes.size.toLong())
            assertTrue("SQLite header", dedupFrame.bytes.copyOfRange(0, 15).decodeToString() == "SQLite format 3")

            // A changed file gets a new fingerprint so the next transfer sends only it.
            val before = manifest.entries.first { it.name == "files/library/prism.json" }.sig
            val library = File(data, "files/library/prism.json")
            library.writeText("""{"playlists":[{"id":"PL2","name":"Changed"}]}""")
            library.setLastModified(library.lastModified() + 2_000)
            val after = c.backup.transferManifest().entries.first { it.name == "files/library/prism.json" }.sig
            assertNotEquals(before, after)
            assertTrue(Backup.TRANSFER_PARTS.none { it.name == "ACCOUNTS" })
        } finally {
            lazyOf(c).closeAfterTest()
        }
    }
}
