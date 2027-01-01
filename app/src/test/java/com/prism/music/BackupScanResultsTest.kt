package com.prism.music

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.Room
import com.prism.music.data.Backup
import com.prism.music.data.BackupPart
import com.prism.music.data.BackupScans
import com.prism.music.data.ScanFilesCheck
import com.prism.music.data.db.PrismDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipInputStream

/**
 * 1.4.2: Scan results is a backup part of its own. A backup of it alone holds no listening history (its database copy
 * has only the scans' rows), one of History alone holds no scan results, and restoring either keeps this phone's other
 * part. The phone's own music files' results are dropped after a restore unless the same files are there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BackupScanResultsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val data = files.parentFile!!

    private fun container(): AppContainer = AppContainer(app)
    private fun close(c: AppContainer) = lazyOf(c).closeAfterTest()
    private fun read(path: String) = File(data, path).takeIf { it.exists() }?.readText()

    private fun prefs(name: String, key: String, value: Float) = File(data, "shared_prefs/$name.xml").apply {
        parentFile?.mkdirs()
        writeText("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <float name=\"$key\" value=\"$value\" />\n</map>\n")
    }

    /** One play and one song's saved lyrics, as [who] has them. */
    private fun fill(c: AppContainer, who: String, plays: Int) {
        val db = c.db.openHelper.writableDatabase
        db.execSQL("DELETE FROM play_events")
        db.execSQL("DELETE FROM lyrics")
        repeat(plays) { i -> db.execSQL("INSERT INTO play_events (songId, timestamp, playedMs, excluded) VALUES ('song-a', ${1_000 + i}, 100000, 0)") }
        db.execSQL("INSERT INTO lyrics (songId, source, synced, content, fetchedAt) VALUES ('song-a', 'lrclib', 1, '$who lyrics', 1)")
        db.query("PRAGMA wal_checkpoint(FULL)").close()
    }

    private fun room() = Room.databaseBuilder(app, PrismDatabase::class.java, "prism.db")
        .addMigrations(*PrismDatabase.MIGRATIONS).allowMainThreadQueries().build()

    private fun lyricsAndPlays(): Pair<String?, Int> {
        val db = room()
        try {
            val r = db.openHelper.readableDatabase
            val lyrics = r.query("SELECT content FROM lyrics WHERE songId = 'song-a'").use { if (it.moveToFirst()) it.getString(0) else null }
            val plays = r.query("SELECT COUNT(*) FROM play_events").use { it.moveToFirst(); it.getInt(0) }
            return lyrics to plays
        } finally {
            db.close()
        }
    }

    /** The database a backup carries, opened on its own: what someone given the file could read. */
    private fun backedUpDb(file: File): SQLiteDatabase {
        val out = File(app.cacheDir, "in-backup.db").apply { delete() }
        ZipInputStream(file.inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.name == "databases/prism.db") { out.outputStream().use { zip.copyTo(it) }; break }
            }
        }
        assertTrue("the backup carries a database", out.isFile)
        return SQLiteDatabase.openDatabase(out.path, null, SQLiteDatabase.OPEN_READONLY)
    }

    private fun count(db: SQLiteDatabase, table: String) = db.rawQuery("SELECT COUNT(*) FROM $table", null).use { it.moveToFirst(); it.getInt(0) }

    private fun analysisRows(): Pair<Int?, Int?> {
        val db = room()
        try {
            val r = db.openHelper.readableDatabase
            val vote = r.query("SELECT vote FROM sleep_votes WHERE songId = 'song-a'").use { if (it.moveToFirst()) it.getInt(0) else null }
            val queued = r.query("SELECT queued FROM song_signals WHERE songId = 'song-a'").use { if (it.moveToFirst()) it.getInt(0) else null }
            return vote to queued
        } finally {
            db.close()
        }
    }

    @Test fun scanResultsAloneCarryNoHistoryAndKeepThisPhones() = runBlocking {
        assertTrue("sleep_votes is a scan table", "sleep_votes" in BackupScans.MAIN_TABLES)
        assertTrue("song_signals is a scan table", "song_signals" in BackupScans.MAIN_TABLES)
        assertTrue("video_songs stays a scan table", "video_songs" in BackupScans.MAIN_TABLES)
        val c = container()
        fill(c, who = "backup", plays = 3)
        val srcDb = c.db.openHelper.writableDatabase
        srcDb.execSQL("INSERT OR REPLACE INTO sleep_votes (songId, vote, at) VALUES ('song-a', 1, 5)")
        srcDb.execSQL("INSERT OR REPLACE INTO song_signals (songId, queued, sleepSkips, sleepFinishes, updatedAt) VALUES ('song-a', 3, 0, 0, 5)")
        srcDb.execSQL("INSERT OR REPLACE INTO vocab_bookmarks (id, lemma, surface, reading, meaning, partOfSpeech, contextLine, songId, songTitle, songArtist, mastery, reviewCount, nextReviewAt, createdAt) VALUES ('vb','lemma','surface','reading','meaning','noun','line','s','t','a',0,0,0,1)")
        srcDb.execSQL("INSERT OR REPLACE INTO canvas_clips (songId, videoId, why, videoType, height, itag, startMs, endMs, cropX, barLeft, barTop, barRight, barBottom, windows, refined, picked, rejectedVideos, checkedAt, crops) VALUES ('s','v','','',1080,137,1000,5000,0.5,0,0,0,0,'',1,1,'',1,'')")
        prefs("song_loudness", "song-a", -9f)
        prefs("icon_style", "x", 1f)
        val file = File(app.cacheDir, "scans.zip").apply { delete() }
        c.backup.export(Uri.fromFile(file), setOf(BackupPart.SCANS))
        assertEquals(setOf(BackupPart.SCANS), c.backup.partsOf(Uri.fromFile(file)))
        close(c)

        backedUpDb(file).use { db ->
            assertEquals("no listening history in a Scan results backup", 0, count(db, "play_events"))
            assertEquals("its scan results are", 1, count(db, "lyrics"))
            assertEquals("sleep votes are scan results", 1, count(db, "sleep_votes"))
            assertEquals("listening signals are scan results", 1, count(db, "song_signals"))
            assertEquals("vocabulary bookmarks belong to Library, not Scans", 0, count(db, "vocab_bookmarks"))
            assertEquals("Canvas picks belong to Library, not Scans", 0, count(db, "canvas_clips"))
        }
        val names = ZipInputStream(file.inputStream()).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertTrue("the loudness figures go with it", "shared_prefs/song_loudness.xml" in names)
        assertFalse("settings don't", "shared_prefs/icon_style.xml" in names)
        assertTrue("with the list of the phone's own files", Backup.SCAN_FILES_ENTRY in names)

        // The phone moves on: its own history and lyrics, and another loudness figure.
        container().let { c2 ->
            fill(c2, who = "phone", plays = 5)
            val db = c2.db.openHelper.writableDatabase
            db.execSQL("INSERT OR REPLACE INTO sleep_votes (songId, vote, at) VALUES ('song-a', -1, 9)")
            db.execSQL("INSERT OR REPLACE INTO song_signals (songId, queued, sleepSkips, sleepFinishes, updatedAt) VALUES ('song-a', 7, 0, 0, 9)")
            close(c2)
        }
        prefs("song_loudness", "song-a", -5f)
        container().let { c3 -> c3.backup.stage(Uri.fromFile(file)); close(c3) }
        Backup.applyPending(app)

        val (lyrics, plays) = lyricsAndPlays()
        assertEquals("the backup's scan results came back", "backup lyrics", lyrics)
        assertEquals("this phone's history stayed", 5, plays)
        assertEquals("the backup's sleep vote came with Scan results", 1 to 3, analysisRows())
        assertTrue("the backup's loudness figure", read("shared_prefs/song_loudness.xml")!!.contains("-9.0"))
        assertTrue("the list of files waits to be checked", File(files, ScanFilesCheck.FILE).isFile)
    }

    @Test fun historyAloneCarriesNoScanResultsAndKeepsThisPhones() = runBlocking {
        val c = container()
        fill(c, who = "backup", plays = 3)
        val srcDb = c.db.openHelper.writableDatabase
        srcDb.execSQL("INSERT OR REPLACE INTO sleep_votes (songId, vote, at) VALUES ('song-a', 1, 5)")
        srcDb.execSQL("INSERT OR REPLACE INTO song_signals (songId, queued, sleepSkips, sleepFinishes, updatedAt) VALUES ('song-a', 3, 0, 0, 5)")
        prefs("song_loudness", "song-a", -9f)
        val file = File(app.cacheDir, "history.zip").apply { delete() }
        c.backup.export(Uri.fromFile(file), setOf(BackupPart.HISTORY))
        close(c)

        backedUpDb(file).use { db ->
            assertEquals("the history is there", 3, count(db, "play_events"))
            assertEquals("no scan results in a History backup", 0, count(db, "lyrics"))
            assertEquals("no sleep votes in a History backup", 0, count(db, "sleep_votes"))
            assertEquals("no listening signals in a History backup", 0, count(db, "song_signals"))
        }
        val names = ZipInputStream(file.inputStream()).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertFalse("nor the loudness figures", "shared_prefs/song_loudness.xml" in names)

        container().let { c2 ->
            fill(c2, who = "phone", plays = 5)
            val db = c2.db.openHelper.writableDatabase
            db.execSQL("INSERT OR REPLACE INTO sleep_votes (songId, vote, at) VALUES ('song-a', -1, 9)")
            db.execSQL("INSERT OR REPLACE INTO song_signals (songId, queued, sleepSkips, sleepFinishes, updatedAt) VALUES ('song-a', 7, 0, 0, 9)")
            close(c2)
        }
        prefs("song_loudness", "song-a", -5f)
        container().let { c3 -> c3.backup.stage(Uri.fromFile(file)); close(c3) }
        Backup.applyPending(app)

        val (lyrics, plays) = lyricsAndPlays()
        assertEquals("this phone's scan results stayed", "phone lyrics", lyrics)
        assertEquals("the backup's history came back", 3, plays)
        assertEquals("this phone's sleep vote and signals stayed", -1 to 7, analysisRows())
        assertTrue("this phone's loudness figure", read("shared_prefs/song_loudness.xml")!!.contains("-5.0"))
    }

    @Test fun bothTogetherRestoreTheWholeDatabase() = runBlocking {
        val c = container()
        fill(c, who = "backup", plays = 3)
        val file = File(app.cacheDir, "both.zip").apply { delete() }
        c.backup.export(Uri.fromFile(file), setOf(BackupPart.HISTORY, BackupPart.SCANS))
        close(c)
        container().let { c2 -> fill(c2, who = "phone", plays = 5); close(c2) }
        container().let { c3 -> c3.backup.stage(Uri.fromFile(file)); close(c3) }
        Backup.applyPending(app)
        assertEquals("backup lyrics" to 3, lyricsAndPlays())
    }

    /** Results of the phone's own files are kept only for the files known to be the same; YouTube's ids are untouched. */
    @Test fun ownFilesResultsAreDroppedUnlessTheSameFile() = runBlocking {
        val c = container()
        val db = c.db.openHelper.writableDatabase
        for (id in listOf("local:1", "local:2", "yt-song")) {
            db.execSQL("INSERT INTO lyrics (songId, source, synced, content, fetchedAt) VALUES ('$id', 'lrclib', 1, 'words', 1)")
            db.execSQL("INSERT INTO romanized (`key`, content, fetchedAt) VALUES ('$id|1|x', 'r', 1)")
            db.execSQL("INSERT INTO sleep_votes (songId, vote, at) VALUES ('$id', 1, 1)")
            db.execSQL("INSERT INTO song_signals (songId, queued, sleepSkips, sleepFinishes, updatedAt) VALUES ('$id', 2, 0, 0, 1)")
            db.execSQL("INSERT INTO video_songs (videoId, songId, songJson, checkedAt) VALUES ('v-$id', '$id', NULL, 1)")
        }
        app.getSharedPreferences("song_loudness", android.content.Context.MODE_PRIVATE).edit()
            .putFloat("local:1", -8f).putFloat("local:2", -7f).putFloat("yt-song", -6f).commit()
        ScanFilesCheck.drop(c, keep = setOf("local:1"))
        val left = db.query("SELECT songId FROM lyrics ORDER BY songId").use { r -> buildList { while (r.moveToNext()) add(r.getString(0)) } }
        assertEquals(listOf("local:1", "yt-song"), left)
        val readings = db.query("SELECT `key` FROM romanized ORDER BY `key`").use { r -> buildList { while (r.moveToNext()) add(r.getString(0)) } }
        assertEquals(listOf("local:1|1|x", "yt-song|1|x"), readings)
        val votes = db.query("SELECT songId FROM sleep_votes ORDER BY songId").use { r -> buildList { while (r.moveToNext()) add(r.getString(0)) } }
        assertEquals(listOf("local:1", "yt-song"), votes)
        val signals = db.query("SELECT songId FROM song_signals ORDER BY songId").use { r -> buildList { while (r.moveToNext()) add(r.getString(0)) } }
        assertEquals(listOf("local:1", "yt-song"), signals)
        val videos = db.query("SELECT videoId FROM video_songs ORDER BY videoId").use { r -> buildList { while (r.moveToNext()) add(r.getString(0)) } }
        assertEquals(listOf("v-local:1", "v-yt-song"), videos)
        val loud = app.getSharedPreferences("song_loudness", android.content.Context.MODE_PRIVATE).all.keys
        assertEquals(setOf("local:1", "yt-song"), loud)
        close(c)
    }

    @Test fun scanPreferencesAreTheirOwnPartNowAndTheirOldOneInOlderBackups() {
        assertEquals(BackupPart.SCANS, Backup.prefsPart("song_loudness"))
        assertEquals(BackupPart.SCANS, Backup.prefsPart("video_list_songs"))
        assertEquals(BackupPart.SCANS, Backup.prefsPart("download_lyrics"))
        assertEquals(BackupPart.HISTORY, Backup.prefsPart("song_loudness", split = false))
        assertEquals(BackupPart.SETTINGS, Backup.prefsPart("video_list_songs", split = false))
        assertEquals(BackupPart.SETTINGS, Backup.prefsPart("mix_skipped", split = false))
        assertEquals(BackupPart.DOWNLOADS, Backup.prefsPart("download_lyrics", split = false))
        assertEquals("the others are as they were", BackupPart.HISTORY, Backup.prefsPart("lyric_offsets", split = false))
    }

    @After fun after() {
        File(files, "restore_pending").deleteRecursively()
        File(files, "restore_settings.json").delete()
        File(files, ScanFilesCheck.FILE).delete()
        File(data, "restore_old").deleteRecursively()
        File(data, "restore_journal.json").delete()
        File(data, "restore_applied").delete()
        app.deleteDatabase("prism.db")
    }
}
