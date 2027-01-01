package desktop.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import desktop.offline.DownloadEntry
import desktop.offline.DownloadImport
import desktop.offline.DownloadIndex
import desktop.offline.DownloadState
import desktop.offline.DesktopDownloads
import desktop.offline.FileFetcher
import desktop.offline.SongSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The phone backup's Downloads part is copied into the desktop's download store without any phone code changes:
 * completed Media3 downloads are rebuilt from SimpleCache spans, partial/failed downloads and video side parts are left
 * out, and an existing desktop download of the same song stays.
 */
class PhoneDownloadsImportTest {
    @get:Rule val tmp = TemporaryFolder()

    private val uidHex = "1a2b3c4d"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun zip(to: File, vararg entries: Pair<String, ByteArray>): File {
        ZipOutputStream(to.outputStream()).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return to
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun metadata(length: Long?): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            if (length == null) out.writeInt(0)
            else {
                out.writeInt(1)
                out.writeUTF("exo_len")
                out.writeInt(8)
                out.writeLong(length)
            }
        }
        return bytes.toByteArray()
    }

    private data class Row(
        val id: String,
        val customKey: String?,
        val data: ByteArray,
        val state: Int = 3,
        val contentLength: Long,
        val start: Long = 1000,
        val uri: String = "prism://audio/$id",
    )

    private data class IndexRow(val id: Int, val key: String, val length: Long?)

    private fun exoDb(file: File, rows: List<Row>, index: List<IndexRow>) {
        file.parentFile.mkdirs()
        val c = BundledSQLiteDriver().open(file.absolutePath)
        try {
            c.execSQL(
                "CREATE TABLE ExoPlayerDownloads (id TEXT PRIMARY KEY NOT NULL,mime_type TEXT,uri TEXT NOT NULL," +
                    "stream_keys TEXT NOT NULL,custom_cache_key TEXT,data BLOB NOT NULL,state INTEGER NOT NULL," +
                    "start_time_ms INTEGER NOT NULL,update_time_ms INTEGER NOT NULL,content_length INTEGER NOT NULL," +
                    "stop_reason INTEGER NOT NULL,failure_reason INTEGER NOT NULL,percent_downloaded REAL NOT NULL," +
                    "bytes_downloaded INTEGER NOT NULL,key_set_id BLOB NOT NULL)",
            )
            c.execSQL("CREATE TABLE ExoPlayerVersions (feature INTEGER NOT NULL,instance_uid TEXT NOT NULL,version INTEGER NOT NULL,PRIMARY KEY (feature, instance_uid))")
            c.execSQL("CREATE TABLE ExoPlayerCacheIndex$uidHex (id INTEGER PRIMARY KEY NOT NULL,key TEXT NOT NULL,metadata BLOB NOT NULL)")
            for (r in rows) {
                c.prepare(
                    "INSERT INTO ExoPlayerDownloads (id,mime_type,uri,stream_keys,custom_cache_key,data,state,start_time_ms," +
                        "update_time_ms,content_length,stop_reason,failure_reason,percent_downloaded,bytes_downloaded,key_set_id) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                ).use { st ->
                    st.bindText(1, r.id)
                    st.bindNull(2)
                    st.bindText(3, r.uri)
                    st.bindText(4, "[]")
                    if (r.customKey == null) st.bindNull(5) else st.bindText(5, r.customKey)
                    st.bindBlob(6, r.data)
                    st.bindLong(7, r.state.toLong())
                    st.bindLong(8, r.start)
                    st.bindLong(9, r.start)
                    st.bindLong(10, r.contentLength)
                    st.bindLong(11, 0)
                    st.bindLong(12, 0)
                    st.bindDouble(13, if (r.state == 3) 100.0 else 40.0)
                    st.bindLong(14, 0)
                    st.bindBlob(15, ByteArray(0))
                    st.step()
                }
            }
            for (r in index) {
                c.prepare("INSERT INTO ExoPlayerCacheIndex$uidHex (id,key,metadata) VALUES (?,?,?)").use { st ->
                    st.bindLong(1, r.id.toLong())
                    st.bindText(2, r.key)
                    st.bindBlob(3, metadata(r.length))
                    st.step()
                }
            }
        } finally {
            c.close()
        }
    }

    private fun song(id: String, title: String) = Song(id, title, listOf(ArtistRef("Made-up Artist")), durationSec = 180)

    private fun songData(song: Song) = InnerTube.json.encodeToString(Song.serializer(), song).toByteArray()

    private fun webm(size: Int, seed: Int = 7) = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(size - 4) { ((it * 31 + seed) and 0xFF).toByte() }

    private fun m4a(size: Int, seed: Int = 9) =
        byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) + ByteArray(size - 8) { ((it * 17 + seed) and 0xFF).toByte() }

    private fun manifest(parts: String, songs: List<Song> = emptyList(), integrity: Int = 0): ByteArray {
        val downloads = InnerTube.json.encodeToString(ListSerializer(Song.serializer()), songs)
        return ("""{"format":2,"app":"com.prism.music","versionCode":80,"versionName":"1.9.2","createdAt":1,""" +
            """"withDownloads":true,"parts":[$parts],"scans":1,"integrity":$integrity,"downloads":$downloads}""").toByteArray()
    }

    private fun backupZip(
        work: File,
        rows: List<Row>,
        index: List<IndexRow>,
        spans: List<Triple<String, Int, ByteArray>>,
        manifestSongs: List<Song>,
        prefs: Map<String, String> = emptyMap(),
        parts: String = "\"DOWNLOADS\"",
        integrity: Boolean = false,
    ): File {
        val db = File(work, "exoplayer_internal.db")
        exoDb(db, rows, index)
        val entries = LinkedHashMap<String, ByteArray>()
        entries["databases/exoplayer_internal.db"] = db.readBytes()
        entries["files/downloads/$uidHex.uid"] = ByteArray(0)
        for ((contentId, pos, bytes) in spans) {
            val sub = (pos % 10).toString()
            entries["files/downloads/$sub/$contentId.$pos.1234.v3.exo"] = bytes
        }
        for ((name, xml) in prefs) entries["shared_prefs/$name.xml"] = xml.toByteArray()
        entries["prism-backup.json"] = manifest(parts, manifestSongs, if (integrity) 1 else 0)
        if (integrity) {
            val hashes = entries.filterKeys { it != "prism-backup.json" }.entries.joinToString(",") { (n, b) -> "\"$n\":\"${sha(b)}\"" }
            entries["prism-integrity.json"] = """{"version":1,"entries":{$hashes},"manifest":"${sha(entries.getValue("prism-backup.json"))}"}""".toByteArray()
        }
        return zip(File(work, "phone-downloads.zip"), *entries.toList().toTypedArray())
    }

    private fun downloads(data: File): DesktopDownloads =
        DesktopDownloads(data, FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network in this test") }), scope)

    @Test
    fun finishedPhoneDownloadsAreRebuiltFromMedia3CacheAndOtherPartsAreSkipped() {
        val work = tmp.newFolder("work")
        val s1 = song("s1", "Phone Song One")
        val s2 = song("s2", "Partial Phone Song")
        val s3 = song("s3", "Split Phone Song")
        val s4 = song("s4", "Manifest Fallback Song")
        val s5 = song("s5", "Broken Phone Song")
        val s1Bytes = webm(500, 3)
        val s3Bytes = m4a(700, 5)
        val s4Bytes = webm(300, 8)
        val s5Bytes = webm(400, 11)
        val rows = listOf(
            Row("s1", "s1", songData(s1), contentLength = s1Bytes.size.toLong(), start = 111),
            Row("s2", "s2", songData(s2), state = 2, contentLength = 200, start = 222),
            // A complete row whose expected length is longer than its spans: a hole/cut-short copy, not imported.
            Row("s5", "s5", songData(s5), contentLength = s5Bytes.size.toLong() + 100, start = 333),
            // Video side parts (picture and the video's own sound) are never song downloads.
            Row("vpic:vid1", "video:vid1", "not a song".toByteArray(), contentLength = 10),
            Row("vaud:vid1", "vid1", "not a song".toByteArray(), contentLength = 10),
            // Split across two spans; its row has no content length, so the cache metadata's exo_len is used.
            Row("s3", "s3", songData(s3), contentLength = -1, start = 444),
            // No data blob and no custom cache key: the manifest names the song, the cache key is the request uri.
            Row("s4", null, ByteArray(0), contentLength = s4Bytes.size.toLong(), start = 555, uri = "prism://audio/s4"),
        )
        val index = listOf(
            IndexRow(1, "s1", s1Bytes.size.toLong()),
            IndexRow(2, "s2", 200),
            IndexRow(3, "s3", s3Bytes.size.toLong()),
            IndexRow(4, "prism://audio/s4", s4Bytes.size.toLong()),
            IndexRow(5, "s5", s5Bytes.size.toLong()),
            IndexRow(6, "video:vid1", 10),
            IndexRow(7, "vid1", 10),
        )
        val spans = listOf(
            Triple("1", 0, s1Bytes),
            Triple("2", 0, ByteArray(200) { 2 }),
            Triple("3", 0, s3Bytes.copyOfRange(0, 300)),
            Triple("3", 300, s3Bytes.copyOfRange(300, s3Bytes.size)),
            Triple("4", 0, s4Bytes),
            Triple("5", 0, s5Bytes),
            Triple("6", 0, ByteArray(10) { 6 }),
            Triple("7", 0, ByteArray(10) { 7 }),
        )
        val prefs = mapOf(
            "download_formats" to """<map><string name="s1">251|500|abc</string></map>""",
            "download_added_times" to """<map><long name="s1" value="123456789" /></map>""",
        )
        val zip = backupZip(work, rows, index, spans, listOf(s1, s3, s4, s5), prefs)

        val data = tmp.newFolder("data")
        assertEquals(setOf(BackupPart.DOWNLOADS), BackupRestore.partsOf(zip))
        val restored = BackupKit.restore(zip, data) as PendingRestore.Result.Done
        assertTrue(BackupPart.DOWNLOADS in restored.staged.partSet)
        // The staged hand-over and audio are put in place. The phone's raw cache and Downloads prefs are kept under
        // phone/ as well, so a phone -> desktop -> phone round trip loses nothing.
        assertTrue(File(data, DownloadImport.FILE).isFile)
        assertTrue(File(data, "downloads/s1.webm").isFile)
        assertTrue(File(data, "phone/files/downloads/$uidHex.uid").isFile)
        assertTrue(File(data, "phone/files/downloads").walkTopDown().any { it.isFile && it.name.endsWith(".v3.exo") })
        assertTrue(File(data, "phone/shared_prefs/download_formats.xml").isFile)
        assertTrue(File(data, "phone/shared_prefs/download_added_times.xml").isFile)

        val d = downloads(data).also { opened += it }
        assertEquals(setOf("s1", "s3", "s4"), d.downloads.value.keys)
        assertEquals(DownloadState.DONE, d.downloads.value.getValue("s1").state)
        assertArrayEquals(s1Bytes, d.fileOf("s1")!!.readBytes())
        assertArrayEquals(s3Bytes, d.fileOf("s3")!!.readBytes())
        assertArrayEquals(s4Bytes, d.fileOf("s4")!!.readBytes())
        assertEquals("s1.webm", d.fileOf("s1")!!.name)
        assertEquals("s3.m4a", d.fileOf("s3")!!.name)
        assertEquals("s4.webm", d.fileOf("s4")!!.name)
        assertEquals("audio/webm", d.index["s1"]!!.mime)
        assertEquals("audio/mp4", d.index["s3"]!!.mime)
        assertEquals(251, d.index["s1"]!!.itag)
        assertEquals(123456789L, d.index["s1"]!!.addedAt)
        assertEquals("Phone Song One", d.index["s1"]!!.song.title)
        assertFalse("partial download imported", "s2" in d.downloads.value)
        assertFalse("broken download imported", "s5" in d.downloads.value)
        assertFalse("video side part imported", "vpic:vid1" in d.downloads.value || "vaud:vid1" in d.downloads.value)
        assertFalse("hand-over file left", File(data, DownloadImport.FILE).exists())
        assertNotNull(d.index["s1"])
        assertNull(d.index["s2"])
        assertTrue(File(data, "downloads.json").isFile)
        assertTrue(File(data, "downloads.json").readText().contains("\"s1\""))
    }

    @Test
    fun aFinishedDesktopDownloadOfTheSameSongIsKeptAndTheImportedCopyIsDropped() {
        val work = tmp.newFolder("work")
        val s1 = song("s1", "Phone Song One")
        val s3 = song("s3", "Split Phone Song")
        val phone1 = webm(500, 3)
        val phone3 = m4a(300, 5)
        val rows = listOf(
            Row("s1", "s1", songData(s1), contentLength = phone1.size.toLong()),
            Row("s3", "s3", songData(s3), contentLength = phone3.size.toLong()),
        )
        val index = listOf(IndexRow(1, "s1", phone1.size.toLong()), IndexRow(2, "s3", phone3.size.toLong()))
        val spans = listOf(Triple("1", 0, phone1), Triple("2", 0, phone3))
        val zip = backupZip(work, rows, index, spans, listOf(s1, s3))

        val data = tmp.newFolder("data")
        val folder = File(data, "downloads").apply { mkdirs() }
        val mine = File(folder, "s1.webm").apply { writeBytes(webm(120, 99)) }
        DownloadIndex(File(data, "downloads.json")).put(
            DownloadEntry("s1", s1, DownloadState.DONE, file = mine.path, mime = "audio/webm", length = mine.length(), bytes = mine.length(), addedAt = 1),
        )
        assertTrue(BackupKit.restore(zip, data) is PendingRestore.Result.Done)
        // The staged copy was given another name so the existing file was never overwritten.
        assertTrue(File(folder, "s1-phone.webm").isFile)
        assertArrayEquals(webm(120, 99), mine.readBytes())

        val d = downloads(data).also { opened += it }
        assertEquals(mine.path, d.index["s1"]!!.file)
        assertArrayEquals(webm(120, 99), d.fileOf("s1")!!.readBytes())
        assertFalse("the unused imported copy goes", File(folder, "s1-phone.webm").exists())
        assertArrayEquals(phone3, d.fileOf("s3")!!.readBytes())
        assertTrue(File(folder, "s3.m4a").isFile)
    }

    @Test
    fun aRestoreThatFailsAfterMovingDownloadsPutsThemBack() {
        val work = tmp.newFolder("work")
        val s1 = song("s1", "Phone Song One")
        val bytes = webm(300, 4)
        val rows = listOf(Row("s1", "s1", songData(s1), contentLength = bytes.size.toLong()))
        val index = listOf(IndexRow(1, "s1", bytes.size.toLong()))
        val zip = backupZip(work, rows, index, listOf(Triple("1", 0, bytes)), listOf(s1))
        val data = tmp.newFolder("data")
        val oldIndex = File(data, "downloads.json").apply { writeText("[]") }
        try {
            BackupRestore.stage(zip, data)
            PendingRestore.onStep = { if (it == "live") throw java.io.IOException("made-up failure after downloads") }
            assertTrue(PendingRestore.apply(data) is PendingRestore.Result.Failed)
        } finally {
            PendingRestore.onStep = {}
        }
        assertFalse(File(data, "downloads_import.json").exists())
        assertFalse(File(data, "downloads/s1.webm").exists())
        assertEquals("[]", oldIndex.readText())
        assertTrue(downloads(data).also { opened += it }.downloads.value.isEmpty())
    }

    @Test
    fun aBackupWithoutItsDownloadsPartImportsNothing() {
        val work = tmp.newFolder("work")
        val s1 = song("s1", "Phone Song One")
        val bytes = webm(200)
        val rows = listOf(Row("s1", "s1", songData(s1), contentLength = bytes.size.toLong()))
        val index = listOf(IndexRow(1, "s1", bytes.size.toLong()))
        val zip = backupZip(work, rows, index, listOf(Triple("1", 0, bytes)), listOf(s1), parts = "\"SETTINGS\"")
        val data = tmp.newFolder("data")
        assertTrue(BackupKit.restore(zip, data) is PendingRestore.Result.Done)
        assertFalse(File(data, "downloads_import.json").exists())
        assertFalse(File(data, "downloads").exists())
        val d = downloads(data).also { opened += it }
        assertTrue(d.downloads.value.isEmpty())
    }

    @Test
    fun aTamperedDownloadCacheEntryIsRefusedByTheBackupsIntegrityList() {
        val work = tmp.newFolder("work")
        val s1 = song("s1", "Phone Song One")
        val bytes = webm(200)
        val rows = listOf(Row("s1", "s1", songData(s1), contentLength = bytes.size.toLong()))
        val index = listOf(IndexRow(1, "s1", bytes.size.toLong()))
        val zip = backupZip(work, rows, index, listOf(Triple("1", 0, bytes)), listOf(s1), integrity = true)
        val good = tmp.newFolder("good")
        assertTrue(BackupKit.restore(zip, good) is PendingRestore.Result.Done)

        // Change one byte of the cache span but leave the integrity list as it was: refused before staging.
        val entries = BackupKit.entries(zip).mapValues { it.value.toByteArray() }.toMutableMap()
        val spanName = entries.keys.first { it.startsWith("files/downloads/") && it.endsWith(".v3.exo") }
        entries[spanName] = entries.getValue(spanName).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val badZip = zip(File(work, "tampered.zip"), *entries.toList().toTypedArray())
        val bad = tmp.newFolder("bad")
        try {
            BackupRestore.stage(badZip, bad)
            throw AssertionError("staged a tampered cache entry")
        } catch (e: PhoneBackupException) {
            assertEquals("That file isn't a Prism backup", e.message)
        }
        assertFalse(File(bad, BackupRestore.PENDING).exists())
    }

    private val opened = ArrayList<AutoCloseable>()
    @org.junit.After fun closeAll() {
        opened.asReversed().forEach { runCatching { it.close() } }
        scope.cancel()
    }
}
