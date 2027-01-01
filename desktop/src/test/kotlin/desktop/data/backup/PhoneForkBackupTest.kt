package desktop.data.backup

import com.prism.music.data.BackupCrypto
import com.prism.music.data.db.BlendEntity
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.VideoSongEntity
import desktop.data.DesktopDatabase
import desktop.data.DesktopSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The phone's newer backup parts (Scan results, Sing vocal stems, Blends, the library file) restore on the desktop. */
class PhoneForkBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zip(to: File, vararg entries: Pair<String, ByteArray>): File {
        ZipOutputStream(to.outputStream()).use { z ->
            for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
        }
        return to
    }

    private fun manifest(parts: String, scans: Int = 1, dataDownloads: String = "[]") =
        """{"format":2,"app":"com.prism.music","versionCode":80,"versionName":"1.9.2","createdAt":1,"parts":[$parts],"scans":$scans,"dataDownloads":$dataDownloads}""".toByteArray()

    private fun zipDir(zip: File, dir: File, password: String? = null) {
        val out = File(dir, "sealed.zip")
        if (password == null) zip.copyTo(out)
        else BackupCrypto.seal(out.outputStream().buffered(), password.toCharArray()).use { sealed ->
            ZipOutputStream(sealed).use { z ->
                java.util.zip.ZipFile(zip).use { src ->
                    src.entries().asSequence().filter { !it.isDirectory }.forEach { e ->
                        z.putNextEntry(ZipEntry(e.name)); src.getInputStream(e).use { it.copyTo(z) }; z.closeEntry()
                    }
                }
            }
        }
        zip.delete(); out.renameTo(zip)
    }

    @Test
    fun sealedPhoneBackupRestoresWithItsPassword() {
        val work = tmp.newFolder("work")
        val raw = zip(File(work, "phone.zip"),
            "prism-backup.json" to manifest("\"SETTINGS\""),
            "settings.json" to """{"made_up":"s:yes"}""".toByteArray(),
        )
        zipDir(raw, work, password = "correct horse")
        val b = tmp.newFolder("data")
        val password = "correct horse".toCharArray()
        assertTrue(BackupRestore.isEncrypted(raw))
        assertEquals(setOf(BackupPart.SETTINGS), BackupRestore.partsOf(raw, password))
        val r = BackupRestore.stage(raw, b, password = password)
        assertEquals(listOf("SETTINGS"), r.parts)
        assertTrue(PendingRestore.apply(b) is PendingRestore.Result.Done)
        assertEquals("s:yes", runBlocking { DesktopSettings.open(b).forBackup(true, false) }["made_up"])

        // Wrong password refused in plain words; nothing changes.
        val c = tmp.newFolder("other")
        try {
            BackupRestore.stage(raw, c, password = "wrong".toCharArray())
            throw AssertionError("opened with the wrong password")
        } catch (e: PhoneBackupException) {
            assertTrue(e.message!!, "password" in e.message!!.lowercase())
        }
        assertFalse(File(c, BackupRestore.PENDING).exists())
    }

    @Test
    fun scanResultsRestoreAloneAndKeepTheDesktopsHistory() {
        val work = tmp.newFolder("work")
        val db = File(work, "phone.db")
        DesktopDatabase.open(db).use { d ->
            runBlocking {
                d.db.songs().upsert(BackupKit.song("scan-song", "Scan Song"))
                d.lyrics.put(LyricsEntity("scan-song", "LRCLIB", true, "backup scan lyric", 1))
            }
        }
        val zip = zip(File(work, "scans.zip"),
            "prism-backup.json" to manifest("\"SCANS\""),
            "databases/prism.db" to db.readBytes(),
            "shared_prefs/song_loudness.xml" to "<map><float name=\"scan-song\" value=\"-9.5\" /></map>".toByteArray(),
            "shared_prefs/song_loudness_version.xml" to "<map><int name=\"scan-song\" value=\"2\" /></map>".toByteArray(),
            "files/scan_files.json" to """{"files":[]}""".toByteArray(),
        )
        val b = tmp.newFolder("data")
        DesktopDatabase.open(File(b, "prism.db")).use { live ->
            runBlocking {
                live.db.songs().upsert(BackupKit.song("mine", "My Song"))
                live.db.plays().insert(PlayEventEntity(songId = "mine", timestamp = 5, playedMs = 10_000))
                live.lyrics.put(LyricsEntity("mine", "LRCLIB", true, "my lyric", 1))
            }
        }
        val r = BackupKit.restore(zip, b) as PendingRestore.Result.Done
        assertEquals(setOf(BackupPart.SCANS), r.staged.partSet)
        DesktopDatabase.open(File(b, "prism.db")).use { d ->
            runBlocking {
                assertEquals(1, d.db.desktopLibrary().playCount())
                // Scan results replace the desktop's own, while its listening history stays.
                assertEquals("backup scan lyric", d.lyrics.get("scan-song", "LRCLIB")?.content)
                assertEquals(null, d.lyrics.get("mine", "LRCLIB")?.content)
            }
        }
        assertEquals("-9.5", DesktopBackup.readPrefs(File(b, "prefs/song_loudness.json"))?.get("scan-song"))
        // The phone's media index is kept for the phone under phone/ (never restored into live desktop data).
        assertEquals("""{"files":[]}""", File(b, "phone/files/scan_files.json").readText())
        assertFalse(File(b, "files/scan_files.json").exists())
        assertTrue(File(b, "loudness.properties").readText().contains("m.scan-song=-9.5"))
    }

    private fun sha(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun aPhoneBackupsIntegrityListIsChecked() {
        val work = tmp.newFolder("integrity")
        val m = """{"format":2,"app":"com.prism.music","parts":["SETTINGS"],"integrity":1,"scans":1}""".toByteArray()
        val settings = """{"made_up":"s:yes"}""".toByteArray()
        val integrity = """{"version":1,"entries":{"settings.json":"${sha(settings)}"},"manifest":"${sha(m)}"}""".toByteArray()
        val zip = zip(File(work, "signed.zip"),
            "prism-backup.json" to m,
            "settings.json" to settings,
            "prism-integrity.json" to integrity,
        )
        val b = tmp.newFolder("ok")
        assertTrue(BackupKit.restore(zip, b) is PendingRestore.Result.Done)
        // A changed byte is refused before anything is written.
        val tampered = zip(File(work, "bad.zip"),
            "prism-backup.json" to m,
            "settings.json" to """{"made_up":"s:no"}""".toByteArray(),
            "prism-integrity.json" to integrity,
        )
        val c = tmp.newFolder("bad")
        try {
            BackupRestore.stage(tampered, c)
            throw AssertionError("staged a tampered backup")
        } catch (e: PhoneBackupException) {
            assertEquals("That file isn't a Prism backup", e.message)
        }
        assertFalse(File(c, BackupRestore.PENDING).exists())
    }

    @Test
    fun newerPhonePartsAndFilesLandWhereTheDesktopKeepsThem() {
        val work = tmp.newFolder("work")
        val blends = """{"rows":[{"friendWho":"w","friendName":"Friend","friendCode":"c","myCode":"m","createdAt":1,"updatedAt":2}]}"""
        val videos = """[{"videoId":"vid1","songId":"s1","songJson":null,"checkedAt":3}]"""
        val zip = zip(File(work, "all.zip"),
            "prism-backup.json" to manifest(
                "\"SETTINGS\",\"LIBRARY\",\"HISTORY\",\"VOCAL_STEMS\"",
                dataDownloads = """["ja-ipadic","sing-spleeter","enhance:htdemucs-fp16weights"]""",
            ),
            "settings.json" to """{"made_up":"s:yes"}""".toByteArray(),
            "files/library/prism.json" to """{"playlists":[{"id":"PL1","title":"Mine"}]}""".toByteArray(),
            "files/library/blends.json" to blends.toByteArray(),
            "files/library/video_songs.json" to videos.toByteArray(),
            "files/stems/song1.json" to """{"rate":48000,"totalFrames":10,"complete":true}""".toByteArray(),
            "files/stems/song1.pcm" to byteArrayOf(1, 2, 3, 4),
            "files/waves/song1.wav1" to ByteArray(100) { 1 },
            "files/user_lyrics/synced.json" to """{"lyrics":[]}""".toByteArray(),
            "files/rewind/2025.json" to """{"year":2025}""".toByteArray(),
            "files/looks/my-one.json" to """{"id":"my-one"}""".toByteArray(),
            "files/fonts/app.ttf" to byteArrayOf(9, 9),
            "files/backdrops/bg.jpg" to byteArrayOf(8, 8),
            "files/offline/library.json" to """{"playlists":[]}""".toByteArray(),
            "files/covers/photo-1.jpg" to byteArrayOf(7, 7),
            "shared_prefs/playlist_covers.xml" to "<map><string name=\"song:s1\">file:///data/user/0/com.prism.music/files/covers/photo-1.jpg</string></map>".toByteArray(),
        )
        val b = tmp.newFolder("data")
        DesktopDatabase.open(File(b, "prism.db")).use { live ->
            runBlocking { live.db.songs().upsert(BackupKit.song("s1", "Song")) }
        }
        assertTrue(BackupKit.restore(zip, b) is PendingRestore.Result.Done)
        assertTrue(File(b, "sing/stems/song1.json").isFile)
        assertTrue(File(b, "sing/stems/song1.pcm").isFile)
        assertTrue(File(b, "library/prism.json").readText().contains("PL1"))
        assertTrue(File(b, "waves/song1.wav1").isFile)
        assertTrue(File(b, "user_lyrics/synced.json").isFile)
        assertTrue(File(b, "rewind/2025.json").isFile)
        assertTrue(File(b, "looks/my-one.json").isFile)
        assertTrue(File(b, "fonts/app.ttf").isFile)
        assertTrue(File(b, "backdrops/bg.jpg").isFile)
        assertTrue(File(b, "offline/library.json").isFile)
        assertEquals(mapOf("song:s1" to "own:photo-1.jpg"), DesktopBackup.readPrefs(File(b, "covers/covers.json")))
        assertTrue(File(b, "covers/photo-1.jpg").isFile)
        DesktopDatabase.open(File(b, "prism.db")).use { d ->
            runBlocking {
                assertEquals("Friend", d.db.blends().get("w")?.friendName)
                assertEquals("s1", d.db.backup().videoSongs().firstOrNull { it.videoId == "vid1" }?.songId)
            }
        }
        // Phone-only model download prompts are excluded: nothing is left asking for them.
        assertFalse(File(b, "restore_data_downloads.json").exists())
        assertFalse(File(b, "restore_downloads.json").exists())
    }
}
