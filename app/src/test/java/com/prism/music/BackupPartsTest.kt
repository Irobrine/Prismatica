package com.prism.music

import com.prism.music.data.Backup
import com.prism.music.data.BackupPart
import com.prism.music.data.db.VideoSongEntity
import com.prism.music.data.writeVideoSongsJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Q10 (#149): a restore replaces only the parts the backup holds; a backup from before 1.7.8 still replaces all. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class BackupPartsTest {
    private val app = org.robolectric.RuntimeEnvironment.getApplication()
    private val files = app.filesDir
    private val data = files.parentFile!!

    private fun write(path: String, text: String) = File(data, path).apply { parentFile?.mkdirs(); writeText(text) }
    private fun read(path: String) = File(data, path).takeIf { it.exists() }?.readText()

    private fun phone() {
        write("shared_prefs/icon_style.xml", "old settings")
        write("shared_prefs/search.xml", "old searches")
        write("files/library/prism.json", "old library")
        write("files/looks/my-a.json", "old look")
        write("databases/prism.db", "old history")
        write("files/downloads/blob", "audio")
    }

    private fun stage(manifest: String, vararg files: Pair<String, String>) {
        write("files/restore_pending/prism-backup.json", manifest)
        files.forEach { (p, t) -> write("files/restore_pending/$p", t) }
    }

    @Test fun onlyTheBackupsPartsAreReplaced() {
        phone()
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["SETTINGS"]}""",
            "shared_prefs/icon_style.xml" to "new settings",
            "files/looks/my-b.json" to "new look",
            "settings.json" to """{"theme_mode":"s:DARK"}""",
        )
        Backup.applyPending(app)
        assertEquals("new settings", read("shared_prefs/icon_style.xml"))
        assertEquals("new look", read("files/looks/my-b.json"))
        // Settings' own files go (the backup's replace them), everything else stays as it was.
        assertFalse(File(data, "files/looks/my-a.json").exists())
        assertEquals("old searches", read("shared_prefs/search.xml"))
        assertEquals("old library", read("files/library/prism.json"))
        assertEquals("old history", read("databases/prism.db"))
        assertEquals("audio", read("files/downloads/blob"))
        // The settings' values wait for the store to open.
        assertTrue(read("files/restore_settings.json")!!.contains("theme_mode"))
        assertFalse(File(files, "restore_pending").exists())
    }

    /** Phone/desktop sync: its store never goes in a backup, and a restore starts it afresh (a new sync identity). */
    @Test fun syncIsLeftOutAndARestoreStartsItAfresh() {
        phone()
        assertNull("files/sync isn't backed up", Backup.filePart(Backup.SYNC_DIR))
        write("files/sync/snapshot.json", "this phone's sync identity")
        write("files/sync/met-devices", "made-up-device\tpc\t1")
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["LIBRARY"]}""",
            "files/library/prism.json" to """{"playlists":[]}""",
            // An older backup that held it anyway: never put back.
            "files/sync/snapshot.json" to "another phone's sync identity",
        )
        Backup.applyPending(app)
        assertFalse(File(files, "sync").exists())
        assertEquals("old history", read("databases/prism.db"))
    }

    /**
     * 1.8.3's library: smart playlists live in the library file, the Songs view's playlists ("Songs from") in
     * library_order: both come back with Library. Traits (tempo, key, energy) and romanized titles are in the database:
     * they stay with History.
     */
    @Test fun the183LibraryComesBackWithLibrary() {
        phone()
        write("shared_prefs/library_order.xml", "old songs-from")
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["LIBRARY"]}""",
            "files/library/prism.json" to """{"playlists":[{"id":"smart-1","smart":{"rules":[]}}]}""",
            "shared_prefs/library_order.xml" to "new songs-from",
        )
        Backup.applyPending(app)
        assertTrue("smart playlists", read("files/library/prism.json")!!.contains("smart-1"))
        assertEquals("the Songs view's playlists", "new songs-from", read("shared_prefs/library_order.xml"))
        assertEquals("traits stay with the history", "old history", read("databases/prism.db"))
        assertEquals("old settings", read("shared_prefs/icon_style.xml"))
    }

    @Test fun anOldBackupReplacesEverythingButDownloads() {
        phone()
        write("datastore/prism_settings.preferences_pb", "old store")
        stage(
            """{"format":1,"app":"${app.packageName}","withDownloads":false}""",
            "shared_prefs/icon_style.xml" to "new settings",
            "datastore/prism_settings.preferences_pb" to "new store",
            "databases/prism.db" to "new history",
        )
        Backup.applyPending(app)
        assertEquals("new settings", read("shared_prefs/icon_style.xml"))
        assertEquals("new store", read("datastore/prism_settings.preferences_pb"))
        assertEquals("new history", read("databases/prism.db"))
        assertFalse(File(data, "shared_prefs/search.xml").exists())
        assertFalse(File(data, "files/library/prism.json").exists())
        assertEquals("audio", read("files/downloads/blob"))
    }

    /** Settings travel as values; the sign-in only with "Accounts", and restoring settings alone keeps the sign-in here. */
    @Test fun settingsTravelWithoutTheSignIn(): Unit = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val settings = com.prism.music.data.prefs.SettingsRepository(app, scope)
        // The settings store is one per process: what this test writes is cleared after it, or later test classes
        // (LookTest) would find a signed-in account.
        try { settingsTravel(settings) } finally { settings.editNow { it.clear() } }
    }

    private suspend fun settingsTravel(settings: com.prism.music.data.prefs.SettingsRepository) {
        settings.saveAccount("SID=secret", "visitor", "sync")
        settings.editNow { it[androidx.datastore.preferences.core.booleanPreferencesKey("pure_black")] = true }
        val shared = settings.forBackup(settings = true, accounts = false)
        assertEquals("b:true", shared["pure_black"])
        assertFalse("the sign-in stays out", "cookie" in shared)
        assertTrue("cookie" in settings.forBackup(settings = false, accounts = true))
        // Restored elsewhere: the settings come in, the sign-in already here stays.
        settings.saveAccount("SID=mine", "visitor2", "sync2")
        settings.editNow { it[androidx.datastore.preferences.core.booleanPreferencesKey("pure_black")] = false }
        settings.fromBackup(shared, settings = true, accounts = false)
        val now = settings.forBackup(settings = true, accounts = true)
        assertEquals("b:true", now["pure_black"])
        assertEquals("s:SID=mine", now["cookie"])
    }

    /**
     * Tags (1.8.3) are the library's but live in the database: restoring the history alone keeps this phone's tags
     * (read from its database before the backup's replaces it, and read back in at the start); with the library they're
     * the backup's.
     */
    @Test fun historyAloneKeepsThisPhonesTags() {
        fun phoneWithTags() {
            app.deleteDatabase("prism.db")
            val db = androidx.room.Room.databaseBuilder(app, com.prism.music.data.db.PrismDatabase::class.java, "prism.db").allowMainThreadQueries().build()
            kotlinx.coroutines.runBlocking {
                com.prism.music.data.TagStore(db, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default), File(files, "library"))
                    .add("gym", listOf(com.prism.music.data.model.Song("a", "Alpha")))
            }
            db.close()
            File(files, "library/tags.json").delete()
        }
        phoneWithTags()
        stage("""{"format":2,"app":"${app.packageName}","parts":["HISTORY"]}""", "databases/prism.db" to "new history")
        Backup.applyPending(app)
        assertEquals("new history", read("databases/prism.db"))
        val kept = read("files/library/tags.json")!!
        assertTrue(kept, kept.contains("gym") && kept.contains("Alpha"))

        phoneWithTags()
        stage("""{"format":2,"app":"${app.packageName}","parts":["HISTORY","LIBRARY"]}""", "databases/prism.db" to "new history", "files/library/tags.json" to """{"tags":[]}""")
        Backup.applyPending(app)
        assertEquals("the backup's tags", """{"tags":[]}""", read("files/library/tags.json"))
        app.deleteDatabase("prism.db")
    }

    /**
     * #498 (1.8.7): a backup with only "Settings" ticked carried the YouTube Music sign-in, because the settings store's
     * own file (files/datastore) counted as a setting. No choice of parts takes that file, and without "Accounts" no
     * file in the backup holds the sign-in. Its values travel apart ([settingsTravelWithoutTheSignIn]).
     */
    @Test fun noBackupTakesTheSettingsStoresOwnFile() {
        phone()
        write("files/datastore/prism_settings.preferences_pb", "cookie SID=abc; SAPISID=secret; __Secure-1PSID=x")
        write("files/diagnostics/audio.log", "Account: signed in")
        write("files/crashes/last.txt", "a crash")
        write("files/canvas_clips/a.mp4", "video")
        write("shared_prefs/premium_quality.xml", "seen_for")
        write("shared_prefs/widget_state.xml", "last song")
        write("files/account/profile.json", "the account's own folder")
        val all = BackupPart.entries
        for (mask in 0 until (1 shl all.size)) {
            val parts = all.filterIndexed { i, _ -> mask and (1 shl i) != 0 }.toSet()
            val taken = Backup.filesToBackUp(data, files, parts)
            val names = taken.map { it.relativeTo(data).invariantSeparatorsPath }
            assertFalse("$parts takes the settings store: $names", names.any { it.startsWith("files/datastore/") })
            assertFalse("$parts takes this phone's own state: $names", names.any {
                it.startsWith("files/diagnostics/") || it.startsWith("files/crashes/") || it.startsWith("files/canvas_clips/") ||
                    it == "shared_prefs/premium_quality.xml" || it == "shared_prefs/widget_state.xml"
            })
            taken.forEach { f -> assertFalse("$parts: ${f.name} holds the sign-in", f.readText().contains("SAPISID")) }
            if (BackupPart.ACCOUNTS !in parts) assertFalse("$parts takes the account's folder", names.any { it.startsWith("files/account/") })
        }
        // What "Settings" is for still goes.
        val settingsOnly = Backup.filesToBackUp(data, files, setOf(BackupPart.SETTINGS)).map { it.relativeTo(data).invariantSeparatorsPath }
        assertTrue(settingsOnly.toString(), "shared_prefs/icon_style.xml" in settingsOnly && "files/looks/my-a.json" in settingsOnly)
    }

    /**
     * I341 (#831): "Settings & looks" came to over 500 MB because work and cache folders under files/ counted as Settings.
     * They stay out; what the listener chose (their Looks, a picked font, picked background photos) stays in and restores.
     */
    @Test fun settingsBackupLeavesWorkAndCacheFoldersOut() {
        phone()
        val out = listOf("lyrics-tags/a.flac", "seasonal/covers/x.jpg", "autoeq/INDEX.md", "karaoke/ref-1.bin")
        val kept = listOf("looks/my-a.json", "fonts/app.ttf", "backdrops/home-1.jpg")
        (out + kept).forEach { write("files/$it", "data") }
        for (parts in listOf(setOf(BackupPart.SETTINGS), BackupPart.entries.toSet())) {
            val names = Backup.filesToBackUp(data, files, parts).map { it.relativeTo(data).invariantSeparatorsPath }
            out.forEach { assertFalse("$parts takes $it: $names", "files/$it" in names) }
            kept.forEach { assertTrue("$parts leaves out $it: $names", "files/$it" in names) }
        }
        // And a restore of such a backup still puts the chosen things back.
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["SETTINGS"]}""",
            "files/looks/my-b.json" to "look b",
            "files/fonts/app.ttf" to "font",
        )
        Backup.applyPending(app)
        assertEquals("look b", read("files/looks/my-b.json"))
        assertEquals("font", read("files/fonts/app.ttf"))
    }

    /** A backup made by 1.7.8 to 1.8.6 with "Settings" holds that file: restored, this phone keeps its own sign-in. */
    @Test fun anOlderSettingsBackupsStoreFileIsNotRestored() {
        phone()
        write("files/datastore/prism_settings.preferences_pb", "mine")
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["SETTINGS"]}""",
            "shared_prefs/icon_style.xml" to "new settings",
            "files/datastore/prism_settings.preferences_pb" to "theirs, signed in",
            "settings.json" to """{"theme_mode":"s:DARK"}""",
        )
        Backup.applyPending(app)
        assertEquals("mine", read("files/datastore/prism_settings.preferences_pb"))
        assertEquals("new settings", read("shared_prefs/icon_style.xml"))
        // With "Accounts" too it still comes as values, never as the file.
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["SETTINGS","ACCOUNTS"]}""",
            "files/datastore/prism_settings.preferences_pb" to "theirs, signed in",
            "settings.json" to """{"cookie":"s:SID=theirs"}""",
        )
        Backup.applyPending(app)
        assertEquals("mine", read("files/datastore/prism_settings.preferences_pb"))
        assertTrue(read("files/restore_settings.json")!!.contains("SID=theirs"))
    }

    private fun openDb(name: String = "prism.db") =
        androidx.room.Room.databaseBuilder(app, com.prism.music.data.db.PrismDatabase::class.java, name).allowMainThreadQueries().build()

    private val mine = com.prism.music.data.db.TransitionEntity("PL1", "a", "b", 170_000, 12_000, 8_000, "filter_out", true, changedAt = 7L, usedAt = 9L)
    private val theirs = com.prism.music.data.db.TransitionEntity("PL2", "x", "y", 60_000, 1_000, 4_000, "cut", false, changedAt = 3L, usedAt = 0L)

    /** This phone's database with [rows] as its transitions. */
    private fun phoneWithTransitions(vararg rows: com.prism.music.data.db.TransitionEntity) {
        app.deleteDatabase("prism.db")
        openDb().also { db -> kotlinx.coroutines.runBlocking { db.transitions().putAll(rows.toList()) }; db.close() }
    }

    /** What the app does at the next start: the restored transitions read in ([AppContainer]); then this phone's rows. */
    private fun transitionsAfterStart(): List<com.prism.music.data.db.TransitionEntity> {
        val db = openDb()
        try {
            val store = com.prism.music.data.TransitionStore(db.transitions(), kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default))
            return kotlinx.coroutines.runBlocking {
                store.readPending(File(files, "library/" + com.prism.music.data.TransitionStore.PENDING))
                store.export().rows
            }
        } finally { db.close() }
    }

    /**
     * 1.8.8 Mix it yourself: the transitions belong to the playlists (Library) though they live in the database. A
     * restore of the Library alone brings the backup's (they were lost: the database stayed this phone's).
     */
    @Test fun transitionsComeBackWithTheLibrary() {
        phoneWithTransitions(mine)
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["LIBRARY"]}""",
            "files/library/prism.json" to "new library",
            "files/library/transitions.json" to com.prism.music.data.TransitionStore.exportJson(com.prism.music.data.TransitionsFile(listOf(theirs))),
        )
        Backup.applyPending(app)
        assertEquals(listOf(theirs), transitionsAfterStart())
        assertFalse("read in once", File(files, "library/transitions.json").exists())
        // A backup of the Library never takes a restore's file not yet read in (the database's go as their own entry).
        write("files/library/transitions.json", "stale")
        assertFalse(Backup.filesToBackUp(data, files, setOf(BackupPart.LIBRARY)).any { it.name == "transitions.json" })
        File(files, "library/transitions.json").delete()
        app.deleteDatabase("prism.db")
    }

    /**
     * A restore of the History alone replaces the database, which holds the transitions: this phone's playlists stay,
     * so do their transitions (they were wiped, or swapped for the backup's).
     */
    @Test fun historyAloneKeepsThisPhonesTransitions() {
        // The backup's database, with its own transitions.
        app.deleteDatabase("backup-src.db")
        openDb("backup-src.db").also { db -> kotlinx.coroutines.runBlocking { db.transitions().put(theirs) }; db.close() }
        val copy = app.getDatabasePath("backup-src.db").readBytes()
        app.deleteDatabase("backup-src.db")
        phoneWithTransitions(mine)
        stage("""{"format":2,"app":"${app.packageName}","parts":["HISTORY"]}""")
        File(files, "restore_pending/databases").mkdirs()
        File(files, "restore_pending/databases/prism.db").writeBytes(copy)
        Backup.applyPending(app)
        assertEquals(listOf(mine), transitionsAfterStart())

        // With the Library too, they're the backup's.
        phoneWithTransitions(mine)
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["HISTORY","LIBRARY"]}""",
            "files/library/transitions.json" to com.prism.music.data.TransitionStore.exportJson(com.prism.music.data.TransitionsFile(listOf(theirs))),
        )
        File(files, "restore_pending/databases").mkdirs()
        File(files, "restore_pending/databases/prism.db").writeBytes(copy)
        Backup.applyPending(app)
        assertEquals(listOf(theirs), transitionsAfterStart())
        app.deleteDatabase("prism.db")
    }

    @Test fun everyPrefsFileHasAPart() {
        assertEquals(null, Backup.filePart("datastore"))
        assertEquals(null, Backup.filePart("diagnostics"))
        assertEquals(null, Backup.prefsPart("premium_quality"))
        assertEquals(BackupPart.HISTORY, Backup.prefsPart("milestones"))
        assertEquals(BackupPart.HISTORY, Backup.prefsPart("search"))
        assertEquals(BackupPart.LIBRARY, Backup.prefsPart("artist_prefs"))
        assertEquals(BackupPart.SETTINGS, Backup.prefsPart("icon_style"))
        assertEquals(null, Backup.prefsPart("discord"))
        assertEquals(null, Backup.prefsPart("lastfm"))
        // 1.8.5's crash log is a prefs file: this phone's, never a backup's.
        assertEquals(null, Backup.prefsPart("crashlog"))
        // Last session's songs, by id and name: not a setting, and over in six hours anyway.
        assertEquals(null, Backup.prefsPart("session_heard"))
        // When the videos were last got ready: a restored phone does its own run.
        assertEquals(null, Backup.prefsPart("video_prepare"))
        assertEquals(BackupPart.ACCOUNTS, Backup.filePart("account"))
        assertEquals(null, Backup.filePart("models"))
        // 1.8.7 §3.2: PlaysAs' learned pairings are YouTube's answers, learned again; its other sources keep their parts.
        assertEquals(null, Backup.filePart(com.prism.music.data.meta.PlaysAs.DIR))
        assertEquals(BackupPart.LIBRARY, Backup.prefsPart("song_versions"))
        assertEquals(BackupPart.DOWNLOADS, Backup.prefsPart("download_standins"))
    }

    /**
     * The videos' songs (1.8.5) are the database's, but they go with the Library besides: a backup of the library alone
     * brings them, and they're read into the database once at the next start.
     */
    @Test fun theLibraryBringsTheVideosSongs() {
        phone()
        val json = """[{"videoId":"v1","songId":null,"songJson":null,"checkedAt":1}]"""
        stage("""{"format":2,"app":"${app.packageName}","parts":["LIBRARY"]}""", "files/library/video_songs.json" to json)
        Backup.applyPending(app)
        assertEquals("the file came with the library", json, read("files/library/video_songs.json"))
        val rows = Backup.readPendingVideoSongs(files)!!
        assertEquals(listOf("v1"), rows.map { it.videoId })
        assertFalse("read in once", File(files, "library/video_songs.json").exists())
        // Not with Settings, or History alone: a backup that names one part and carries another's entry is refused.
        for (part in listOf("SETTINGS", "HISTORY")) {
            File(files, "library/video_songs.json").delete()
            stage("""{"format":2,"app":"${app.packageName}","parts":["$part"]}""", "files/library/video_songs.json" to json)
            Backup.applyPending(app)
            assertFalse(part, File(files, "library/video_songs.json").exists())
        }
    }

    /**
     * The videos' songs (1.8.5) go with the Library besides: a backup of the library alone brings them, and they're read
     * into the database once at the next start. Written a page at a time: a library's worth built as one string was a
     * single huge allocation, and a backup then failed on a phone with the storage but not the memory for it.
     */
    @Test fun theVideosSongsAreWrittenAPageAtATime() = kotlinx.coroutines.runBlocking {
        val rows = (1..1_234).map { VideoSongEntity("v$it", "s$it", """{"id":"s$it"}""", 1L) }
        val pages = mutableListOf<Int>()
        val out = java.io.ByteArrayOutputStream()
        writeVideoSongsJson(out) { offset, limit ->
            pages += offset
            rows.drop(offset).take(limit)
        }
        // The same array the whole-table encoding wrote, read back by the same decoder.
        val read = com.prism.music.data.innertube.InnerTube.json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(VideoSongEntity.serializer()),
            out.toString(Charsets.UTF_8.name()),
        )
        assertEquals(rows, read)
        assertEquals("a page at a time, and the last short one ends it", listOf(0, 500, 1_000), pages)
    }

    /**
     * The settings store's own file also holds the YouTube sign-in. Settings travel as values (settings.json), so a
     * "Looks only" backup must not carry the store itself; nor do logs or a restore's scratch files.
     */
    @Test fun theSettingsStoreAndLogsNeverTravel() {
        assertEquals(null, Backup.filePart("datastore"))
        assertEquals(null, Backup.filePart("crashes"))
        assertEquals(null, Backup.filePart("diagnostics"))
        assertEquals(null, Backup.filePart("lyrics-tags"))
        // A backup that names Settings but carries the store's file anyway is refused whole: nothing is replaced.
        phone()
        write("files/datastore/prism_settings.preferences_pb", "my sign-in")
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["SETTINGS"]}""",
            "files/datastore/prism_settings.preferences_pb" to "someone else's sign-in",
        )
        Backup.applyPending(app)
        assertEquals("my sign-in", read("files/datastore/prism_settings.preferences_pb"))
        assertFalse(File(files, "restore_pending").exists())
    }

    /** A backup that doesn't check out (an entry altered, or a restore cut short) is never put in place. */
    @Test fun anAlteredOrUnfinishedRestoreIsntPutInPlace() {
        fun stageChecked(
            expected: String,
            actual: String,
            withComplete: Boolean,
            entry: String = "files/library/prism.json",
            parts: String = "LIBRARY",
        ) {
            phone()
            val manifest = """{"format":2,"app":"${app.packageName}","parts":["$parts"],"integrity":1}"""
            write("files/restore_pending/prism-backup.json", manifest)
            write(
                "files/restore_pending/prism-integrity.json",
                """{"version":1,"entries":{"$entry":"${sha(expected)}"},"manifest":"${sha(manifest)}"}""",
            )
            if (withComplete) write("files/restore_pending/.complete", "1")
            write("files/restore_pending/$entry", actual)
        }
        // The file doesn't match its recorded hash.
        stageChecked("new library", "tampered", withComplete = true)
        Backup.applyPending(app)
        assertEquals("old library", read("files/library/prism.json"))

        // The small state read right after the restart is checked the same way.
        stageChecked("new settings", "tampered", withComplete = true, entry = "settings.json", parts = "SETTINGS")
        Backup.applyPending(app)
        assertEquals("old settings", read("shared_prefs/icon_style.xml"))
        stageChecked("new tags", "tampered", withComplete = true, entry = "files/library/tags.json")
        Backup.applyPending(app)
        assertEquals("old library", read("files/library/prism.json"))

        // The restore never finished: nothing of it is applied.
        stageChecked("new library", "new library", withComplete = false)
        Backup.applyPending(app)
        assertEquals("old library", read("files/library/prism.json"))

        // Whole and matching: it is.
        stageChecked("new library", "new library", withComplete = true)
        Backup.applyPending(app)
        assertEquals("new library", read("files/library/prism.json"))
    }

    /** A library's covers aren't read again at start-up (thousands of files held launches past Android's deadline). */
    @Test fun aLibrariesCoversArentReadAgainAtStartUp() {
        phone()
        write("files/covers/one.jpg", "old cover")
        val manifest = """{"format":2,"app":"${app.packageName}","parts":["LIBRARY"],"integrity":1}"""
        write("files/restore_pending/prism-backup.json", manifest)
        write(
            "files/restore_pending/prism-integrity.json",
            """{"version":1,"entries":{"files/covers/one.jpg":"${sha("as unpacked")}"},"manifest":"${sha(manifest)}"}""",
        )
        write("files/restore_pending/.complete", "1")
        write("files/restore_pending/files/covers/one.jpg", "new cover")
        Backup.applyPending(app)
        assertEquals("new cover", read("files/covers/one.jpg"))
        assertFalse(File(files, "restore_pending").exists())
    }

    /** An apply that stopped partway puts this phone's own files back, without needing the staging any more. */
    @Test fun anInterruptedApplyIsRolledBack() {
        phone()
        write("shared_prefs/icon_style.xml", "half new settings")
        write("files/library/prism.json", "half new library")
        // What the interrupted apply had already moved aside.
        write("restore_old/shared_prefs/icon_style.xml", "old settings")
        write("restore_old/files/library/prism.json", "old library")
        write(
            "restore_journal.json",
            """{"old":["shared_prefs/icon_style.xml","files/library"],"new":["shared_prefs/icon_style.xml","files/library/prism.json"]}""",
        )
        Backup.applyPending(app)
        assertEquals("old settings", read("shared_prefs/icon_style.xml"))
        assertEquals("old library", read("files/library/prism.json"))
        assertFalse(File(data, "restore_journal.json").exists())
        assertFalse(File(data, "restore_old").exists())
    }

    @Test fun classifiedPrefsAndFilesMatchExpectedParts() {
        for (p in listOf("snoozed_tracks", "snooze_play_counts", "milestones", "recap", "rewind", "home_cards")) {
            assertEquals(p, BackupPart.HISTORY, Backup.prefsPart(p))
        }
        for (p in listOf(
            "migrations", "playback_service", "updates", "sing_engine", "sing_pace", "lock_screen_gate",
            "widget_state", "widget_options", "replay_widget", "home_shelf_ids", "premium_quality", "uploads",
        )) {
            assertEquals(p, null, Backup.prefsPart(p))
        }
        for (p in listOf("prompts", "tour", "snooze_settings")) {
            assertEquals(p, BackupPart.SETTINGS, Backup.prefsPart(p))
        }
        assertEquals(BackupPart.HISTORY, Backup.filePart("queue-place.json"))
        for (f in listOf("dedup", "scan_checkpoints", "pc-library", "home", "seasonal", "autoeq", "spotify_canvas.json", "Prism")) {
            assertEquals(f, null, Backup.filePart(f))
        }
    }

    @Test fun historyAloneKeepsThisPhonesBlends() {
        app.deleteDatabase("prism.db")
        val db = androidx.room.Room.databaseBuilder(app, com.prism.music.data.db.PrismDatabase::class.java, "prism.db").allowMainThreadQueries().build()
        kotlinx.coroutines.runBlocking {
            db.blends().put(com.prism.music.data.db.BlendEntity("friend-1", "Sam", "fc", "mc", 10L, 20L))
        }
        db.close()
        File(files, "library/blends.json").delete()

        stage("""{"format":2,"app":"${app.packageName}","parts":["HISTORY"]}""", "databases/prism.db" to "new history")
        Backup.applyPending(app)
        assertEquals("new history", read("databases/prism.db"))
        val kept = read("files/library/blends.json")!!
        assertTrue(kept, kept.contains("friend-1") && kept.contains("Sam"))
        app.deleteDatabase("prism.db")
    }

    @Test fun snoozeStoreMigratesSettingsOutOfSnoozedTracks() {
        app.getSharedPreferences("snoozed_tracks", android.content.Context.MODE_PRIVATE).edit().clear()
            .putInt("default_days", 14)
            .putInt("auto_after_plays", 5)
            .commit()
        app.getSharedPreferences("snooze_settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()

        val store = com.prism.music.data.SnoozeStore(app)
        assertEquals(14, store.defaultDays.value)
        assertEquals(5, store.autoAfterPlays.value)
        val tracksPrefs = app.getSharedPreferences("snoozed_tracks", android.content.Context.MODE_PRIVATE)
        val settingsPrefs = app.getSharedPreferences("snooze_settings", android.content.Context.MODE_PRIVATE)
        assertFalse(tracksPrefs.contains("default_days"))
        assertFalse(tracksPrefs.contains("auto_after_plays"))
        assertEquals(14, settingsPrefs.getInt("default_days", -1))
        assertEquals(5, settingsPrefs.getInt("auto_after_plays", -1))
    }

    @Test fun integrityBackupWithNewlyExcludedEntriesStillRestoresCleanly(): Unit = kotlinx.coroutines.runBlocking {
        phone()
        write("files/home/feed.json", "my home")
        write("shared_prefs/updates.xml", "my updates")
        write("files/lyrics-enhance/jobs.json", "my jobs")

        val manifest = """{"format":2,"app":"${app.packageName}","parts":["SETTINGS","LIBRARY"],"integrity":1}"""
        val entries = mapOf(
            "shared_prefs/icon_style.xml" to "new settings",
            "files/lyrics-enhance/song1.json" to "word timings",
            "files/lyrics-enhance/jobs.json" to "backup jobs",
            "files/home/feed.json" to "backup home",
            "shared_prefs/updates.xml" to "backup updates",
        )
        val sums = entries.entries.joinToString(",") { (k, v) -> "\"$k\":\"${sha(v)}\"" }
        val integrity = """{"version":1,"entries":{$sums},"manifest":"${sha(manifest)}"}"""
        val zipFile = File(app.cacheDir, "compat-integrity.zip").apply { delete() }
        java.util.zip.ZipOutputStream(zipFile.outputStream().buffered()).use { z ->
            fun put(name: String, text: String) {
                z.putNextEntry(java.util.zip.ZipEntry(name))
                z.write(text.toByteArray())
                z.closeEntry()
            }
            put("prism-backup.json", manifest)
            entries.forEach { (k, v) -> put(k, v) }
            put("prism-integrity.json", integrity)
        }

        val c = AppContainer(app)
        try {
            c.backup.stage(android.net.Uri.fromFile(zipFile))
        } finally {
            lazyOf(c).closeAfterTest()
        }
        Backup.applyPending(app)
        assertEquals("new settings", read("shared_prefs/icon_style.xml"))
        assertEquals("word timings", read("files/lyrics-enhance/song1.json"))
        // Excluded entries from the older backup must not be restored.
        assertEquals("my home", read("files/home/feed.json"))
        assertEquals("my updates", read("shared_prefs/updates.xml"))
        assertEquals(null, read("files/lyrics-enhance/jobs.json"))
        zipFile.delete()
    }

    @Test fun rollbackCleansUpRestoreSettingsAndDownloadsInFilesDir() {
        phone()
        write("files/restore_settings.json", """{"parts":["SETTINGS"],"values":{}}""")
        write("files/restore_downloads.json", """{"downloads":[]}""")
        write(
            "restore_journal.json",
            """{"old":[],"new":["files/restore_settings.json","files/restore_downloads.json"]}""",
        )
        Backup.applyPending(app)
        assertFalse(File(files, "restore_settings.json").exists())
        assertFalse(File(files, "restore_downloads.json").exists())
    }

    @Test fun vocalStemsAreBackedUpAndRestoredAsASeparateCategory() {
        phone()
        write("files/stems/song1.pcm", "old stem pcm")
        write("files/stems/song1.json", """{"rate":44100,"totalFrames":100,"complete":true,"version":1}""")
        write("files/stems-quick/song1.pcm", "quick preview")

        // Without VOCAL_STEMS (even with DOWNLOADS and every other part), files/stems stays out.
        val withoutStems = Backup.filesToBackUp(data, files, BackupPart.entries.toSet() - BackupPart.VOCAL_STEMS)
            .map { it.relativeTo(data).invariantSeparatorsPath }
        assertFalse(withoutStems.any { it.startsWith("files/stems/") })
        assertFalse(withoutStems.any { it.startsWith("files/stems-quick/") })

        // With VOCAL_STEMS alone, only files/stems is taken (never files/stems-quick or downloads).
        val onlyStems = Backup.filesToBackUp(data, files, setOf(BackupPart.VOCAL_STEMS))
            .map { it.relativeTo(data).invariantSeparatorsPath }
        assertTrue("files/stems/song1.pcm" in onlyStems)
        assertTrue("files/stems/song1.json" in onlyStems)
        assertFalse(onlyStems.any { it.startsWith("files/stems-quick/") })
        assertFalse(onlyStems.any { it.startsWith("files/downloads/") })

        // Restoring VOCAL_STEMS alone replaces files/stems and leaves all other parts intact.
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["VOCAL_STEMS"]}""",
            "files/stems/song2.pcm" to "new stem pcm",
            "files/stems/song2.json" to """{"rate":48000,"totalFrames":200,"complete":true,"version":1}""",
        )
        Backup.applyPending(app)
        assertFalse(File(data, "files/stems/song1.pcm").exists())
        assertEquals("new stem pcm", read("files/stems/song2.pcm"))
        assertEquals("quick preview", read("files/stems-quick/song1.pcm"))
        assertEquals("audio", read("files/downloads/blob"))
        assertEquals("old library", read("files/library/prism.json"))

        // Restoring a backup without VOCAL_STEMS leaves files/stems untouched.
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["SETTINGS"]}""",
            "shared_prefs/icon_style.xml" to "new settings",
        )
        Backup.applyPending(app)
        assertEquals("new stem pcm", read("files/stems/song2.pcm"))

        // Restoring a legacy pre-1.7.8 whole backup (parts == null) also leaves files/stems untouched.
        stage(
            """{"format":1,"app":"${app.packageName}","withDownloads":true}""",
            "shared_prefs/icon_style.xml" to "legacy settings",
        )
        Backup.applyPending(app)
        assertEquals("new stem pcm", read("files/stems/song2.pcm"))
    }

    private fun sha(text: String) =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * 1.8.9.6 (I274): a restore never turns Smart Downloads on by itself. A backup without its answer (made before
     * 1.8.1.1) restored onto a set-up phone used to lose the "already decided" flag, and the next start wrote it as on.
     */
    @Test fun aRestoreNeverTurnsSmartDownloadsOn(): Unit = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val settings = com.prism.music.data.prefs.SettingsRepository(app, scope)
        try {
            settings.editNow { it[androidx.datastore.preferences.core.booleanPreferencesKey("onboarded")] = true }
            settings.fromBackup(mapOf("onboarded" to "b:true", "pure_black" to "b:true"), settings = true, accounts = false)
            // The next start's one-time rule for people who used the old default.
            settings.editNow { com.prism.music.data.prefs.SettingsRepository.keepSmartDownloads(it) }
            assertEquals(null, settings.forBackup(settings = true, accounts = false)["smart_downloads"])
            assertFalse(settings.smartDownloadsChosen())
        } finally { settings.editNow { it.clear() } }
    }

    // ---------------------------------------------------------------- 1.9.1

    /** Likes on their way to the account, and the ones sync brought, aren't settings: restored, they'd go to another account. */
    @Test fun likesOnTheirWayStayOutOfABackup() {
        listOf("like_waiting", "sync_received_likes").forEach { assertNull(it, Backup.prefsPart(it)) }
        assertNull("the clips' index goes with the clips", Backup.filePart("spotify_canvas.json"))
        assertEquals("beside queue.json", BackupPart.HISTORY, Backup.filePart("queue-place.json"))
        phone()
        write("shared_prefs/like_waiting.xml", "this phone's likes")
        // Made by 1.9.0, which held them.
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["SETTINGS"]}""",
            "shared_prefs/icon_style.xml" to "new settings",
            "shared_prefs/like_waiting.xml" to "someone's likes",
            "shared_prefs/sync_received_likes.xml" to "someone's likes",
        )
        Backup.applyPending(app)
        assertEquals("new settings", read("shared_prefs/icon_style.xml"))
        assertEquals("this phone's likes", read("shared_prefs/like_waiting.xml"))
        assertNull(read("shared_prefs/sync_received_likes.xml"))
    }

    /** Half-written files stay out; Android's good copy of a preferences file goes with its own part, both ways. */
    @Test fun halfWrittenFilesStayOutOfABackup() {
        phone()
        write("files/library/prism.json.tmp", "half")
        write("files/library/prism.json.bad", "damaged")
        write("files/looks/cover.part", "half")
        write("shared_prefs/search.xml.bak", "old searches")
        fun taken(part: BackupPart) = Backup.filesToBackUp(data, files, setOf(part)).map { it.relativeTo(data).invariantSeparatorsPath }
        assertEquals(listOf("files/library/prism.json"), taken(BackupPart.LIBRARY).filter { "prism.json" in it })
        assertFalse("shared_prefs/search.xml.bak" in taken(BackupPart.SETTINGS))
        assertFalse("files/looks/cover.part" in taken(BackupPart.SETTINGS))
        assertTrue("shared_prefs/search.xml.bak" in taken(BackupPart.HISTORY))
        // Left behind, Android would put it over the restored file.
        stage("""{"format":2,"app":"${app.packageName}","parts":["HISTORY"]}""", "shared_prefs/search.xml" to "new searches")
        Backup.applyPending(app)
        assertEquals("new searches", read("shared_prefs/search.xml"))
        assertNull(read("shared_prefs/search.xml.bak"))
    }

    /** A file that goes away while the backup is written (a cover, a cached answer) is left out; the backup is whole. */
    @Test fun aFileGoneWhileBackingUpIsLeftOut() {
        val there = write("files/looks/my-a.json", "look")
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(out).use { zip ->
            Backup.addFile(zip, "files/looks/gone.json", File(data, "files/looks/gone.json"))
            Backup.addFile(zip, "files/looks/my-a.json", there)
        }
        java.util.zip.ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            assertEquals("files/looks/my-a.json", zip.nextEntry.name)
            assertEquals("look", zip.readBytes().decodeToString())
            assertNull(zip.nextEntry)
        }
    }

    /** A restore cut short (a flat battery) after some files moved: the next start goes on, and keeps those. */
    @Test fun aRestoreCutShortGoesOn() {
        phone()
        write("databases/prism.db", "new history")
        write("files/library/prism.json", "new library")
        stage(
            """{"format":2,"app":"${app.packageName}","parts":["HISTORY","LIBRARY"]}""",
            "cleared" to "",
            "shared_prefs/search.xml" to "new searches",
        )
        Backup.applyPending(app)
        assertEquals("new history", read("databases/prism.db"))
        assertEquals("new library", read("files/library/prism.json"))
        assertEquals("new searches", read("shared_prefs/search.xml"))
        assertFalse(File(files, "restore_pending").exists())
        assertFalse("the mark stays in the staging folder", File(data, "cleared").exists())
    }

    /** History or Scan results from a newer Prism, whose database this one can't read (Room would empty it): refused. */
    @Test fun aNewerDatabaseIsRefused() {
        val made = lazy { AppContainer(app) }
        try {
            val c = made.value
            val known = c.db.openHelper.readableDatabase.version
            app.deleteDatabase("version.db")
            openDb("version.db").also { it.openHelper.writableDatabase; it.close() }
            assertEquals(known, Backup.databaseVersion(app.getDatabasePath("version.db")))
            app.deleteDatabase("version.db")
            assertNull(Backup.databaseVersion(write("files/not-a-database", "old history")))

            var calls = 0
            fun restore(version: Int, parts: String, entry: String = "databases/prism.db"): Throwable? {
                val db = java.nio.ByteBuffer.allocate(100).put("SQLite format 3".toByteArray()).putInt(60, version).array()
                val zip = java.io.ByteArrayOutputStream().also { out ->
                    java.util.zip.ZipOutputStream(out).use { z ->
                        z.putNextEntry(java.util.zip.ZipEntry("prism-backup.json"))
                        z.write("""{"format":2,"app":"${app.packageName}","parts":[$parts]}""".toByteArray()); z.closeEntry()
                        z.putNextEntry(java.util.zip.ZipEntry(entry)); z.write(db); z.closeEntry()
                    }
                }.toByteArray()
                val uri = android.net.Uri.parse("content://made.up/backup-${calls++}")
                org.robolectric.Shadows.shadowOf(app.contentResolver).registerInputStream(uri, zip.inputStream())
                return runCatching { kotlinx.coroutines.runBlocking { Backup(c).stage(uri) } }.exceptionOrNull()
            }
            assertEquals(app.getString(R.string.that_backup_is_from_a_newer), restore(known + 1, "\"HISTORY\"")?.message)
            assertEquals("Scans-only checks prism.db too", app.getString(R.string.that_backup_is_from_a_newer), restore(known + 1, "\"SCANS\"")?.message)
            assertEquals(
                "the dedup database's schema version is checked too",
                app.getString(R.string.that_backup_is_from_a_newer),
                restore(2, "\"HISTORY\"", "databases/prism_dedup.db")?.message,
            )
            assertFalse("nothing waits for the next start", File(files, "restore_pending").exists())
        } finally { made.closeAfterTest() }
    }

    /** A desktop-made settings restore keeps phone-only settings absent from it, and never imports desktop_* keys. */
    @Test fun desktopMadeSettingsRestoreKeepsPhoneOnlyValuesAndIgnoresDesktopKeys(): Unit = kotlinx.coroutines.runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val settings = com.prism.music.data.prefs.SettingsRepository(app, scope)
        try {
            settings.editNow {
                it.clear()
                it[androidx.datastore.preferences.core.booleanPreferencesKey("pure_black")] = true
                it[androidx.datastore.preferences.core.stringPreferencesKey("phone_only_setting")] = "mine"
            }
            // A phone-made render of the same backup replaces the whole settings set (existing behavior).
            settings.fromBackup(mapOf("pure_black" to "b:false"), settings = true, accounts = false)
            val replaced = settings.forBackup(settings = true, accounts = false)
            assertEquals("b:false", replaced["pure_black"])
            assertFalse("a phone-made restore replaces the whole set", replaced.containsKey("phone_only_setting"))

            settings.editNow {
                it[androidx.datastore.preferences.core.booleanPreferencesKey("pure_black")] = true
                it[androidx.datastore.preferences.core.stringPreferencesKey("phone_only_setting")] = "mine"
            }
            settings.fromBackup(
                mapOf("pure_black" to "b:false", "desktop_eq" to "s:desktop", "desktop_only" to "b:true"),
                settings = true, accounts = false, keepMissing = true,
            )
            val kept = settings.forBackup(settings = true, accounts = false)
            assertEquals("b:false", kept["pure_black"])
            assertEquals("s:mine", kept["phone_only_setting"])
            assertFalse("desktop_* is never imported on the phone", kept.containsKey("desktop_eq"))
            assertFalse(kept.containsKey("desktop_only"))
            // A desktop_* value that somehow reached the phone is stripped by a settings restore too.
            settings.editNow { it[androidx.datastore.preferences.core.stringPreferencesKey("desktop_stale")] = "old" }
            settings.fromBackup(mapOf("pure_black" to "b:true"), settings = true, accounts = false, keepMissing = true)
            assertFalse("desktop_* is stripped on the phone", settings.forBackup(settings = true, accounts = false).containsKey("desktop_stale"))

            // Even a full restore ignores desktop_* keys from the backup.
            settings.fromBackup(mapOf("pure_black" to "b:true", "desktop_x" to "s:ignored"), settings = true, accounts = false)
            val full = settings.forBackup(settings = true, accounts = false)
            assertFalse(full.containsKey("desktop_x"))
            assertFalse(full.containsKey("phone_only_setting"))
        } finally { settings.editNow { it.clear() } }
    }

    /**
     * A desktop-made backup carries none of the phone's own phone-only files/prefs (downloads, canvas, enhancement,
     * queue, Blends, artwork, lyrics-enhance, scan_files): restoring it replaces only the exact entries it staged.
     */
    @Test fun desktopMadeRestoreOnlyReplacesStagedFilesAndPrefs() {
        phone()
        write("shared_prefs/phone_only.xml", "phone pref")
        write("shared_prefs/search.xml", "phone searches")
        write("files/downloads/phone-song.bin", "phone audio")
        write("files/canvas_saved/phone-clip.mp4", "phone canvas")
        write("files/enhance-vocals/phone.json", "phone enhance")
        write("files/queue.json", "phone queue")
        write("files/blends/friend.jpg", "phone blend cover")
        write("files/artwork/pic.jpg", "phone artwork")
        write("files/lyrics-enhance/lyric.json", "phone timings")
        write("files/scan_files.json", "phone scan list")
        write("files/library/phone-cover.jpg", "phone library file")
        write("files/library/vocab_bookmarks.json", "phone old vocab")
        stage(
            """{"format":2,"app":"com.prism.music.desktop","parts":["SETTINGS","LIBRARY","HISTORY","SCANS","DOWNLOADS"],"scans":1}""",
            "settings.json" to """{"pure_black":"b:false","desktop_eq":"s:desktop"}""",
            "shared_prefs/icon_style.xml" to "desktop settings",
            "files/library/prism.json" to "desktop library",
            "files/library/vocab_bookmarks.json" to "[]",
            "files/queue.json" to "desktop queue",
            "files/downloads/desktop-song.bin" to "desktop audio",
            "files/scan_files.json" to "desktop scan list",
            "databases/prism.db" to "desktop history",
        )
        Backup.applyPending(app)
        assertEquals("desktop settings", read("shared_prefs/icon_style.xml"))
        assertEquals("desktop library", read("files/library/prism.json"))
        assertEquals("[]", read("files/library/vocab_bookmarks.json"))
        assertEquals("desktop queue", read("files/queue.json"))
        assertEquals("desktop audio", read("files/downloads/desktop-song.bin"))
        assertEquals("desktop scan list", read("files/scan_files.json"))
        assertEquals("desktop history", read("databases/prism.db"))
        assertEquals("phone pref", read("shared_prefs/phone_only.xml"))
        assertEquals("phone searches", read("shared_prefs/search.xml"))
        assertEquals("phone audio", read("files/downloads/phone-song.bin"))
        assertEquals("audio", read("files/downloads/blob"))
        assertEquals("phone canvas", read("files/canvas_saved/phone-clip.mp4"))
        assertEquals("phone enhance", read("files/enhance-vocals/phone.json"))
        assertEquals("phone blend cover", read("files/blends/friend.jpg"))
        assertEquals("phone artwork", read("files/artwork/pic.jpg"))
        assertEquals("phone timings", read("files/lyrics-enhance/lyric.json"))
        assertEquals("phone library file", read("files/library/phone-cover.jpg"))
        assertTrue("desktop-made restore keeps missing phone settings", read("files/restore_settings.json")!!.contains("\"desktopMade\":true"))
    }

    /** A desktop-made backup that didn't stage a database keeps this phone's database even with History selected. */
    @Test fun desktopMadeRestoreKeepsDatabaseWhenNoneWasStaged() {
        phone()
        write("databases/prism.db", "phone history")
        stage("""{"format":2,"app":"com.prism.music.desktop","parts":["HISTORY"],"scans":1}""")
        Backup.applyPending(app)
        assertEquals("phone history", read("databases/prism.db"))
        assertEquals("audio", read("files/downloads/blob"))
    }
}
