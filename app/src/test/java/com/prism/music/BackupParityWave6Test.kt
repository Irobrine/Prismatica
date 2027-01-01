package com.prism.music

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room.Room
import com.prism.music.data.Backup
import com.prism.music.data.BackupPart
import com.prism.music.data.BackupScans
import com.prism.music.data.db.CanvasClipEntity
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.innertube.InnerTube
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Wave 6 backup parity (phone side): vocabulary bookmarks and Canvas picks travel with Library as JSON entries,
 * History-only restores keep this phone's rows, database merge failures are surfaced, and single-part corrupt sources
 * are refused before merge.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BackupParityWave6Test {
    private val app = RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val data = files.parentFile!!

    private fun container(): AppContainer = AppContainer(app)
    private fun close(c: AppContainer) = lazyOf(c).closeAfterTest()
    private fun read(path: String) = File(data, path).takeIf { it.exists() }?.readText()

    private fun bookmark(id: String, lemma: String, at: Long) = VocabBookmarkEntity(
        id = id, lemma = lemma, surface = lemma, reading = "$lemma-reading", meaning = "meaning of $lemma",
        partOfSpeech = "noun", jlpt = "N5", pitchAccent = "[0] flat", contextLine = "line for $lemma",
        songId = "song-$id", songTitle = "Song $id", songArtist = "Artist", mastery = 2, reviewCount = 5,
        nextReviewAt = 1234L, createdAt = at,
    )

    private fun clip(songId: String, videoId: String) = CanvasClipEntity(
        songId = songId, videoId = videoId, why = "", videoType = "OMV", height = 1080, itag = 137,
        startMs = 1_000L, endMs = 5_000L, cropX = 0.5f, barLeft = 0f, barTop = 0f, barRight = 0f, barBottom = 0f,
        windows = "15000,30000", refined = true, picked = true, rejectedVideos = "bad-video", prefer = "video",
        checkedAt = 55L, crops = "1000:0.5,4000:0.5",
    )

    @Test fun libraryExportCarriesVocabAndCanvasAndRestoreReadsThemBack() = runBlocking {
        val bookmark = bookmark("食べる|たべる", "食べる", 10L)
        val clip = clip("song-a", "video-a")
        val file = File(app.cacheDir, "library-wave6.zip").apply { delete() }
        container().let { c ->
            c.db.vocabBookmarks().put(bookmark)
            c.db.canvasClips().put(clip)
            c.backup.export(Uri.fromFile(file), setOf(BackupPart.LIBRARY))
            close(c)
        }
        val names = mutableListOf<String>()
        var vocabJson: String? = null
        var canvasJson: String? = null
        ZipInputStream(file.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                names += e.name
                if (e.name == Backup.VOCAB_BOOKMARKS_ENTRY) vocabJson = z.readBytes().decodeToString()
                if (e.name == Backup.CANVAS_CLIPS_ENTRY) canvasJson = z.readBytes().decodeToString()
            }
        }
        assertTrue("vocabulary bookmarks travel with the library", Backup.VOCAB_BOOKMARKS_ENTRY in names)
        assertTrue("Canvas picks travel with the library", Backup.CANVAS_CLIPS_ENTRY in names)
        assertEquals(
            listOf(bookmark),
            InnerTube.json.decodeFromString(ListSerializer(VocabBookmarkEntity.serializer()), vocabJson!!),
        )
        assertEquals(
            listOf(clip),
            InnerTube.json.decodeFromString(ListSerializer(CanvasClipEntity.serializer()), canvasJson!!),
        )

        // The destination phone has its own (different) rows.
        container().let { c ->
            c.db.vocabBookmarks().put(bookmark("old|old", "old", 1L))
            c.db.canvasClips().put(clip("old-song", "old-video"))
            close(c)
        }
        container().let { c ->
            c.backup.stage(Uri.fromFile(file))
            close(c)
        }
        Backup.applyPending(app)
        val waitingVocab = File(files, "library/vocab_bookmarks.json")
        val waitingCanvas = File(files, "library/canvas_clips.json")
        assertTrue("the restored bookmarks wait for the next start", waitingVocab.isFile)
        assertTrue("the restored Canvas picks wait for the next start", waitingCanvas.isFile)

        val db = Room.databaseBuilder(app, PrismDatabase::class.java, "prism.db").allowMainThreadQueries().build()
        try {
            Backup.readPendingVocabBookmarks(db, files)
            Backup.readPendingCanvasClips(db, files)
            assertEquals("the backup's bookmarks replace this phone's", listOf(bookmark), db.vocabBookmarks().all())
            assertEquals("the backup's Canvas picks replace this phone's", listOf(clip), db.canvasClips().all())
            // Reading again without the pending files is a no-op (idempotent).
            Backup.readPendingVocabBookmarks(db, files)
            Backup.readPendingCanvasClips(db, files)
            assertEquals(listOf(bookmark), db.vocabBookmarks().all())
            assertEquals(listOf(clip), db.canvasClips().all())
        } finally {
            db.close()
        }
        assertFalse("read in once", waitingVocab.exists())
        assertFalse("read in once", waitingCanvas.exists())
    }

    /**
     * Vocabulary bookmarks and Canvas picks live in prism.db but belong to Library: restoring only History replaces the
     * database, so this phone's rows are carried through as pending JSON and read back into the restored database.
     */
    @Test fun historyOnlyRestoreKeepsThisPhonesVocabAndCanvasPicks() = runBlocking {
        val backupBookmark = bookmark("backup|bu", "backup", 20L)
        val backupClip = clip("backup-song", "backup-video")
        val file = File(app.cacheDir, "history-wave6.zip").apply { delete() }
        container().let { c ->
            c.db.vocabBookmarks().put(backupBookmark)
            c.db.canvasClips().put(backupClip)
            c.db.openHelper.writableDatabase.execSQL(
                "INSERT OR REPLACE INTO play_events (songId, timestamp, playedMs, excluded) VALUES ('song-a', 1000, 100000, 0)",
            )
            c.backup.export(Uri.fromFile(file), setOf(BackupPart.HISTORY))
            close(c)
        }
        val phoneBookmark = bookmark("phone|ph", "phone", 30L)
        val phoneClip = clip("phone-song", "phone-video")
        container().let { c ->
            c.db.vocabBookmarks().clearAll()
            c.db.canvasClips().clearAll()
            c.db.vocabBookmarks().put(phoneBookmark)
            c.db.canvasClips().put(phoneClip)
            close(c)
        }
        container().let { c ->
            c.backup.stage(Uri.fromFile(file))
            close(c)
        }
        Backup.applyPending(app)

        val vocabFile = File(files, "library/vocab_bookmarks.json")
        val canvasFile = File(files, "library/canvas_clips.json")
        assertTrue("this phone's bookmarks wait for the restored database", vocabFile.isFile)
        assertTrue("this phone's Canvas picks wait for the restored database", canvasFile.isFile)
        val keptVocab = InnerTube.json.decodeFromString(ListSerializer(VocabBookmarkEntity.serializer()), vocabFile.readText())
        val keptCanvas = InnerTube.json.decodeFromString(ListSerializer(CanvasClipEntity.serializer()), canvasFile.readText())
        assertEquals(listOf(phoneBookmark), keptVocab)
        assertEquals(listOf(phoneClip), keptCanvas)

        val db = Room.databaseBuilder(app, PrismDatabase::class.java, "prism.db").allowMainThreadQueries().build()
        try {
            Backup.readPendingVocabBookmarks(db, files)
            Backup.readPendingCanvasClips(db, files)
            assertEquals(listOf(phoneBookmark), db.vocabBookmarks().all())
            assertEquals(listOf(phoneClip), db.canvasClips().all())
            assertEquals("the backup's listening history came back", 1, db.plays().count(0, Long.MAX_VALUE))
        } finally {
            db.close()
        }
        assertFalse(vocabFile.exists())
        assertFalse(canvasFile.exists())
    }

    /** Restoring only Scan results leaves Library's rows (vocab, Canvas) this phone's own. */
    @Test fun scansOnlyRestoreKeepsThisPhonesVocabAndCanvasPicks() = runBlocking {
        val backupBookmark = bookmark("backup|bu", "backup", 20L)
        val phoneBookmark = bookmark("phone|ph", "phone", 30L)
        val phoneClip = clip("phone-song", "phone-video")
        val file = File(app.cacheDir, "scans-wave6.zip").apply { delete() }
        container().let { c ->
            c.db.vocabBookmarks().put(backupBookmark)
            c.db.openHelper.writableDatabase.execSQL(
                "INSERT OR REPLACE INTO sleep_votes (songId, vote, at) VALUES ('song-a', 1, 5)",
            )
            c.backup.export(Uri.fromFile(file), setOf(BackupPart.SCANS))
            close(c)
        }
        container().let { c ->
            c.db.vocabBookmarks().clearAll()
            c.db.vocabBookmarks().put(phoneBookmark)
            c.db.canvasClips().put(phoneClip)
            c.db.openHelper.writableDatabase.execSQL(
                "INSERT OR REPLACE INTO sleep_votes (songId, vote, at) VALUES ('song-a', -1, 9)",
            )
            close(c)
        }
        container().let { c ->
            c.backup.stage(Uri.fromFile(file))
            close(c)
        }
        Backup.applyPending(app)
        val db = Room.databaseBuilder(app, PrismDatabase::class.java, "prism.db").allowMainThreadQueries().build()
        try {
            assertEquals("the backup's sleep vote came with Scan results", 1, db.analysis().vote("song-a"))
            assertEquals("this phone's bookmarks stay with Library", listOf(phoneBookmark), db.vocabBookmarks().all())
            assertEquals("this phone's Canvas picks stay with Library", listOf(phoneClip), db.canvasClips().all())
        } finally {
            db.close()
        }
    }

    /** A merge that can't copy a table is thrown for a restore rather than logged and silently dropped. */
    @Test fun copyRowsStrictSurfacesFailures() {
        val dir = File(app.cacheDir, "copyrows-wave6").apply { deleteRecursively(); mkdirs() }
        val into = File(dir, "into.db")
        val from = File(dir, "from.db")
        SQLiteDatabase.openOrCreateDatabase(into, null).use { d ->
            d.execSQL("CREATE TABLE t (id TEXT PRIMARY KEY, n INTEGER CHECK(n > 0))")
            d.execSQL("INSERT INTO t (id, n) VALUES ('keep', 1)")
        }
        SQLiteDatabase.openOrCreateDatabase(from, null).use { d ->
            d.execSQL("CREATE TABLE t (id TEXT PRIMARY KEY, n INTEGER)")
            d.execSQL("INSERT INTO t (id, n) VALUES ('bad', -1)")
        }
        val failed = runCatching { BackupScans.copyRows(into, from, listOf("t"), strict = true) }
        assertTrue("strict merge surfaces the table failure: $failed", failed.isFailure)
        // Old behavior stays available where needed: the failure is logged and the table's rows stay whole.
        BackupScans.copyRows(into, from, listOf("t"), strict = false)
        SQLiteDatabase.openDatabase(into.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
            d.rawQuery("SELECT id, n FROM t", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("keep", c.getString(0))
                assertEquals(1, c.getInt(1))
                assertFalse("the bad row wasn't half-copied", c.moveToNext())
            }
        }
        dir.deleteRecursively()
    }

    /** A damaged database in a split single-part backup is refused before it is merged with this phone's rows. */
    @Test fun splitSinglePartCorruptDatabaseIsRefusedBeforeMerge() {
        val staging = File(files, "restore_pending").apply { deleteRecursively(); mkdirs() }
        File(data, "databases").mkdirs()
        File(data, "databases/prism.db").writeText("phone history")
        val stagedDb = File(staging, "databases/prism.db").apply { parentFile?.mkdirs() }
        stagedDb.writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(512) { 0x5A })
        File(staging, "prism-backup.json").writeText(
            """{"format":2,"app":"${app.packageName}","parts":["HISTORY"],"scans":1}""",
        )
        Backup.applyPending(app)
        assertFalse("the damaged source is refused and staging dropped", staging.exists())
        assertEquals("this phone's database stays as it was", "phone history", read("databases/prism.db"))
        assertNotNull(read("databases/prism.db"))
    }

    @After fun after() {
        File(files, "restore_pending").deleteRecursively()
        File(files, "restore_settings.json").delete()
        File(files, "restore_downloads.json").delete()
        File(files, "library/vocab_bookmarks.json").delete()
        File(files, "library/canvas_clips.json").delete()
        File(files, "library/tags.json").delete()
        File(files, "library/transitions.json").delete()
        File(files, "library/blends.json").delete()
        File(files, "library/video_songs.json").delete()
        File(data, "restore_old").deleteRecursively()
        File(data, "restore_journal.json").delete()
        File(data, "restore_applied").delete()
        app.deleteDatabase("prism.db")
    }
}
