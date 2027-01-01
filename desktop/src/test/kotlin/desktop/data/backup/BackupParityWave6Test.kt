package desktop.data.backup

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.prism.music.data.db.BlendEntity
import com.prism.music.data.db.CanvasClipEntity
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.SleepVoteEntity
import com.prism.music.data.db.SongSignalEntity
import com.prism.music.data.db.SongTagEntity
import com.prism.music.data.db.TransitionEntity
import com.prism.music.data.db.VideoSongEntity
import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.dedup.DedupStore
import desktop.data.DesktopDatabase
import desktop.data.DesktopSettings
import desktop.data.TestDatabases
import desktop.offline.DownloadImport
import desktop.scan.dedup.DesktopDedupDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okio.buffer
import okio.sink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Wave 6 parity: the desktop's own state and the phone's shared state round-trip through backups (custom Looks, all new
 * preference kinds, the shared live folders, desktop-only files, vocabulary/Canvas library entries, scan tables split
 * from History, Downloads files/prefs preserved for the phone, dedup journals, and the wider "has a library" check).
 */
class BackupParityWave6Test {
    @After fun reset() {
        PendingRestore.onStep = {}
        PendingRestore.cutOff = false
    }

    private fun put(dir: File, rel: String, text: String) =
        File(dir, rel).also { it.parentFile.mkdirs(); it.writeText(text) }

    private fun putBytes(dir: File, rel: String, bytes: ByteArray) =
        File(dir, rel).also { it.parentFile.mkdirs(); it.writeBytes(bytes) }

    private fun withoutDesktop(zip: File, out: File): File {
        // Strip desktop-only copies and treat it as a phone-made backup, as the phone side of the backup is tested on
        // the desktop restore path.
        val entries = BackupKit.entries(zip).filterKeys { !it.startsWith("${DesktopBackup.DESKTOP}/") }
            .map { (name, bytes) ->
                if (name == PhoneBackup.MANIFEST) {
                    name to String(bytes.toByteArray(), Charsets.UTF_8)
                        .replace("\"app\":\"${DesktopBackup.APP}\"", "\"app\":\"com.prism.music\"").toByteArray()
                } else name to bytes.toByteArray()
            }
        return BackupKit.zip(out, *entries.toTypedArray())
    }

    private fun entryText(zip: File, name: String): String =
        String(BackupKit.entries(zip).getValue(name).toByteArray(), Charsets.UTF_8)

    private fun entryBytes(zip: File, name: String): ByteArray = BackupKit.entries(zip).getValue(name).toByteArray()

    private fun prefXml(zip: File, name: String): Map<String, AndroidPrefs.Value> =
        AndroidPrefs.read(entryBytes(zip, "shared_prefs/$name.xml").inputStream())

    private fun restoreOk(zip: File, dir: File) {
        val r = BackupKit.restore(zip, dir)
        assertTrue("restored $zip: $r", r is PendingRestore.Result.Done)
    }

    // ------------------------------------------------------------------ custom Looks

    @Test fun customLooksAndScheduleHistoryTravelAsLiveFilesNotPrefs() {
        val dir = BackupKit.newDataDir("w6-looks")
        val looks = """{"basis":"made-up-look","seasons_ended":"[\"winter-2025\"]"}"""
        val myLook = """{"id":"my-made-up","name":"Made-up Look","values":{"font_choice":"s:CUSTOM"}}"""
        val schedule = """{"on":true,"day":"my-made-up","night":"my-made-up"}"""
        val history = """[{"id":"my-made-up","at":123}]"""
        put(dir, "looks/looks.json", looks)
        put(dir, "looks/icon_style.json", """{"pack":"PRISM","rounded":"true","like_star":"false"}""")
        put(dir, "looks/my-made-up.json", myLook)
        put(dir, "looks/schedule.json", schedule)
        put(dir, "looks/history.json", history)
        // Only looks and icon_style are preference maps; the rest must never be parsed as Map<String,String>.
        assertEquals(
            listOf("icon_style", "looks"),
            DesktopBackup.prefsFiles(dir).filter { it.first == "looks" }.map { it.second },
        )

        val zip = File(dir.parentFile, "w6-looks-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, setOf(BackupPart.SETTINGS))
        val entries = BackupKit.entries(zip)
        assertEquals(looks, String(entryBytes(zip, "desktop/looks/looks.json"), Charsets.UTF_8))
        assertNull(entries["desktop/looks/my-made-up.json"])
        assertNull(entries["desktop/looks/schedule.json"])
        assertNull(entries["desktop/looks/history.json"])
        for ((name, text) in listOf("my-made-up.json" to myLook, "schedule.json" to schedule, "history.json" to history)) {
            assertEquals(name, text, entryText(zip, "files/looks/$name"))
        }
        assertNull(entries["files/looks/looks.json"])
        assertNull(entries["files/looks/icon_style.json"])

        // A full desktop restore brings every file back exactly.
        val target = BackupKit.newDataDir("w6-looks-full")
        restoreOk(zip, target)
        assertEquals(mapOf("basis" to "made-up-look", "seasons_ended" to """["winter-2025"]"""), DesktopBackup.readPrefs(File(target, "looks/looks.json")))
        assertEquals(mapOf("pack" to "PRISM", "rounded" to "true", "like_star" to "false"), DesktopBackup.readPrefs(File(target, "looks/icon_style.json")))
        assertEquals(myLook, File(target, "looks/my-made-up.json").readText())
        assertEquals(schedule, File(target, "looks/schedule.json").readText())
        assertEquals(history, File(target, "looks/history.json").readText())

        // The phone side (desktop/ stripped): prefs come from shared_prefs XML, custom Looks/schedule/history from
        // files/looks, and nothing refuses the restore as a non-preference map.
        val phoneSide = withoutDesktop(zip, File(target.parentFile, "w6-looks-phone-${target.name}.zip"))
        val phoneTarget = BackupKit.newDataDir("w6-looks-phone")
        restoreOk(phoneSide, phoneTarget)
        assertEquals(mapOf("basis" to "made-up-look", "seasons_ended" to """["winter-2025"]"""), DesktopBackup.readPrefs(File(phoneTarget, "looks/looks.json")))
        assertEquals(myLook, File(phoneTarget, "looks/my-made-up.json").readText())
        assertEquals(schedule, File(phoneTarget, "looks/schedule.json").readText())
        assertEquals(history, File(phoneTarget, "looks/history.json").readText())
    }

    // ------------------------------------------------------------------ PHONE_KINDS

    @Test fun allNewPhonePreferenceKindsRoundTripXmlAndJson() {
        val dir = BackupKit.newDataDir("w6-kinds")
        val prefs = linkedMapOf(
            "for_you" to mapOf("mix" to "made-up-mix", "seed" to "song-x"),
            "discover" to mapOf("week:2026-50" to "2026-W50", "offered:s1" to "true", "tried:s1" to "1700000000000", "other" to "text"),
            "episode_progress" to mapOf("episode-1" to "12000"),
            "lyric_offsets" to mapOf("song-1" to "-250", "song-2" to "400"),
            "lyrics_choice" to mapOf("song-1" to "LRCLIB"),
            "lyrics_search_as" to mapOf("song-1" to "title"),
            "lyrics_word_shift" to mapOf("song-1" to "100"),
            "romanize_songs" to mapOf("song-1" to "false", "song-2" to "true"),
            "video_sync" to mapOf("song-1|vid-1" to "250", "x:song-1|vid-1" to "1700000000000"),
            "local_album_tags" to mapOf("album-1" to "true"),
            "local_lengths" to mapOf("song-1" to "180000"),
            "local_no_art" to mapOf("song-1" to "true", "song-2" to "false", "song-3@" to "1700000000000"),
            "youtube_live" to mapOf(
                "on" to "true",
                "snapshot" to """{"items":[]}""",
                "sent" to """["vid-1","vid-2"]""",
                "guard_failures" to "3",
                "guard_paused_until" to "1700000000000",
            ),
            "snoozed_tracks" to mapOf("song-1" to "1700000000000"),
            "snooze_play_counts" to mapOf("song-1" to "2"),
            "home_cards" to mapOf("recap_dismissed" to "2026-12"),
            "milestones" to mapOf(
                "since" to "1700000000000",
                "seen" to """["m1","m2"]""",
                "looked" to "1700000000001",
                "looked_day" to "20400",
            ),
            "blend" to mapOf("who" to "friend-1", "name" to "Made-up Friend", "both:friend-1" to "true"),
            "song_metadata" to mapOf("song-1" to """{"explicit":false}"""),
            "playlist_added" to mapOf("PL1" to "1700000000002"),
            "liked_playlist" to mapOf("id" to "PL1", "title" to "Liked", "synced_at" to "1700000000003", "ids" to """["s1","s2"]"""),
            "recent_collections" to mapOf("albums" to """["MPREb_1"]"""),
            "language" to mapOf("tag" to "es", "restart_at" to "1700000000004"),
        )
        prefs.forEach { (name, values) ->
            put(dir, "prefs/$name.json", Json.encodeToString(MapSerializer(String.serializer(), String.serializer()), values))
        }
        val parts = BackupKit.ALL + setOf(BackupPart.SCANS, BackupPart.DOWNLOADS)
        val zip = File(dir.parentFile, "w6-kinds-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, parts)

        prefs.forEach { (name, values) ->
            val kinds = DesktopParts.PHONE_KINDS.getValue(name)
            val xml = prefXml(zip, name)
            val expected = AndroidPrefs.fromDesktop(values, kinds)
            assertEquals("all values of $name are valid for its kinds", values.keys, expected.keys)
            assertEquals("$name XML values and kinds", expected, xml)
        }
        // Spot checks of the mixed-kind files.
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "discover")["tried:s1"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "discover")["week:2026-50"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "lyric_offsets")["song-1"]?.kind)
        assertEquals(AndroidPrefs.Kind.BOOLEAN, prefXml(zip, "local_no_art")["song-1"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "local_no_art")["song-3@"]?.kind)
        assertEquals(AndroidPrefs.Kind.BOOLEAN, prefXml(zip, "youtube_live")["on"]?.kind)
        assertEquals(AndroidPrefs.Kind.SET, prefXml(zip, "youtube_live")["sent"]?.kind)
        assertEquals(AndroidPrefs.Kind.INT, prefXml(zip, "youtube_live")["guard_failures"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "youtube_live")["guard_paused_until"]?.kind)
        assertEquals(AndroidPrefs.Kind.BOOLEAN, prefXml(zip, "blend")["both:friend-1"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "blend")["name"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "liked_playlist")["synced_at"]?.kind)
        assertEquals(AndroidPrefs.Kind.SET, prefXml(zip, "liked_playlist")["ids"]?.kind)
        assertEquals(AndroidPrefs.Kind.INT, prefXml(zip, "snooze_play_counts")["song-1"]?.kind)
        assertEquals(AndroidPrefs.Kind.SET, prefXml(zip, "milestones")["seen"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "milestones")["looked_day"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "language")["restart_at"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "language")["tag"]?.kind)

        // The phone-side restore maps every XML back to the desktop's JSON text, value for value.
        val phoneSide = withoutDesktop(zip, File(dir.parentFile, "w6-kinds-phone-${dir.name}.zip"))
        val restored = BackupKit.newDataDir("w6-kinds-restored")
        restoreOk(phoneSide, restored)
        prefs.forEach { (name, values) ->
            assertEquals("$name JSON after round trip", values, DesktopBackup.readPrefs(File(restored, "prefs/$name.json")))
        }
    }

    // ------------------------------------------------------------------ shared state round trips

    @Test fun desktopStateTravelsToThePhoneSideAndBackAndBackToThePhone() {
        val dir = BackupKit.newDataDir("w6-shared")
        put(dir, "prefs/video_sync.json", """{"song-1|vid-1":"250"}""")
        put(dir, "prefs/home_cards.json", """{"recap_dismissed":"2026-12"}""")
        put(dir, "prefs/milestones.json", """{"since":"1700000000000","seen":"[\"m1\"]","looked":"1700000000001","looked_day":"20400"}""")
        put(dir, "prefs/language.json", """{"tag":"es","restart_at":"1700000000002"}""")
        put(dir, "prefs/imports.json", """{"teach":"true","count_spotify":"true","last_import_spotify":"1700000000003"}""")
        put(dir, "imports/library.json", """{"playlists":[{"id":"PL1","title":"Imported"}]}""")
        put(dir, "library/rss-shows.json", """{"shows":[{"id":"feed-1"}]}""")
        put(dir, "library/playlist-mirrors.json", """{"accounts":{"acc-1":{"mirrors":{}}}}""")
        put(dir, "soundproof/dump_index.tsv", "artist-a\t1\thuman\n")
        put(dir, "soundproof/rpc_cache.json", """{"artist-a":{"tug":3}}""")
        // Desktop-only state: uploads, downloads/video indices, local index/art, Spotify shelf, Replay notices.
        put(dir, "uploads.json", """{"account":"acc","songs":[],"albums":[],"artists":[]}""")
        put(dir, "prefs/uploads.json", """{"last_checked":"1700000000004"}""")
        put(dir, "local_files.json", """{"songs":[]}""")
        putBytes(dir, "local_art/cover-1.jpg", byteArrayOf(1, 2, 3))
        put(dir, "spotify/shelf.json", """[{"id":"sp:1","title":"Shelf"}]""")
        put(dir, "replay_notices.json", """{"told_rewind_year":"2026","told_recap_month":"2026-12"}""")
        put(dir, "downloads.json", """{"s1":{"state":"DONE"}}""")
        putBytes(dir, "downloads/song-1.webm", byteArrayOf(4, 5, 6))
        put(dir, "video/downloads.json", """{"vid-1":{"file":"clip.mp4"}}""")
        putBytes(dir, "video/offline/clip.mp4", byteArrayOf(7, 8))

        val parts = setOf(BackupPart.SETTINGS, BackupPart.LIBRARY, BackupPart.HISTORY, BackupPart.DOWNLOADS, BackupPart.SCANS)
        val zip = File(dir.parentFile, "w6-shared-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, parts)
        val entries = BackupKit.entries(zip)
        // Phone-facing entries.
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "250"), prefXml(zip, "video_sync")["song-1|vid-1"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.STRING, "2026-12"), prefXml(zip, "home_cards")["recap_dismissed"])
        val ms = prefXml(zip, "milestones")
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000000"), ms["since"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.SET, set = listOf("m1")), ms["seen"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "20400"), ms["looked_day"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000002"), prefXml(zip, "language")["restart_at"])
        assertEquals("""{"playlists":[{"id":"PL1","title":"Imported"}]}""", entryText(zip, "files/imports/library.json"))
        assertEquals("""{"shows":[{"id":"feed-1"}]}""", entryText(zip, "files/library/rss-shows.json"))
        assertEquals("""{"accounts":{"acc-1":{"mirrors":{}}}}""", entryText(zip, "files/library/playlist-mirrors.json"))
        assertEquals("artist-a\t1\thuman\n", entryText(zip, "files/soundproof/dump_index.tsv"))
        // Desktop own entries.
        for (name in listOf(
            "desktop/uploads.json", "desktop/prefs/uploads.json", "desktop/local_files.json", "desktop/local_art/cover-1.jpg",
            "desktop/spotify/shelf.json", "desktop/replay_notices.json", "desktop/downloads.json", "desktop/downloads/song-1.webm",
            "desktop/video/downloads.json", "desktop/video/offline/clip.mp4", "desktop/imports/library.json",
            "desktop/soundproof/dump_index.tsv", "desktop/prefs/milestones.json", "desktop/prefs/video_sync.json",
        )) assertNotNull(name, entries[name])

        // Full desktop restore brings all own and live state back exactly.
        val full = BackupKit.newDataDir("w6-shared-full")
        restoreOk(zip, full)
        assertEquals(DesktopBackup.readPrefs(File(dir, "prefs/video_sync.json")), DesktopBackup.readPrefs(File(full, "prefs/video_sync.json")))
        assertEquals(DesktopBackup.readPrefs(File(dir, "prefs/milestones.json")), DesktopBackup.readPrefs(File(full, "prefs/milestones.json")))
        for (rel in listOf(
            "imports/library.json", "library/rss-shows.json", "library/playlist-mirrors.json", "soundproof/dump_index.tsv",
            "soundproof/rpc_cache.json", "uploads.json", "prefs/uploads.json", "local_files.json", "spotify/shelf.json",
            "replay_notices.json", "downloads.json", "video/downloads.json",
        )) assertEquals(rel, File(dir, rel).readText(), File(full, rel).readText())
        assertTrue(File(full, "local_art/cover-1.jpg").readBytes().contentEquals(byteArrayOf(1, 2, 3)))
        assertTrue(File(full, "downloads/song-1.webm").readBytes().contentEquals(byteArrayOf(4, 5, 6)))
        assertTrue(File(full, "video/offline/clip.mp4").readBytes().contentEquals(byteArrayOf(7, 8)))

        // The phone side (desktop/ stripped): the shared state lands where the desktop reads it from the phone's files.
        val phoneSide = withoutDesktop(zip, File(full.parentFile, "w6-shared-phone-${full.name}.zip"))
        val phoneTarget = BackupKit.newDataDir("w6-shared-phone")
        restoreOk(phoneSide, phoneTarget)
        assertEquals(mapOf("song-1|vid-1" to "250"), DesktopBackup.readPrefs(File(phoneTarget, "prefs/video_sync.json")))
        assertEquals(mapOf("recap_dismissed" to "2026-12"), DesktopBackup.readPrefs(File(phoneTarget, "prefs/home_cards.json")))
        assertEquals(
            mapOf("since" to "1700000000000", "seen" to """["m1"]""", "looked" to "1700000000001", "looked_day" to "20400"),
            DesktopBackup.readPrefs(File(phoneTarget, "prefs/milestones.json")),
        )
        assertEquals(mapOf("tag" to "es", "restart_at" to "1700000000002"), DesktopBackup.readPrefs(File(phoneTarget, "prefs/language.json")))
        assertEquals(entryText(zip, "files/imports/library.json"), File(phoneTarget, "imports/library.json").readText())
        assertEquals(entryText(zip, "files/library/rss-shows.json"), File(phoneTarget, "library/rss-shows.json").readText())
        assertEquals(entryText(zip, "files/library/playlist-mirrors.json"), File(phoneTarget, "library/playlist-mirrors.json").readText())
        assertEquals("artist-a\t1\thuman\n", File(phoneTarget, "soundproof/dump_index.tsv").readText())
    }

    @Test fun phoneSharedStateAndDownloadsGoToDesktopAndBackToThePhone() {
        val work = BackupKit.newDataDir("w6-phone-work")
        fun xml(body: String) = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n$body</map>\n"
        val phoneZip = BackupKit.zip(
            File(work, "w6-phone.zip"),
            "prism-backup.json" to """{"format":2,"app":"com.prism.music","parts":["SETTINGS","LIBRARY","HISTORY","DOWNLOADS"],"withDownloads":true,"scans":1,"downloads":[]}""".toByteArray(),
            "settings.json" to """{"made_up":"s:phone"}""".toByteArray(),
            "shared_prefs/video_sync.xml" to xml("    <long name=\"song-1|vid-1\" value=\"321\" />\n").toByteArray(),
            "shared_prefs/home_cards.xml" to xml("    <string name=\"recap_dismissed\">2026-11</string>\n").toByteArray(),
            "shared_prefs/milestones.xml" to xml(
                "    <long name=\"since\" value=\"1700000000000\" />\n" +
                    "    <set name=\"seen\">\n        <string>m1</string>\n    </set>\n" +
                    "    <long name=\"looked\" value=\"1700000000001\" />\n" +
                    "    <long name=\"looked_day\" value=\"20400\" />\n",
            ).toByteArray(),
            "shared_prefs/language.xml" to xml(
                "    <string name=\"tag\">es</string>\n    <long name=\"restart_at\" value=\"1700000000999\" />\n",
            ).toByteArray(),
            "shared_prefs/download_skips.xml" to xml("    <boolean name=\"skip-1\" value=\"true\" />\n").toByteArray(),
            "shared_prefs/download_failures.xml" to xml("    <string name=\"song-1\">made-up failure</string>\n").toByteArray(),
            "shared_prefs/lossless_alac.xml" to xml("    <boolean name=\"song-1\" value=\"true\" />\n").toByteArray(),
            "shared_prefs/sing_instrumental.xml" to xml("    <string name=\"song-1\">original</string>\n").toByteArray(),
            "shared_prefs/download_formats.xml" to xml("    <string name=\"song-1\">251|500|abc</string>\n").toByteArray(),
            "shared_prefs/recap.xml" to xml("    <string name=\"told\">2026-10</string>\n").toByteArray(),
            "shared_prefs/rewind.xml" to xml("    <string name=\"year\">2025</string>\n").toByteArray(),
            "files/imports/library.json" to """{"playlists":[{"id":"PL1"}]}""".toByteArray(),
            "files/library/rss-shows.json" to """{"shows":[{"id":"feed-1"}]}""".toByteArray(),
            "files/library/playlist-mirrors.json" to """{"accounts":{}}""".toByteArray(),
            "files/soundproof/dump_index.tsv" to "artist-a\t1\thuman\n".toByteArray(),
            "files/downloads/0/1.0.1.v3.exo" to byteArrayOf(1, 2, 3, 4),
            "files/downloads/extra.bin" to byteArrayOf(5, 6),
            "files/canvas_saved/cover.mp4" to byteArrayOf(7, 8, 9),
        )
        val pc = BackupKit.newDataDir("w6-phone-pc")
        restoreOk(phoneZip, pc)
        // Shared state landed live.
        assertEquals(mapOf("song-1|vid-1" to "321"), DesktopBackup.readPrefs(File(pc, "prefs/video_sync.json")))
        assertEquals(mapOf("recap_dismissed" to "2026-11"), DesktopBackup.readPrefs(File(pc, "prefs/home_cards.json")))
        assertEquals(
            mapOf("since" to "1700000000000", "seen" to """["m1"]""", "looked" to "1700000000001", "looked_day" to "20400"),
            DesktopBackup.readPrefs(File(pc, "prefs/milestones.json")),
        )
        assertEquals(mapOf("tag" to "es", "restart_at" to "1700000000999"), DesktopBackup.readPrefs(File(pc, "prefs/language.json")))
        assertEquals("true", DesktopBackup.readPrefs(File(pc, "prefs/download_skips.json"))!!["skip-1"])
        assertEquals("""{"playlists":[{"id":"PL1"}]}""", File(pc, "imports/library.json").readText())
        assertEquals("""{"shows":[{"id":"feed-1"}]}""", File(pc, "library/rss-shows.json").readText())
        assertEquals("""{"accounts":{}}""", File(pc, "library/playlist-mirrors.json").readText())
        assertEquals("artist-a\t1\thuman\n", File(pc, "soundproof/dump_index.tsv").readText())
        // Phone Downloads files and non-desktop prefs stayed under phone/ for the round trip.
        assertTrue(File(pc, "phone/files/downloads/0/1.0.1.v3.exo").readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)))
        assertTrue(File(pc, "phone/files/downloads/extra.bin").readBytes().contentEquals(byteArrayOf(5, 6)))
        assertTrue(File(pc, "phone/files/canvas_saved/cover.mp4").readBytes().contentEquals(byteArrayOf(7, 8, 9)))
        assertEquals(
            "made-up failure",
            AndroidPrefs.read(File(pc, "phone/shared_prefs/download_failures.xml").inputStream())["song-1"]?.text,
        )
        assertTrue(File(pc, "phone/shared_prefs/lossless_alac.xml").isFile)
        assertTrue(File(pc, "phone/shared_prefs/sing_instrumental.xml").isFile)
        assertTrue(File(pc, "phone/shared_prefs/download_formats.xml").isFile)
        assertTrue(File(pc, "phone/shared_prefs/recap.xml").isFile)
        assertTrue(File(pc, "phone/shared_prefs/rewind.xml").isFile)

        // Exporting from the desktop back to the phone restores the phone-side files and typed prefs.
        val back = File(work, "w6-phone-back.zip")
        val parts = setOf(BackupPart.SETTINGS, BackupPart.LIBRARY, BackupPart.HISTORY, BackupPart.DOWNLOADS)
        DesktopBackup(pc, null, DesktopSettings.open(pc)).export(back, parts)
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "321"), prefXml(back, "video_sync")["song-1|vid-1"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.STRING, "2026-11"), prefXml(back, "home_cards")["recap_dismissed"])
        val ms = prefXml(back, "milestones")
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000000"), ms["since"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.SET, set = listOf("m1")), ms["seen"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000001"), ms["looked"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "20400"), ms["looked_day"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000999"), prefXml(back, "language")["restart_at"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.BOOLEAN, "true"), prefXml(back, "download_skips")["skip-1"])
        assertTrue(entryBytes(back, "files/downloads/0/1.0.1.v3.exo").contentEquals(byteArrayOf(1, 2, 3, 4)))
        assertTrue(entryBytes(back, "files/downloads/extra.bin").contentEquals(byteArrayOf(5, 6)))
        assertTrue(entryBytes(back, "files/canvas_saved/cover.mp4").contentEquals(byteArrayOf(7, 8, 9)))
        assertEquals("""{"playlists":[{"id":"PL1"}]}""", entryText(back, "files/imports/library.json"))
        assertEquals("""{"shows":[{"id":"feed-1"}]}""", entryText(back, "files/library/rss-shows.json"))
        assertEquals("""{"accounts":{}}""", entryText(back, "files/library/playlist-mirrors.json"))
        assertEquals("artist-a\t1\thuman\n", entryText(back, "files/soundproof/dump_index.tsv"))
        for (name in listOf("download_failures", "lossless_alac", "sing_instrumental", "download_formats", "recap", "rewind")) {
            assertTrue(name, "shared_prefs/$name.xml" in BackupKit.entries(back))
        }

        // Restoring the desktop-made zip on another computer keeps the phone files under phone/, and never
        // imports/applies the phone's downloads a second time.
        val other = BackupKit.newDataDir("w6-phone-other")
        restoreOk(back, other)
        assertTrue(File(other, "phone/files/downloads/extra.bin").isFile)
        assertFalse(File(other, DownloadImport.FILE).exists())
        assertEquals(mapOf("song-1|vid-1" to "321"), DesktopBackup.readPrefs(File(other, "prefs/video_sync.json")))
        assertEquals("""{"playlists":[{"id":"PL1"}]}""", File(other, "imports/library.json").readText())
    }

    // ------------------------------------------------------------------ restore safety

    @Test fun aPhoneBackupLeavesDesktopPreferenceFilesItDoesNotContain() {
        val dir = BackupKit.newDataDir("w6-keep-prefs")
        val keep = linkedMapOf(
            "prefs/language.json" to """{"tag":"fr"}""",
            "prefs/sleep_timer.json" to """{"minutes":"30"}""",
            "prefs/milestones.json" to """{"since":"1700000000000","seen":"[\"m1\"]","looked":"1","looked_day":"2"}""",
            "prefs/discover.json" to """{"week_z":"2026-01"}""",
            "prefs/local_folders.json" to """{"folder":"D:\\Music"}""",
            "looks/looks.json" to """{"basis":"desktop-look"}""",
            "canvas/canvas_saved.json" to """{"ids":"[\"keep\"]"}""",
        )
        keep.forEach { (rel, text) -> put(dir, rel, text) }
        val phone = BackupKit.zip(
            File(dir.parentFile, "w6-keep-prefs-phone.zip"),
            "prism-backup.json" to """{"format":2,"app":"com.prism.music","parts":["SETTINGS","LIBRARY","HISTORY"],"scans":1}""".toByteArray(),
            "shared_prefs/exclusions.xml" to """<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><string name="artists">[{"id":"UCphone"}]</string></map>""".toByteArray(),
        )
        restoreOk(phone, dir)
        // The phone's own pref file replaced the desktop's.
        assertEquals(mapOf("artists" to """[{"id":"UCphone"}]"""), DesktopBackup.readPrefs(File(dir, "prefs/exclusions.json")))
        // Every desktop pref the phone backup didn't carry stays exactly as it was.
        keep.forEach { (rel, text) ->
            if (rel == "prefs/discover.json" || rel == "prefs/language.json" || rel == "prefs/sleep_timer.json" ||
                rel == "prefs/milestones.json" || rel == "looks/looks.json" || rel == "canvas/canvas_saved.json"
            ) {
                assertEquals(rel, text, File(dir, rel).readText())
            }
        }
        assertEquals("""{"folder":"D:\\Music"}""", File(dir, "prefs/local_folders.json").readText())
    }

    // ------------------------------------------------------------------ library / scan tables

    private fun clip(songId: String, videoId: String) = CanvasClipEntity(
        songId = songId, videoId = videoId, why = "", videoType = null, height = 720, itag = 0,
        startMs = 0, endMs = 1000, cropX = 0.5f, barLeft = 0f, barTop = 0f, barRight = 0f, barBottom = 0f,
        windows = "", refined = true, picked = true, rejectedVideos = "", prefer = null, checkedAt = 5,
    )

    private fun seedDb(dir: File, prefix: String, songId: String, playAt: Long) {
        dir.mkdirs()
        DesktopDatabase.open(File(dir, "prism.db")).use { db ->
            db.write { r ->
                r.songs().upsert(BackupKit.song(songId, "Song $prefix"))
                r.plays().insert(PlayEventEntity(songId = songId, timestamp = playAt, playedMs = 1_000))
                r.backup().putTags(listOf(SongTagEntity("Tag-$prefix", songId, 10)))
                r.backup().putTransitions(listOf(TransitionEntity("PL-$prefix", songId, songId, 1, 2, 3, "style", false, 5)))
                r.backup().putBlends(listOf(BlendEntity("who-$prefix", "Name $prefix", "c", "m", 1, 2)))
                r.backup().putVideoSongs(listOf(VideoSongEntity("vid-$prefix", songId, null, 3)))
                r.vocabBookmarks().put(
                    VocabBookmarkEntity(id = "voc-$prefix", lemma = "lemma-$prefix", surface = "s", reading = "r", meaning = "m", createdAt = 10),
                )
                r.canvasClips().put(clip(songId, "vid-$prefix"))
                r.analysis().putVote(SleepVoteEntity(songId, if (prefix == "src") 2 else 1, 10))
                r.analysis().putSignal(SongSignalEntity(songId, if (prefix == "src") 2 else 1, 0, 0, 10))
                r.lyrics().put(LyricsEntity(songId, "LRCLIB", true, "lyric-$prefix", 1))
            }
        }
    }

    private fun rows(db: File, sql: String): List<String> = TestDatabases.peek(db) {
        prepare(sql).use { st ->
            buildList {
                while (st.step()) add((0 until st.getColumnCount()).joinToString("|") { i -> if (st.isNull(i)) "null" else st.getText(i) })
            }
        }
    }

    @Test fun libraryEntriesIncludeVocabAndCanvasAndSplitByPart() {
        val src = BackupKit.newDataDir("w6-lib-src")
        seedDb(src, "src", "src-song", 100)
        val db = DesktopDatabase.open(File(src, "prism.db"))
        try {
            val libraryZip = File(src.parentFile, "w6-lib-only.zip")
            DesktopBackup(src, db, BackupKit.settingsWithChoices(src)).export(libraryZip, setOf(BackupPart.LIBRARY))
            val entries = BackupKit.entries(libraryZip)
            for (name in listOf(
                BackupLibrary.TAGS_ENTRY, BackupLibrary.TRANSITIONS_ENTRY, BackupLibrary.BLENDS_ENTRY,
                BackupLibrary.VIDEO_SONGS_ENTRY, BackupLibrary.VOCAB_BOOKMARKS_ENTRY, BackupLibrary.CANVAS_CLIPS_ENTRY,
            )) assertNotNull(name, entries[name])
            assertNull("library-only has no database", entries[PhoneBackup.DB_ENTRY])
            assertEquals(
                listOf("voc-src"),
                BackupLibrary.vocabBookmarks(entryText(libraryZip, BackupLibrary.VOCAB_BOOKMARKS_ENTRY)).map { it.id },
            )
            assertEquals(
                listOf("src-song|vid-src"),
                BackupLibrary.canvasClips(entryText(libraryZip, BackupLibrary.CANVAS_CLIPS_ENTRY)).map { "${it.songId}|${it.videoId}" },
            )
            assertEquals(
                listOf("vid-src"),
                BackupLibrary.videoSongs(entryText(libraryZip, BackupLibrary.VIDEO_SONGS_ENTRY)).map { it.videoId },
            )

            val historyZip = File(src.parentFile, "w6-lib-history.zip")
            DesktopBackup(src, db, BackupKit.settingsWithChoices(src)).export(historyZip, setOf(BackupPart.HISTORY))
            val scansZip = File(src.parentFile, "w6-lib-scans.zip")
            DesktopBackup(src, db, BackupKit.settingsWithChoices(src)).export(scansZip, setOf(BackupPart.SCANS))
            val scansEntries = BackupKit.entries(scansZip)
            assertFalse(BackupLibrary.VOCAB_BOOKMARKS_ENTRY in scansEntries)
            assertFalse(BackupLibrary.CANVAS_CLIPS_ENTRY in scansEntries)
            assertFalse(BackupLibrary.TAGS_ENTRY in scansEntries)
            // Scans-only strip excludes vocabulary, Canvas and tags from its database copy.
            val scansDb = File(src.parentFile, "w6-scans-db")
            scansDb.writeBytes(entryBytes(scansZip, PhoneBackup.DB_ENTRY))
            assertEquals(listOf("0"), rows(scansDb, "SELECT COUNT(*) FROM vocab_bookmarks"))
            assertEquals(listOf("0"), rows(scansDb, "SELECT COUNT(*) FROM canvas_clips"))
            assertEquals(listOf("0"), rows(scansDb, "SELECT COUNT(*) FROM song_tags"))
            assertEquals(listOf("1"), rows(scansDb, "SELECT COUNT(*) FROM sleep_votes"))
            assertEquals(listOf("1"), rows(scansDb, "SELECT COUNT(*) FROM song_signals"))
            assertEquals(listOf("1"), rows(scansDb, "SELECT COUNT(*) FROM lyrics"))

            // History-only: destination plays replaced, destination library rows and scan rows preserved.
            val historyTarget = BackupKit.newDataDir("w6-lib-history-target")
            seedDb(historyTarget, "dst", "dst-song", 900)
            restoreOk(historyZip, historyTarget)
            val hDb = File(historyTarget, "prism.db")
            assertEquals(listOf("src-song"), rows(hDb, "SELECT songId FROM play_events ORDER BY timestamp"))
            assertEquals(listOf("Tag-dst|dst-song"), rows(hDb, "SELECT tag, songId FROM song_tags ORDER BY tag"))
            assertEquals(listOf("PL-dst"), rows(hDb, "SELECT playlistId FROM transitions"))
            assertEquals(listOf("who-dst"), rows(hDb, "SELECT friendWho FROM blends"))
            assertEquals(listOf("vid-dst"), rows(hDb, "SELECT videoId FROM video_songs"))
            assertEquals(listOf("voc-dst"), rows(hDb, "SELECT id FROM vocab_bookmarks"))
            assertEquals(listOf("dst-song|vid-dst"), rows(hDb, "SELECT songId, videoId FROM canvas_clips"))
            assertEquals(listOf("dst-song|1"), rows(hDb, "SELECT songId, vote FROM sleep_votes"))
            assertEquals(listOf("dst-song|1"), rows(hDb, "SELECT songId, queued FROM song_signals"))
            assertEquals(listOf("lyric-dst"), rows(hDb, "SELECT content FROM lyrics"))

            // Scans-only: destination scan tables (sleep_votes/song_signals/lyrics) replaced, destination library kept.
            val scansTarget = BackupKit.newDataDir("w6-lib-scans-target")
            seedDb(scansTarget, "dst", "dst-song", 900)
            restoreOk(scansZip, scansTarget)
            val sDb = File(scansTarget, "prism.db")
            assertEquals(listOf("dst-song"), rows(sDb, "SELECT songId FROM play_events ORDER BY timestamp"))
            assertEquals(listOf("Tag-dst|dst-song"), rows(sDb, "SELECT tag, songId FROM song_tags ORDER BY tag"))
            assertEquals(listOf("vid-dst"), rows(sDb, "SELECT videoId FROM video_songs"))
            assertEquals(listOf("voc-dst"), rows(sDb, "SELECT id FROM vocab_bookmarks"))
            assertEquals(listOf("dst-song|vid-dst"), rows(sDb, "SELECT songId, videoId FROM canvas_clips"))
            assertEquals(listOf("src-song|2"), rows(sDb, "SELECT songId, vote FROM sleep_votes"))
            assertEquals(listOf("src-song|2"), rows(sDb, "SELECT songId, queued FROM song_signals"))
            assertEquals(listOf("lyric-src"), rows(sDb, "SELECT content FROM lyrics"))

            // Library-only: destination library rows (including vocabulary and Canvas) replaced; plays and scans stay.
            val libTarget = BackupKit.newDataDir("w6-lib-only-target")
            seedDb(libTarget, "dst", "dst-song", 900)
            restoreOk(libraryZip, libTarget)
            val lDb = File(libTarget, "prism.db")
            assertEquals(listOf("dst-song"), rows(lDb, "SELECT songId FROM play_events ORDER BY timestamp"))
            assertEquals(listOf("Tag-src|src-song"), rows(lDb, "SELECT tag, songId FROM song_tags ORDER BY tag"))
            assertEquals(listOf("PL-src"), rows(lDb, "SELECT playlistId FROM transitions"))
            assertEquals(listOf("who-src"), rows(lDb, "SELECT friendWho FROM blends"))
            assertEquals(listOf("vid-src"), rows(lDb, "SELECT videoId FROM video_songs"))
            assertEquals(listOf("voc-src"), rows(lDb, "SELECT id FROM vocab_bookmarks"))
            assertEquals(listOf("src-song|vid-src"), rows(lDb, "SELECT songId, videoId FROM canvas_clips"))
            assertEquals(listOf("dst-song|1"), rows(lDb, "SELECT songId, vote FROM sleep_votes"))
            assertEquals(listOf("lyric-dst"), rows(lDb, "SELECT content FROM lyrics"))
        } finally {
            db.close()
        }
    }

    @Test fun hasLibraryCountsAnalysisVocabularyAndCanvasRows() {
        fun check(name: String, create: suspend (com.prism.music.data.db.PrismDatabase) -> Unit) {
            val dir = BackupKit.newDataDir("w6-haslib-$name")
            DesktopDatabase.open(File(dir, "prism.db")).use { db ->
                assertFalse("$name: empty database", runBlocking { db.hasLibrary() })
                db.write { r -> create(r) }
                assertTrue("$name: rows count as a library", runBlocking { db.hasLibrary() })
            }
        }
        check("sleep-vote") { r -> r.analysis().putVote(SleepVoteEntity("song-1", 1, 10)) }
        check("vocab") { r ->
            r.vocabBookmarks().put(VocabBookmarkEntity(id = "v1", lemma = "l", surface = "s", reading = "r", meaning = "m", createdAt = 1))
        }
        check("canvas") { r -> r.canvasClips().put(clip("song-1", "vid-1")) }
        check("lyrics") { r ->
            r.lyrics().put(LyricsEntity("song-1", "LRCLIB", true, "line", 1))
        }
    }

    // ------------------------------------------------------------------ dedup journal

    @Test fun aDedupDatabaseWithAJournalRestoresAndFoldsIt() {
        val work = BackupKit.newDataDir("w6-dedup-work")
        val source = File(work, "prism_dedup.db")
        val seeded = DesktopDedupDatabase.open(source)
        try {
            runBlocking { DedupStore(seeded.dao()).setPin("pin-1", true, 4L) }
        } finally {
            seeded.close()
        }
        // Fold any log from Room into the main file, then leave a real (non-hot, PERSIST-mode) rollback journal beside
        // the database with a second committed pin in it.
        val c = BundledSQLiteDriver().open(source.absolutePath)
        try {
            c.prepare("PRAGMA wal_checkpoint(TRUNCATE)").use { it.step() }
            c.prepare("PRAGMA journal_mode=DELETE").use { it.step() }
            c.prepare("PRAGMA journal_mode=PERSIST").use { it.step() }
            c.prepare("INSERT OR REPLACE INTO dedup_pins (songId, at) VALUES ('pin-2', 5)").use { it.step() }
        } finally {
            c.close()
        }
        val journal = File(source.path + "-journal")
        assertTrue("SQLite left a journal beside the dedup database", journal.isFile && journal.length() > 0L)

        val zip = BackupKit.zip(
            File(work, "w6-dedup.zip"),
            "prism-backup.json" to """{"format":2,"app":"com.prism.music","parts":["HISTORY"],"scans":1}""".toByteArray(),
            PhoneBackup.DEDUP_DB_ENTRY to source.readBytes(),
            PhoneBackup.DEDUP_JOURNAL_ENTRY to journal.readBytes(),
        )
        val data = BackupKit.newDataDir("w6-dedup-restore")
        val r = BackupKit.restore(zip, data)
        assertTrue("restored: $r", r is PendingRestore.Result.Done)
        assertFalse("the journal was folded and removed", File(data, "prism_dedup.db-journal").exists())
        val restored = DesktopDedupDatabase.open(File(data, "prism_dedup.db"))
        try {
            val pins = runBlocking { DedupStore(restored.dao()).pins() }
            assertEquals(listOf("pin-1", "pin-2"), pins.sorted())
        } finally {
            restored.close()
        }
    }

    // ------------------------------------------------------------------ legacy whole backup settings store

    @Test fun aLegacyWholeBackupSettingsStoreRestoresItsNonSecretPreferences() {
        val work = BackupKit.newDataDir("w6-legacy-work")
        val pb = File(work, "prism_settings.preferences_pb")
        val prefs = androidx.datastore.preferences.core.mutablePreferencesOf(
            androidx.datastore.preferences.core.stringPreferencesKey("theme_mode") to "DARK",
            androidx.datastore.preferences.core.booleanPreferencesKey("pure_black") to true,
        ).toPreferences()
        val sink = pb.sink().buffer()
        runBlocking { androidx.datastore.preferences.core.PreferencesSerializer.writeTo(prefs, sink) }
        sink.flush()
        sink.close()
        val zip = BackupKit.zip(
            File(work, "w6-legacy.zip"),
            PhoneBackup.MANIFEST to """{"format":1,"app":"com.prism.music"}""".toByteArray(),
            "files/datastore/prism_settings.preferences_pb" to pb.readBytes(),
        )
        val target = BackupKit.newDataDir("w6-legacy-target")
        val r = BackupKit.restore(zip, target)
        assertTrue("legacy whole backup restored: $r", r is PendingRestore.Result.Done)
        assertNull("the store file's sign-in is never taken", (r as PendingRestore.Result.Done).accounts)
        val settings = runBlocking { DesktopSettings.open(target).forBackup(settings = true, accounts = false) }
        assertEquals("s:DARK", settings["theme_mode"])
        assertEquals("b:true", settings["pure_black"])
    }
}
