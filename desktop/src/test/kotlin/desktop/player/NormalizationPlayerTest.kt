package desktop.player

import android.content.MemoryPrefs
import android.content.SharedPreferences
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs

/**
 * Normalization through the whole player: form-aware figures (picked version, matched local file), the 20 s catch-up
 * window on first play, album normalization (local title+artist key, unmeasured songs left out), queue source restore
 * and YouTube prefetch by form.
 */
class NormalizationPlayerTest {
    private val players = ArrayList<DesktopPlayer>()
    private val dirs = ArrayList<File>()
    @After fun close() {
        players.forEach { runCatching { it.close() } }
        dirs.forEach { it.deleteRecursively() }
    }

    @Volatile private var prefs = PlayerPrefs()
    private val prefsMap = HashMap<String, SharedPreferences>()

    private fun store() = LoudnessStore({ name -> prefsMap.getOrPut(name) { MemoryPrefs() } })

    private fun song(id: String, seconds: Int = 20, album: AlbumRef? = null, artist: String = "Artist") =
        Song(id, "Made-up $id", listOf(ArtistRef(artist)), album = album, durationSec = seconds)

    private fun player(
        files: Map<String, File>,
        store: LoudnessStore,
        pickedOf: (String) -> String? = { null },
        fileMatchedOf: (Song) -> String? = { null },
        songOf: (String) -> Song? = { null },
        youtubeForm: ((String, Song) -> Float?)? = null,
        tickMs: Long = 50,
        prepareNextBeforeEndMs: Long = 20_000,
    ) = DesktopPlayer(
        PlayerTest.FileOpener(files), NullOutput(paced = true, speed = 4.0), initialVolume = 0f,
        skipAfterFailureMs = 300, prepareNextBeforeEndMs = prepareNextBeforeEndMs, tickMs = tickMs, watch = false,
        prefs = { prefs }, loudness = store, pickedOf = pickedOf, fileMatchedOf = fileMatchedOf, songOf = songOf,
        youtubeLoudnessForForm = youtubeForm,
    ).also { players += it; assertEquals("tests are silent", 0f, it.engine.volume) }

    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    private fun tone(name: String, seconds: Double) = TestMedia.sine("norm_$name", 48_000, 0.0, seconds, "opus")
    private fun playedThrough(p: DesktopPlayer) = await("the end") { !p.state.value.playing && p.state.value.durationMs > 0 && p.state.value.positionMs > 0 }

    private fun rmsOf(cap: PlayerTest.Capture, key: Long, fromSec: Double): Double {
        val pcm = cap.samples()
        val blocks = synchronized(cap) { cap.blocks.toList() }
        val start = blocks.first { it.second == key && it.third >= fromSec * 1e6 }.first
        val end = blocks.last { it.second == key }.first
        return Signal.rms(pcm, start, end)
    }
    private val fullRms = 0.5 / Math.sqrt(2.0)

    // ------------------------------------------------------------ form-aware gains

    @Test fun aPickedVersionPlaysAtItsOwnFormLevelAndTheSongAtItsOwnAgain() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14)
        val store = store()
        store.putMeasured("song", Measured(-9f, -3f))
        store.putMeasured("cover", Measured(-16f, -3f))
        val picks = mutableMapOf("song" to "cover")
        val p = player(mapOf("song" to tone("pick", 20.0)), store, pickedOf = { picks[it] })
        val cap = PlayerTest.Capture(p.engine).also { p.engine.taps += it }
        p.playQueue(listOf(song("song", 20)))
        await("playing") { p.positionNow() > 500 }
        assertEquals("the picked version is the form heard", "cover", p.formIdOf("song"))
        await("cover's own +2 dB gain") { abs(p.engine.levelGain - Leveling.linear(2f)) < 0.02f }
        assertEquals(2.0, 20 * Math.log10(rmsOf(cap, cap.blocks.first().second, 0.5) / fullRms), 0.25)
        // Pick the song's own recording again: another form, no scan in between, its own -5 dB gain at once.
        picks["song"] = "song"
        p.reloadCurrent("song")
        await("the song's own -5 dB") { abs(p.engine.levelGain - Leveling.linear(-5f)) < 0.02f }
        assertEquals("song", p.formIdOf("song"))
    }

    @Test fun aMatchedLocalFileIsTheFormAndUsesItsOwnFigure() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14)
        val store = store()
        store.putMeasured("song", Measured(-9f, -3f))
        store.putMeasured("local:9", Measured(-16f, -3f))
        val p = player(
            mapOf("song" to tone("match", 20.0)), store,
            fileMatchedOf = { if (it.id == "song") "local:9" else null },
        )
        p.playQueue(listOf(song("song", 20)))
        await("playing") { p.positionNow() > 400 }
        assertEquals("local:9", p.formIdOf("song"))
        await("the matched file's +2 dB") { abs(p.engine.levelGain - Leveling.linear(2f)) < 0.02f }
    }

    @Test fun matchedFileIsResolvedOnDemandWhenALocalFileIsAddedOrRemoved() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14)
        val store = store()
        var matched: String? = null
        val p = player(
            mapOf("song" to tone("late", 20.0)), store,
            fileMatchedOf = { if (it.id == "song") matched else null },
        )
        p.playQueue(listOf(song("song", 20)))
        await("playing") { p.positionNow() > 400 }
        // The first play saw no match (negative result must not be cached forever).
        assertEquals("song", p.formIdOf("song"))
        matched = "local:9"
        assertEquals("late-added matched file is the form", "local:9", p.formIdOf("song"))
        matched = null
        assertEquals("removed matched file falls back to the song", "song", p.formIdOf("song"))
    }

    @Test fun librarySongFormResolvesItsMatchedFileThroughTheSongLookup() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14)
        val store = store()
        val p = player(
            emptyMap(), store,
            fileMatchedOf = { if (it.id == "lib") "local:77" else null },
            songOf = { if (it == "lib") song("lib") else null },
        )
        assertEquals("local:77", p.formIdOf("lib"))
    }

    // ------------------------------------------------------------ catch-up on first play

    @Test fun aMeasuredFigureLandingDuringTheFirstPlayTakesOverOnceInTheCatchUpWindow() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14)
        val store = store()
        val p = player(mapOf("a" to tone("catch", 30.0)), store, tickMs = 50)
        p.playQueue(listOf(song("a", 30)))
        await("playing") { p.positionNow() > 400 }
        // No figure yet: played as it is.
        await("no figure yet") { abs(p.engine.levelGain - 1f) < 0.01f }
        // Let the catch-up window pass SETTLE_MS (2 s) in real time, then a measurement lands (as a scan's does).
        Thread.sleep(2_200)
        store.putMeasured("a", Measured(-20f, -1f))
        p.scanLanded()
        await("the measured figure sets the level: +6 dB", 8_000) { abs(p.engine.levelGain - Leveling.linear(6f)) < 0.03f }
        // Once catch-up has happened no later figure moves this listen; a second would only matter next play.
        assertTrue(p.state.value.playing)
    }

    // ------------------------------------------------------------ album normalization

    @Test fun albumsAsTheyAreGroupsLocalAlbumsByArtistAndTitle() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14, normalizeAlbums = true)
        val store = store()
        store.putMeasured("a1", Measured(-8f, -6f))
        store.putMeasured("a2", Measured(-12f, -6f))
        val album = AlbumRef("Local Album", null)
        val a1 = song("a1", 3, album, "Someone")
        val a2 = song("a2", 3, album, "Someone")
        val p = player(mapOf("a1" to tone("al1", 3.0), "a2" to tone("al2", 3.0)), store)
        p.restore(ResumeInfo(
            listOf(a1, a2), 1, 0, false, listOf(0, 1), RepeatMode.OFF, 0f,
            QueueSource(QueueSource.Kind.ALBUM, null),
        ))
        await("restored at a2") { p.state.value.index == 1 && p.state.value.queue.size == 2 }
        p.play()
        await("playing") { p.positionNow() > 300 }
        // Album loudest -8 -> -6 dB, not a2's own -2 dB (or a1's). The local album has no id: artist + title is the key.
        await("the album's -6 dB gain") { abs(p.engine.levelGain - Leveling.linear(-6f)) < 0.02f }
    }

    @Test fun anUnmeasuredAlbumSongIsLeftOutOfTheAlbumFigureNotItsPeak() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14, normalizeAlbums = true)
        val store = store()
        // Measured a1: -30 LUFS, peak 0 dBFS -> lift limited by peak room to -1 - 0 + 6 = 5 dB (not 6 without a peak).
        store.putMeasured("a1", Measured(-30f, 0f))
        val album = AlbumRef("Alb", "al")
        val a1 = song("a1", 3, album)
        val a2 = song("a2", 3, album) // unmeasured
        val p = player(mapOf("a1" to tone("unm1", 3.0), "a2" to tone("unm2", 3.0)), store)
        p.restore(ResumeInfo(
            listOf(a1, a2), 1, 0, false, listOf(0, 1), RepeatMode.OFF, 0f,
            QueueSource(QueueSource.Kind.ALBUM, "al"),
        ))
        await("restored at a2") { p.state.value.index == 1 && p.state.value.queue.size == 2 }
        p.play()
        await("playing") { p.positionNow() > 300 }
        await("a2 plays at the measured song's peak-limited album gain (+5 dB)") {
            abs(p.engine.levelGain - Leveling.linear(5f)) < 0.02f
        }
    }

    // ------------------------------------------------------------ queue source restore

    @Test fun queueStoreKeepsTheQueueSourceForAlbumNormalizationAfterRestart() {
        val dir = Files.createTempDirectory("prism-norm-queue").toFile().also { dirs += it }
        val file = File(dir, QueueStore.FILE_NAME)
        val album = AlbumRef("Alb", "alb")
        val songs = listOf(song("a1", 20, album), song("a2", 20, album))
        val src = QueueSource(QueueSource.Kind.ALBUM, "alb")
        val saved = ResumeInfo(songs, 1, 5_000, false, listOf(0, 1), RepeatMode.ALL, 0.6f, src)
        assertTrue(QueueStore(file).saveNow(saved))
        val loaded = QueueStore(file).load()
        assertNotNull(loaded)
        assertEquals(src, loaded!!.source)
        assertEquals(QueueSource.Kind.ALBUM, loaded.source.kind)
        assertEquals("alb", loaded.source.id)
        // Old files with no source fields still load as NONE.
        file.writeText(file.readText().replace(",\"sourceKind\":\"ALBUM\",\"sourceId\":\"alb\"", ""))
        assertEquals(QueueSource.NONE, QueueStore(file).load()!!.source)
    }

    @Test fun youtubeFigureIsPrefetchedByFormForTheQueueAhead() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14)
        val store = store()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val p = player(
            mapOf("a" to tone("yt_a", 20.0), "b" to tone("yt_b", 20.0)), store,
            youtubeForm = { form, _ -> asked += form; if (form == "b") 4f else null },
            prepareNextBeforeEndMs = 1_000,
        )
        p.playQueue(listOf(song("a", 20), song("b", 20)))
        await("a playing") { p.state.value.current?.id == "a" && p.positionNow() > 200 }
        await("YouTube asked for the next form", 5_000) { "b" in asked }
        await("the next form's figure is kept under its form id", 5_000) { store.youtube("b") == 4f }
        assertTrue("a was asked too (or its opening did)", asked.isNotEmpty())
        assertFalse("a's own ask returned nothing, so no figure is filed for it", store.hasYoutube("a"))
    }

    @Test fun aCorruptNanYoutubePrefDoesNotBlockAskingAgain() {
        prefs = PlayerPrefs(normalize = true, normalizeTarget = -14)
        val store = store()
        prefsMap.getValue("loudness").edit().putFloat("a", Float.NaN).apply()
        assertFalse("NaN isn't a usable YouTube figure", store.hasYoutube("a"))
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val p = player(
            mapOf("a" to tone("yt_nan", 20.0)), store,
            youtubeForm = { form, _ -> asked += form; 2.5f },
        )
        p.playQueue(listOf(song("a", 20)))
        await("the song is asked for again", 5_000) { "a" in asked }
        await("the refetched figure is kept", 5_000) { store.youtube("a") == 2.5f }
        assertTrue(store.hasYoutube("a"))
    }
}
