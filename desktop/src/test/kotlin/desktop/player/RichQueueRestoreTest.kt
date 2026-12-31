package desktop.player

import com.prism.music.data.model.Song
import desktop.ui.debug.FakePlayer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** Rich queue restore: QueueSource title/seeds, queued/autoplay/Smart Shuffle flags, QueueStore v1/v2/v3 and validation. */
class RichQueueRestoreTest {
    private lateinit var dir: File
    private val players = ArrayList<DesktopPlayer>()

    @Before fun setUp() { dir = Files.createTempDirectory("prism-rich-queue").toFile() }
    @After fun tearDown() {
        players.forEach { runCatching { it.close() } }
        players.clear()
        dir.deleteRecursively()
    }

    private fun song(id: String, seconds: Int = 30) = Song(id, "Made-up $id", durationSec = seconds)
    private fun songs() = listOf(song("a"), song("b"), song("c"), song("d"), song("e"), song("f"))

    private fun await(what: String, timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    @Test fun queueModelRestoresFlagsAndOrderAndDropsInvalidIndices() {
        val q = QueueModel(Random(3))
        val list = songs()
        val order = listOf(2, 0, 4, 1, 5, 3)
        q.restore(
            list, index = 1, shuffle = true, order = order,
            queued = setOf(0, 2), autoplayStart = 3, smartPicks = setOf(4), smart = true, smartAdded = 2,
        )
        assertEquals(order, q.playOrder())
        assertEquals(1, q.index)
        assertEquals(setOf(0, 2), q.entries.indices.filter { q.entries[it].queued }.toSet())
        assertEquals(setOf(4), q.entries.indices.filter { q.entries[it].smart }.toSet())
        assertTrue("autoplay starts at 3", q.entries[3].auto)
        assertTrue(q.entries[5].auto)
        assertFalse("queued/smart picks aren't autoplay's", q.entries[0].auto || q.entries[2].auto || q.entries[4].auto)
        assertEquals(2, q.smartAdded)
        assertTrue(q.smart)

        val cleaned = QueueModel(Random(3))
        cleaned.restore(
            list, index = 1, shuffle = true, order = order,
            queued = setOf(0, 99), autoplayStart = 99, smartPicks = setOf(-1, 99), smart = false, smartAdded = -5,
        )
        assertEquals(setOf(0), cleaned.entries.indices.filter { cleaned.entries[it].queued }.toSet())
        assertTrue("no autoplay with an invalid start", cleaned.entries.none { it.auto })
        assertTrue("no smart picks with invalid indices", cleaned.entries.none { it.smart })
        assertEquals(0, cleaned.smartAdded)
        assertEquals(order, cleaned.playOrder())
    }

    @Test fun queueStoreRoundTripsV3RichFieldsAndSource() {
        val file = File(dir, QueueStore.FILE_NAME)
        val list = songs()
        val source = QueueSource(QueueSource.Kind.PLAYLIST, "PLmine", "My playlist", "seed-song", "origin-list")
        val saved = ResumeInfo(
            songs = list, index = 2, positionMs = 7_500L, shuffle = true, order = listOf(2, 0, 5, 1, 4, 3),
            repeat = RepeatMode.ALL, volume = 0.7f, source = source,
            queued = setOf(0, 3), autoplayStart = 4, smartPicks = setOf(5), smart = true, smartAdded = 3,
        )
        val store = QueueStore(file)
        assertTrue(store.saveNow(saved))
        val loaded = QueueStore(file).load()
        assertNotNull(loaded)
        assertEquals(list, loaded!!.songs)
        assertEquals(2, loaded.index)
        assertEquals(listOf(2, 0, 5, 1, 4, 3), loaded.order)
        assertEquals(source, loaded.source)
        assertEquals("My playlist", loaded.source.title)
        assertEquals("seed-song", loaded.source.seedId)
        assertEquals("origin-list", loaded.source.originId)
        assertEquals(setOf(0, 3), loaded.queued)
        assertEquals(4, loaded.autoplayStart)
        assertEquals(setOf(5), loaded.smartPicks)
        assertTrue(loaded.smart)
        assertEquals(3, loaded.smartAdded)
    }

    @Test fun v1AndV2FilesStillLoadWithDefaults() {
        val file = File(dir, QueueStore.FILE_NAME)
        val list = songs()
        val json = Json { encodeDefaults = false; ignoreUnknownKeys = true }
        val v2 = QueueStore.SavedQueue(
            version = 2, songs = list, index = 1, positionMs = 1_234L, shuffle = true, order = listOf(1, 0, 2, 3, 4, 5),
            repeat = RepeatMode.ALL.name, volume = 0.5f, sourceKind = QueueSource.Kind.ALBUM.name, sourceId = "alb",
        )
        file.writeText(json.encodeToString(QueueStore.SavedQueue.serializer(), v2))
        val loaded2 = QueueStore(file).load()!!
        assertEquals(list, loaded2.songs)
        assertEquals(1, loaded2.index)
        assertEquals(QueueSource(QueueSource.Kind.ALBUM, "alb"), loaded2.source)
        assertEquals(emptySet<Int>(), loaded2.queued)
        assertEquals(-1, loaded2.autoplayStart)
        assertEquals(emptySet<Int>(), loaded2.smartPicks)
        assertFalse(loaded2.smart)
        assertEquals(0, loaded2.smartAdded)

        val v1 = QueueStore.SavedQueue(version = 1, songs = list, index = 3, positionMs = 500L)
        file.writeText(json.encodeToString(QueueStore.SavedQueue.serializer(), v1))
        val loaded1 = QueueStore(file).load()!!
        assertEquals(3, loaded1.index)
        assertEquals(RepeatMode.OFF, loaded1.repeat)
        assertEquals(QueueSource.NONE, loaded1.source)
        assertFalse(loaded1.shuffle)
    }

    @Test fun invalidSavedIndicesAreSanitized() {
        val file = File(dir, QueueStore.FILE_NAME)
        val list = songs()
        val bad = QueueStore.SavedQueue(
            version = 3, songs = list, index = 99, positionMs = -5L, shuffle = false,
            repeat = "NOPE", volume = 2f, sourceKind = QueueSource.Kind.PLAYLIST.name, sourceId = "p", sourceTitle = "T",
            queued = listOf(0, 99, -1), autoplayStart = 99, smartPicks = listOf(2, 99), smart = true, smartAdded = -4,
        )
        file.writeText(Json { encodeDefaults = true }.encodeToString(QueueStore.SavedQueue.serializer(), bad))
        val loaded = QueueStore(file).load()!!
        assertEquals(list.lastIndex, loaded.index)
        assertEquals(0L, loaded.positionMs)
        assertEquals(1f, loaded.volume)
        assertEquals(RepeatMode.OFF, loaded.repeat)
        assertEquals(setOf(0), loaded.queued)
        assertEquals(-1, loaded.autoplayStart)
        assertEquals(setOf(2), loaded.smartPicks)
        assertEquals(0, loaded.smartAdded)
        assertEquals(QueueSource(QueueSource.Kind.PLAYLIST, "p", "T"), loaded.source)
    }

    @Test fun playerRestoresRichFieldsOnlyWhenValidAndSuppressesImmediateSmartReplenish() {
        val own = (1..6).map { song("o$it") }
        val rec = song("r1")
        val all = own + rec
        val tone = TestMedia.sine("rich_smart", 48000, 0.0, 30.0, "opus")
        var asked = 0
        val p = DesktopPlayer(
            PlayerTest.FileOpener(all.associate { it.id to tone }), NullOutput(paced = true, speed = 4.0),
            initialVolume = 0f, tickMs = 50, watch = false, prefs = { PlayerPrefs(spatial = false) }, random = Random(5),
        ).also { players += it }
        p.smartSource = SmartSource { _, _ -> asked++; (7..12).map { song("n$it") } }

        val order = listOf(0, 3, 1, 4, 2, 5, 6)
        val info = ResumeInfo(
            songs = all, index = 0, positionMs = 0, shuffle = true, order = order, repeat = RepeatMode.OFF, volume = 0f,
            source = QueueSource(QueueSource.Kind.PLAYLIST, "mine"), queued = setOf(1, 99), autoplayStart = 5,
            smartPicks = setOf(6), smart = true, smartAdded = 2,
        )
        p.restore(info)
        await("restored") { p.state.value.queue.size == 7 && p.state.value.index == 0 }
        val s = p.state.value
        assertTrue("still shuffled", s.shuffle)
        assertTrue("Smart Shuffle restored", s.smartShuffle)
        assertEquals(setOf(6), s.smartPicks)
        assertEquals(order, p.playOrder())
        assertEquals(setOf(1), p.resumeInfo?.queued)
        assertEquals(5, p.resumeInfo?.autoplayStart)
        assertEquals(2, p.resumeInfo?.smartAdded)
        Thread.sleep(400)
        assertEquals("no immediate Smart Shuffle replenish on restore", 0, asked)
        assertEquals("the queue wasn't added to", 7, p.state.value.queue.size)

        // Smart Shuffle only comes back for shuffle + a list it allows.
        val radio = info.copy(source = QueueSource(QueueSource.Kind.RADIO, "r"))
        p.restore(radio)
        await("radio restored") { p.state.value.queue.size == 7 && !p.state.value.smartShuffle }
        assertTrue("smart picks not marked for a radio", p.state.value.smartPicks.isEmpty())
        var q = QueueModel()
        q.restore(all, 0, true, order, smartPicks = setOf(6), smart = true, smartAdded = 2)
        assertTrue(q.entries[6].smart)
        assertEquals(2, q.smartAdded)

        val unshuffled = info.copy(shuffle = false, order = emptyList())
        p.restore(unshuffled)
        await("unshuffled restored") { p.state.value.queue.size == 7 && !p.state.value.shuffle }
        assertFalse("no Smart Shuffle with shuffle off", p.state.value.smartShuffle)
        assertTrue(p.state.value.smartPicks.isEmpty())
    }

    @Test fun fakePlayerKeepsAndPutBacksRichFields() {
        val list = songs()
        val source = QueueSource(QueueSource.Kind.PLAYLIST, "p")
        val fp = FakePlayer(PlayerState(
            queue = list, index = 1, playing = true, positionMs = 500, durationMs = 30_000, volume = 0f,
            shuffle = true, order = listOf(1, 0, 2, 3, 4, 5), smartShuffle = true, smartPicks = setOf(2), queueSource = source,
        ))
        val kept = fp.keep()!!
        assertTrue(kept.smart)
        assertEquals(setOf(2), kept.smartPicks)
        assertEquals(source, kept.source)
        val other = FakePlayer(PlayerState(volume = 0f))
        other.putBack(kept, 0)
        val s = other.state.value
        assertTrue(s.smartShuffle)
        assertEquals(setOf(2), s.smartPicks)
        assertEquals(source, s.queueSource)
        assertEquals(listOf(1, 0, 2, 3, 4, 5), s.order)
        // A radio doesn't keep Smart Shuffle.
        other.putBack(kept.copy(source = QueueSource(QueueSource.Kind.RADIO, "r")), s.queueKey)
        assertFalse(other.state.value.smartShuffle)
        assertTrue(other.state.value.smartPicks.isEmpty())
    }
}
