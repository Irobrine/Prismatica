package desktop.data.backup

import desktop.data.ArtistPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Wave 5's preference, account and desktop-own mappings in backups (both desktop-made and phone backups). */
class BackupWave5MappingsTest {
    private fun withoutDesktop(zip: File, out: File): File {
        val entries = BackupKit.entries(zip).filterKeys { !it.startsWith("${DesktopBackup.DESKTOP}/") }
            .map { (name, bytes) -> name to bytes.toByteArray() }
        return BackupKit.zip(out, *entries.toTypedArray())
    }

    private fun restoredFromPhoneSide(zip: File): File {
        val dir = BackupKit.newDataDir("w5-restored")
        val phoneSide = withoutDesktop(zip, File(dir.parentFile, "w5-phone-${dir.name}.zip"))
        val r = BackupKit.restore(phoneSide, dir)
        assertTrue("restored: $r", r is PendingRestore.Result.Done)
        return dir
    }

    private fun prefXml(zip: File, name: String): Map<String, AndroidPrefs.Value> =
        AndroidPrefs.read(BackupKit.entries(zip).getValue("shared_prefs/$name.xml").toByteArray().inputStream())

    @Test
    fun wave5PrefsGoOutWithPhoneKindsAndRestore() {
        val dir = BackupKit.newDataDir("w5-prefs")
        fun put(rel: String, text: String) = File(dir, rel).also { it.parentFile.mkdirs(); it.writeText(text) }
        put("prefs/artist_prefs.json", """{"favorites":"[{\"id\":\"UCstar\",\"name\":\"Star\",\"at\":7}]","sig:UCstar":"bold","col:UCstar":"16711680","stars_repaired_182":"true"}""")
        put("prefs/library_order.json", """{"playlists":"PL1\nPL2","pinned":"folder:F1","albums:first_seen":"a\t10"}""")
        put("prefs/search.json", """{"q":"made-up query"}""")
        put("prefs/custom_genre_playlists.json", """{"list":"[]"}""")
        put("prefs/genre_catalog.json", """{"mb_genres_v1":"Rock\nPop","mb_genres_fetched_at":"1700000000000"}""")
        put("prefs/soundproof_local.json", """{"made-up artist":"white"}""")
        put("prefs/soundproof_meta.json", """{"last_sync_ms":"1700000000001","last_full_sync_ms":"1700000000002","artist_count":"42"}""")
        put("prefs/download_standins.json", """{"vid1":"song1"}""")
        put("prefs/download_removed_by_you.json", """{"song1":"true"}""")
        put("prefs/download_sound_from.json", """{"song1":"vid1"}""")
        put("prefs/lossless_links.json", """{"file1":"{\"id\":\"song1\"}"}""")
        put("prefs/lossless_misses.json", """{"file1":"1700000000003"}""")
        put("prefs/lossless_hidden.json", """{"song1":"true"}""")
        put("prefs/smart_downloads.json", """{"last_run":"1700000000004","last_added":"1700000000005"}""")
        put("prefs/language.json", """{"tag":"es"}""")
        put("canvas/canvas_saved.json", """{"ids":"[\"song1\"]","albums":"[\"MPREb_1\"]","downloads":"[\"video1\"]"}""")
        put("canvas/canvas_hidden.json", """{"ids":"[\"song2\"]","loops":"[\"song3\"]","spotify":"[\"song4\"]"}""")

        val zip = File(dir.parentFile, "w5-prefs-${dir.name}.zip")
        val parts = setOf(BackupPart.SETTINGS, BackupPart.LIBRARY, BackupPart.HISTORY, BackupPart.DOWNLOADS)
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, parts)

        val artist = prefXml(zip, "artist_prefs")
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.STRING, "bold"), artist["sig:UCstar"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.INT, "16711680"), artist["col:UCstar"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.BOOLEAN, "true"), artist["stars_repaired_182"])
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "library_order")["playlists"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "search")["q"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "custom_genre_playlists")["list"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "genre_catalog")["mb_genres_fetched_at"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "soundproof_local")["made-up artist"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "soundproof_meta")["last_sync_ms"]?.kind)
        assertEquals(AndroidPrefs.Kind.INT, prefXml(zip, "soundproof_meta")["artist_count"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "download_standins")["vid1"]?.kind)
        assertEquals(AndroidPrefs.Kind.BOOLEAN, prefXml(zip, "download_removed_by_you")["song1"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "download_sound_from")["song1"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "lossless_misses")["file1"]?.kind)
        assertEquals(AndroidPrefs.Kind.BOOLEAN, prefXml(zip, "lossless_hidden")["song1"]?.kind)
        assertEquals(AndroidPrefs.Kind.LONG, prefXml(zip, "smart_downloads")["last_run"]?.kind)
        assertEquals(AndroidPrefs.Kind.STRING, prefXml(zip, "language")["tag"]?.kind)
        assertEquals(AndroidPrefs.Kind.SET, prefXml(zip, "canvas_saved")["ids"]?.kind)
        assertEquals(listOf("song1"), prefXml(zip, "canvas_saved")["ids"]?.set)
        assertEquals(AndroidPrefs.Kind.SET, prefXml(zip, "canvas_hidden")["loops"]?.kind)

        val restored = restoredFromPhoneSide(zip)
        val artistBack = DesktopBackup.readPrefs(File(restored, "prefs/artist_prefs.json"))!!
        assertEquals("true", artistBack["stars_repaired_182"])
        val prefs = ArtistPrefs(restored)
        assertEquals(listOf("UCstar"), prefs.favorites.value.map { it.id })
        assertEquals("bold", prefs.signature("UCstar"))
        assertEquals(16711680, prefs.colors.value["UCstar"])
        assertEquals("1700000000000", DesktopBackup.readPrefs(File(restored, "prefs/genre_catalog.json"))!!["mb_genres_fetched_at"])
        assertEquals("true", DesktopBackup.readPrefs(File(restored, "prefs/download_removed_by_you.json"))!!["song1"])
        assertEquals("1700000000003", DesktopBackup.readPrefs(File(restored, "prefs/lossless_misses.json"))!!["file1"])
        assertEquals("""["song1"]""", DesktopBackup.readPrefs(File(restored, "canvas/canvas_saved.json"))!!["ids"])
        assertEquals("""["song4"]""", DesktopBackup.readPrefs(File(restored, "canvas/canvas_hidden.json"))!!["spotify"])
        // The desktop's own settings/backups keep the same files exact.
        val full = File(dir.parentFile, "w5-full-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(full, parts)
        val target = BackupKit.newDataDir("w5-full-restore")
        assertTrue(BackupKit.restore(full, target) is PendingRestore.Result.Done)
        assertEquals(DesktopBackup.readPrefs(File(dir, "prefs/artist_prefs.json")), DesktopBackup.readPrefs(File(target, "prefs/artist_prefs.json")))
        assertEquals(DesktopBackup.readPrefs(File(dir, "canvas/canvas_saved.json")), DesktopBackup.readPrefs(File(target, "canvas/canvas_saved.json")))
        assertEquals(DesktopBackup.readPrefs(File(dir, "prefs/soundproof_meta.json")), DesktopBackup.readPrefs(File(target, "prefs/soundproof_meta.json")))
    }

    @Test
    fun releaseRadarPrefsTravelWithPhoneKindsAndLegacyRootStaysInOwn() {
        val dir = BackupKit.newDataDir("w5-radar")
        fun put(rel: String, text: String) = File(dir, rel).also { it.parentFile.mkdirs(); it.writeText(text) }
        put(
            "prefs/release_radar.json",
            """{"last_run":"1700000000001","checked":"[\"UC1\",\"UC2\"]","playlist_week":"2027-W01","turn":"2",""" +
                """"page_seen":"1700000000002","dz:artist one":"123","dz_at:artist one":"1700000000003"}""",
        )
        // The old desktop store stays backed up alongside the phone-keyed state.
        put("release_radar.json", """{"releases":[],"schema":2}""")

        val zip = File(dir.parentFile, "w5-radar-${dir.name}.zip")
        val parts = setOf(BackupPart.HISTORY)
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, parts)
        val entries = BackupKit.entries(zip)
        assertNotNull(entries["desktop/prefs/release_radar.json"])
        assertNotNull(entries["desktop/release_radar.json"])

        val xml = prefXml(zip, "release_radar")
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000001"), xml["last_run"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.SET, set = listOf("UC1", "UC2")), xml["checked"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.STRING, "2027-W01"), xml["playlist_week"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.INT, "2"), xml["turn"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000002"), xml["page_seen"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.STRING, "123"), xml["dz:artist one"])
        assertEquals(AndroidPrefs.Value(AndroidPrefs.Kind.LONG, "1700000000003"), xml["dz_at:artist one"])

        // A phone-side restore reads the phone pref file into prefs/release_radar.json.
        val phoneRestored = restoredFromPhoneSide(zip)
        val back = DesktopBackup.readPrefs(File(phoneRestored, "prefs/release_radar.json"))!!
        assertEquals("1700000000001", back["last_run"])
        assertEquals("""["UC1","UC2"]""", back["checked"])
        assertEquals("2027-W01", back["playlist_week"])
        assertEquals("2", back["turn"])
        assertEquals("1700000000002", back["page_seen"])
        assertEquals("123", back["dz:artist one"])
        assertEquals("1700000000003", back["dz_at:artist one"])

        // A full desktop restore keeps both the new prefs state and the legacy root file exact.
        val target = BackupKit.newDataDir("w5-radar-target")
        assertTrue(BackupKit.restore(zip, target) is PendingRestore.Result.Done)
        assertEquals(DesktopBackup.readPrefs(File(dir, "prefs/release_radar.json")), DesktopBackup.readPrefs(File(target, "prefs/release_radar.json")))
        assertEquals(File(dir, "release_radar.json").readText(), File(target, "release_radar.json").readText())
    }

    @Test
    fun prismAccountRestoresButOtherAccountsFilesStayRefused() {
        val dir = BackupKit.newDataDir("w5-account")
        File(dir, "account").mkdirs()
        File(dir, "account/profile.json").writeText("""{"name":"Made-up Listener","createdAt":1}""")
        File(dir, "account/picture.jpg").writeBytes(byteArrayOf(1, 2, 3, 4))
        val zip = File(dir.parentFile, "w5-account-${dir.name}.zip")
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, BackupKit.ALL)
        val entries = BackupKit.entries(zip)
        assertNotNull(entries["desktop/account/profile.json"])
        assertNotNull(entries["files/account/profile.json"])
        assertNotNull(entries["files/account/picture.jpg"])
        assertFalse("the desktop's files/account is not marked as live; own/ restores it", entries["desktop/live.json"]?.let {
            String(it.toByteArray(), Charsets.UTF_8)
        }?.contains("files/account") == true)

        val target = BackupKit.newDataDir("w5-account-target")
        val r = BackupKit.restore(zip, target)
        assertTrue("restored: $r", r is PendingRestore.Result.Done)
        assertEquals(File(dir, "account/profile.json").readText(), File(target, "account/profile.json").readText())
        assertTrue(File(target, "account/picture.jpg").readBytes().contentEquals(byteArrayOf(1, 2, 3, 4)))

        // A phone backup: files/account comes into the live account folder; the rest of Accounts is still refused.
        val phone = BackupKit.phoneBackup(File(dir.parentFile, "w5-phone-${dir.name}.zip"), dir)
        val phoneTarget = BackupKit.newDataDir("w5-phone-account")
        val pr = BackupKit.restore(phone, phoneTarget)
        assertTrue("restored: $pr", pr is PendingRestore.Result.Done)
        assertTrue(File(phoneTarget, "account/prism-account.json").isFile)
        assertFalse(File(phoneTarget, "phone/files/account").exists())
        assertFalse(File(phoneTarget, "spotify").exists())
        assertFalse(File(phoneTarget, "prefs/spotify.json").exists())

        val accounts = setOf(BackupPart.ACCOUNTS)
        assertTrue(BackupRestore.takes("files/account/profile.json", accounts))
        assertTrue(BackupRestore.takes("files/account/picture.jpg", accounts))
        assertFalse(BackupRestore.takes("files/account/profile.json", BackupKit.ALL - BackupPart.ACCOUNTS))
        assertFalse("Spotify's account files stay refused", BackupRestore.takes("files/spotify/data.json", accounts))
        assertFalse("Spotify's prefs stay refused", BackupRestore.takes("shared_prefs/spotify.xml", accounts))
        assertFalse(BackupRestore.takes("shared_prefs/lastfm.xml", accounts))
        assertFalse(BackupRestore.takes("shared_prefs/discord.xml", accounts))
    }

    @Test
    fun desktopOwnQueueReleaseRadarAndSavedCanvasTravelInDesktopBackups() {
        val dir = BackupKit.newDataDir("w5-own")
        fun put(rel: String, bytes: ByteArray) = File(dir, rel).also { it.parentFile.mkdirs(); it.writeBytes(bytes) }
        put("queue.json", """{"songs":[],"version":3}""".toByteArray())
        put("release_radar.json", """{"releases":[],"schema":2}""".toByteArray())
        put("canvas/saved/cover1.mp4", byteArrayOf(5, 6, 7))
        put("canvas/saved_covers.json", """{"s1":"cover1.mp4"}""".toByteArray())
        put("canvas/clips_saved/clip1.mp4", byteArrayOf(8, 9))
        put("canvas/clips_downloads.json", """{"s1":"clip1.mp4"}""".toByteArray())
        // Other canvas files are not own prefs/data and must not be swept up.
        put("canvas/canvas_index.json", """{"cache":true}""".toByteArray())
        val zip = File(dir.parentFile, "w5-own-${dir.name}.zip")
        val parts = setOf(BackupPart.SETTINGS, BackupPart.HISTORY, BackupPart.DOWNLOADS)
        DesktopBackup(dir, null, BackupKit.settingsWithChoices(dir)).export(zip, parts)
        val entries = BackupKit.entries(zip)
        assertNotNull(entries["desktop/queue.json"])
        assertNotNull(entries["desktop/release_radar.json"])
        assertNotNull(entries["desktop/canvas/saved/cover1.mp4"])
        assertNotNull(entries["desktop/canvas/saved_covers.json"])
        assertNotNull(entries["desktop/canvas/clips_saved/clip1.mp4"])
        assertNotNull(entries["desktop/canvas/clips_downloads.json"])
        assertNull(entries["desktop/canvas/canvas_index.json"])
        assertFalse("desktop queue.json doesn't go out as the phone's queue format", entries.containsKey("files/queue.json"))

        val target = BackupKit.newDataDir("w5-own-restore")
        val r = BackupKit.restore(zip, target)
        assertTrue("restored: $r", r is PendingRestore.Result.Done)
        assertEquals(File(dir, "queue.json").readText(), File(target, "queue.json").readText())
        assertEquals(File(dir, "release_radar.json").readText(), File(target, "release_radar.json").readText())
        assertTrue(File(target, "canvas/saved/cover1.mp4").readBytes().contentEquals(byteArrayOf(5, 6, 7)))
        assertEquals("""{"s1":"cover1.mp4"}""", File(target, "canvas/saved_covers.json").readText())
        assertTrue(File(target, "canvas/clips_saved/clip1.mp4").isFile)
        assertEquals("""{"s1":"clip1.mp4"}""", File(target, "canvas/clips_downloads.json").readText())
        assertFalse(File(target, "canvas/canvas_index.json").exists())
    }

    @Test
    fun phoneCanvasPrefsRestoreIntoTheCanvasFolder() {
        val zip = BackupKit.zip(
            File(BackupKit.newDataDir("w5-canvas-zip"), "phone.zip"),
            "prism-backup.json" to """{"format":2,"app":"com.prism.music","parts":["SETTINGS","DOWNLOADS"]}""".toByteArray(),
            "shared_prefs/canvas_saved.xml" to """<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><set name="ids"><string>s1</string></set><set name="albums"><string>a1</string></set><set name="downloads"><string>d1</string></set></map>""".toByteArray(),
            "shared_prefs/canvas_hidden.xml" to """<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><set name="spotify"><string>s2</string></set></map>""".toByteArray(),
        )
        val target = BackupKit.newDataDir("w5-canvas-target")
        val r = BackupKit.restore(zip, target)
        assertTrue("restored: $r", r is PendingRestore.Result.Done)
        assertEquals("""["s1"]""", DesktopBackup.readPrefs(File(target, "canvas/canvas_saved.json"))!!["ids"])
        assertEquals("""["a1"]""", DesktopBackup.readPrefs(File(target, "canvas/canvas_saved.json"))!!["albums"])
        assertEquals("""["s2"]""", DesktopBackup.readPrefs(File(target, "canvas/canvas_hidden.json"))!!["spotify"])
        // CanvasStore's own saved data isn't touched by the phone's pref files.
        assertFalse(File(target, "prefs/canvas_saved.json").exists())
    }
}
