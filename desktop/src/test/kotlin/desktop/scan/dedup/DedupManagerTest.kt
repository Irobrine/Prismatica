package desktop.scan.dedup

import com.prism.music.data.db.toEntity
import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupScanner
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.RelationSource
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SettingsRepository
import desktop.data.DesktopDatabase
import desktop.offline.LocalLibrary
import desktop.test.TestSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** The desktop manager: desktop sources, picks, pins, exclusions, edits, scan results and failure counting. */
class DedupManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun song(id: String, seconds: Int = 120) =
        Song(id, "Song $id", listOf(ArtistRef("Artist $id")), durationSec = seconds)

    private fun ref(id: String, key: String = "local:$id", size: Long = 100, modified: Long = 10) = DedupScanner.FileRef(
        key = key, songId = id, uri = "/music/$id.wav", sizeBytes = size, modifiedMs = modified, durationMs = 30_000,
    )

    private val fp = AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, LongArray(80) { i -> (1L shl 32) or i.toLong() })

    private class FakeSources : DedupSources {
        val filesList = ArrayList<DedupScanner.FileRef>()
        val songs = ArrayList<Song>()
        val info = HashMap<String, DedupFileInfo>()
        var pickMap: Map<String, String> = emptyMap()
        var extraSongs: List<Song> = emptyList()
        var playSupported = false
        var played: List<Song>? = null
        var prepared = 0
        override var changes: Flow<Unit>? = null

        override fun files() = filesList.toList()
        override suspend fun prepare() { prepared++ }
        override fun knownSongs() = songs.toList()
        override suspend fun songsById(ids: List<String>) = (songs + extraSongs).filter { it.id in ids }
        override fun picks() = pickMap
        override fun fileInfo(id: String) = info[id]
        override fun fileKey(songId: String) = filesList.firstOrNull { it.songId == songId }?.key
        override val canPlay: Boolean get() = playSupported
        override fun play(songs: List<Song>) { played = songs }
    }

    private fun <T> withManager(
        sources: FakeSources,
        settings: SettingsRepository = TestSettings.fresh(),
        fingerprint: (suspend (DedupScanner.FileRef) -> AudioFingerprint)? = { fp },
        block: suspend (DedupManager, CoroutineScope) -> T,
    ): T = runBlocking {
        val dataDir = tmp.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = DedupManager(dataDir, settings, scope, sources, fingerprint = fingerprint, watchSources = false)
        try {
            block(manager, scope)
        } finally {
            scope.cancel()
            scope.coroutineContext.job.join()
            manager.close()
        }
    }

    @Test
    fun scanFindsDuplicatesAndSavesFailedFiles() {
        val sources = FakeSources()
        sources.filesList += listOf(ref("a"), ref("b"), ref("bad"))
        sources.songs += listOf(song("a"), song("b"), song("bad"))
        withManager(
            sources,
            fingerprint = { r -> if (r.songId == "bad") error("cannot decode") else fp },
        ) { manager, _ ->
            manager.refresh()
            assertEquals(setOf("a", "b", "bad"), manager.scanner.pending().map { it.songId }.toSet())
            assertTrue(manager.indexOutdated.value)

            manager.start()
            withTimeout(10_000) { while (manager.running.value) delay(10) }
            manager.refresh()

            assertTrue(manager.groups.value.any { it.members == setOf("a", "b") })
            assertTrue(manager.relations.value.any { it.source == RelationSource.AUTO && it.pair == ("a" to "b") })
            assertEquals(2, manager.store.fingerprints().count { it.state == "ok" })
            assertEquals(1, manager.store.fingerprints().count { it.state == "failed" })
            assertEquals(1, manager.failedCount.value)
            assertFalse(manager.indexOutdated.value)
            assertEquals(null, manager.progress.value)
        }
    }

    @Test
    fun picksBecomeManualRelationshipsAndAreMarkedPreferred() {
        val sources = FakeSources()
        sources.filesList += listOf(ref("a"), ref("b"))
        sources.songs += listOf(song("a"), song("b"))
        sources.pickMap = mapOf("a" to "b")
        withManager(sources) { manager, _ ->
            manager.refresh()
            assertTrue(manager.groups.value.any { it.members == setOf("a", "b") })
            val a = manager.candidates(listOf(song("a"), song("b"))).associateBy { it.id }
            assertTrue("the picked version is marked manually preferred", a.getValue("a").manuallyPreferred)
            assertFalse(a.getValue("b").manuallyPreferred)
            assertEquals("a", manager.representative(setOf("a", "b")))
        }
    }

    @Test
    fun manualEditsPinsExclusionsAndQualityPersist() {
        val sources = FakeSources()
        sources.filesList += listOf(ref("a"), ref("b"))
        sources.songs += listOf(song("a"), song("b"))
        sources.info["a"] = DedupFileInfo("local:a", "/music/a.flac", 50_000_000, 180_000, Quality.of("FLAC", 900, 96_000, 24), "FLAC")
        sources.info["b"] = DedupFileInfo("local:b", "/music/b.mp3", 5_000_000, 180_000, Quality.of("MP3", 128, 44_100, 16), "MP3")
        withManager(sources) { manager, _ ->
            manager.refresh()
            // Without a relation, quality still picks the lossless local file as representative.
            assertEquals("a", manager.representative(setOf("a", "b")))
            assertEquals("FLAC", manager.fileInfo("a")?.format)
            assertEquals(50_000_000L, manager.fileInfo("a")?.sizeBytes)
            assertEquals(5_000_000L, manager.fileInfo("b")?.sizeBytes)

            manager.addManual("a", "b")
            assertTrue(manager.groups.value.any { it.members == setOf("a", "b") })
            assertTrue(manager.relations.value.any { it.source == RelationSource.MANUAL && it.pair == ("a" to "b") })

            manager.setPin("b", true)
            assertEquals(setOf("b"), manager.pins.value)
            assertEquals("b", manager.representative(setOf("a", "b")))
            manager.setPin("b", false)
            assertTrue(manager.pins.value.isEmpty())

            manager.setExclusion("local:b", true)
            assertEquals(setOf("local:b"), manager.exclusions.value)
            assertEquals(listOf("a"), manager.scanner.pending().map { it.songId })

            manager.separate("a", "b")
            assertTrue(manager.relations.value.any { it.source == RelationSource.SEPARATED })
            assertFalse(manager.groups.value.any { it.members == setOf("a", "b") })
            manager.undoSeparation("a", "b")
            assertFalse(manager.relations.value.any { it.source == RelationSource.SEPARATED })
        }
    }

    @Test
    fun confirmAndMergeAndMoveUseThePortedRelationSet() {
        val sources = FakeSources()
        sources.filesList += listOf(ref("a"), ref("b"), ref("c"))
        sources.songs += listOf(song("a"), song("b"), song("c"))
        withManager(sources) { manager, _ ->
            manager.refresh()
            manager.confirm("a", "b")
            assertTrue(manager.groups.value.any { it.members == setOf("a", "b") })

            manager.removeMembership("a", "b")
            assertFalse(manager.groups.value.any { it.members == setOf("a", "b") })

            manager.addManual("b", "c")
            assertTrue(manager.groups.value.any { it.members == setOf("b", "c") })

            manager.separate("b", "c")
            assertFalse(manager.groups.value.any { it.members == setOf("b", "c") })
            manager.undoSeparation("b", "c")
            assertFalse(manager.groups.value.any { it.members == setOf("b", "c") })

            manager.mergeGroups(setOf("a"), setOf("b"))
            assertTrue(manager.groups.value.any { it.members == setOf("a", "b") })

            manager.move("c", setOf("c"), setOf("a", "b"))
            assertTrue(manager.groups.value.any { it.members == setOf("a", "b", "c") })
        }
    }

    @Test
    fun scopeEnabledFollowsSettingsOverrides() {
        val settings = TestSettings.fresh()
        val sources = FakeSources()
        withManager(sources, settings) { manager, _ ->
            assertFalse(manager.enabled(DedupScope.SONGS))
            settings.setDedupEnabled(true)
            settings.setDedupOverride(DedupScope.SONGS, false)
            settings.editNow { }
            val deadline = System.currentTimeMillis() + 3_000
            while ((!settings.current.behavior.dedup.enabled || "songs" !in settings.current.behavior.dedup.overrides) &&
                System.currentTimeMillis() < deadline
            ) Thread.sleep(20)
            assertFalse(manager.enabled(DedupScope.SONGS))
            assertTrue(manager.enabled(DedupScope.ALBUMS))
        }
    }

    @Test
    fun compareUsesTheWiredPlayerOnlyWhenPresent() {
        val sources = FakeSources()
        sources.songs += listOf(song("a"), song("b"))
        withManager(sources) { manager, _ ->
            assertFalse(manager.canCompare)
            assertFalse(manager.comparePair(song("a"), song("b")))
            sources.playSupported = true
            assertTrue(manager.canCompare)
            assertTrue(manager.comparePair(song("a"), song("b")))
            assertEquals(listOf("a", "b"), sources.played?.map { it.id })
        }
    }

    @Test
    fun desktopSourcesReadLocalLibrarySongsLikesPlaylistsAndDatabase() = runBlocking {
        val dataDir = tmp.newFolder("sources")
        val musicDir = tmp.newFolder("music")
        val wav = File(musicDir, "local.wav")
        writeWav(wav)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val local = LocalLibrary(dataDir, scope, watch = false)
        val db = DesktopDatabase.open(File(dataDir, "prism.db"))
        try {
            local.addFolder(musicDir)
            local.scan()
            val deadline = System.currentTimeMillis() + 5_000
            while (local.tracks.value.isEmpty() && System.currentTimeMillis() < deadline) delay(20)
            val track = local.tracks.value.single()
            val fromDb = song("db1")
            db.write { d -> d.songs().upsert(fromDb.toEntity()) }
            val liked = song("liked1")
            val playlist = song("plist1")
            val queue = song("queue1")
            val picked = song("pick1")
            val sources = DesktopDedupSources(
                database = db,
                local = local,
                queueSongs = { listOf(queue) },
                likedSongs = { listOf(liked) },
                playlistSongs = { listOf(playlist) },
                pickIds = { mapOf("queue1" to "pick1") },
            )
            sources.prepare()

            val fileRef = sources.files().single()
            assertEquals(track.id, fileRef.key)
            assertEquals(track.id, fileRef.songId)
            assertEquals(wav.absolutePath, fileRef.uri)
            assertEquals(wav.length(), fileRef.sizeBytes)
            assertEquals(wav.lastModified(), fileRef.modifiedMs)
            assertEquals(track.id, sources.fileKey(track.id))
            val info = sources.fileInfo(track.id)
            assertNotNull(info)
            assertEquals(track.id, info!!.key)
            assertEquals(wav.length(), info.sizeBytes)
            assertEquals("WAV", info.format)
            assertEquals(Quality.rank("WAV"), info.quality.formatRank)
            assertEquals(mapOf("queue1" to "pick1"), sources.picks())

            val known = sources.knownSongs().map { it.id }.toSet()
            assertTrue(track.id in known)
            assertTrue("liked1" in known && "plist1" in known && "queue1" in known)
            val byId = sources.songsById(listOf(track.id, "db1", "liked1", "missing")).associateBy { it.id }
            assertEquals(setOf(track.id, "db1", "liked1"), byId.keys)
            assertEquals("Song db1", byId.getValue("db1").title)

            assertEquals("AAC", DesktopDedupSources.formatOfExtension("m4a"))
            assertEquals("MP3", DesktopDedupSources.formatOfExtension("mp3"))
            assertEquals("", DesktopDedupSources.formatOfExtension("txt"))
            assertTrue(sources.fileInfo("liked1") == null)
            assertNull(sources.fileKey("liked1"))
        } finally {
            local.close()
            scope.cancel()
            scope.coroutineContext.job.join()
            db.close()
        }
    }

    private fun writeWav(file: File) {
        val rate = 16_000
        val seconds = 1
        val n = rate * seconds
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(n * 2).array()
        val data = ByteArray(n * 2)
        for (i in 0 until n) {
            val t = i.toDouble() / rate
            val s = (0.5 * sin(2 * PI * 440 * t) * 32000).toInt().coerceIn(-32768, 32767)
            data[i * 2] = (s and 0xFF).toByte()
            data[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        file.writeBytes(header + data)
    }
}
