package desktop.player

import com.prism.music.Strings
import com.prism.music.data.model.Song
import com.prism.music.data.stream.StreamException
import desktop.ui.debug.FakePlayer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** swapCurrentWith (same queue entry, place and play state) and the music-video-sound fallback (#93). */
class SwapAndSoundFromTest {
    private val players = ArrayList<DesktopPlayer>()
    @After fun close() = players.forEach { runCatching { it.close() } }

    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    private fun song(id: String, seconds: Int = 30) = Song(id, "Made-up $id", durationSec = seconds)

    @Test fun swapCurrentKeepsTheQueueEntryOrderPlaceAndPlayState() {
        val c = TestMedia.chirpWebm()
        val opener = PlayerTest.FileOpener(mapOf("a" to c, "b" to c, "new" to c))
        val p = DesktopPlayer(
            opener, NullOutput(paced = true, speed = 4.0), initialVolume = 0f, tickMs = 50, watch = false,
            prefs = { PlayerPrefs(spatial = false) },
        ).also { players += it }
        p.playQueue(listOf(song("a", 20), song("b", 20)), startIndex = 0, startMs = 1_000L)
        await("playing a") { p.state.value.current?.id == "a" && p.state.value.playing && p.positionNow() > 1_300 }
        p.setShuffle(true)
        await("shuffled") { p.state.value.shuffle }
        val order = p.playOrder()
        val queueKey = p.state.value.queueKey
        val playKey = p.state.value.playKey
        val index = p.state.value.index
        val position = p.positionNow()

        p.swapCurrentWith(song("new", 20))
        await("new playing") { p.state.value.current?.id == "new" && p.state.value.playing && !p.state.value.buffering }
        val s = p.state.value
        assertEquals(listOf("new", "b"), s.queue.map { it.id })
        assertEquals(index, s.index)
        assertEquals(order, p.playOrder())
        assertEquals("the queue wasn't replaced", queueKey, s.queueKey)
        assertEquals("same listen", playKey, s.playKey)
        assertTrue("restarted around the old place", p.positionNow() >= position - 100)
        assertTrue("opened the new song at the place", opener.opens.any { it.startsWith("new@") && it.substringAfter('@').toLong() >= position - 100 })

        // Paused: swapping keeps it paused at the same place.
        p.pause()
        await("paused") { !p.state.value.playing }
        val pausedAt = p.positionNow().coerceAtLeast(1_000L)
        p.seekTo(pausedAt)
        await("seeked") { p.state.value.positionMs in pausedAt - 50..pausedAt + 50 }
        p.swapCurrentWith(song("a", 20))
        await("a back, paused") { p.state.value.current?.id == "a" && !p.state.value.playing && !p.state.value.buffering }
        assertEquals(listOf("a", "b"), p.state.value.queue.map { it.id })
        assertEquals(order, p.playOrder())
        assertTrue("paused near the old place (${p.positionNow()} vs $pausedAt)", kotlin.math.abs(p.positionNow() - pausedAt) < 300)
    }

    @Test fun fakePlayerSwapsTheCurrentSongInPlace() {
        val fp = FakePlayer(desktop.player.PlayerState(
            queue = listOf(song("a"), song("b"), song("c")), index = 1, playing = true, positionMs = 4_000,
            durationMs = 30_000, volume = 0f, order = listOf(2, 1, 0), shuffle = true,
        ))
        fp.swapCurrentWith(song("new", 25))
        val s = fp.state.value
        assertEquals(listOf("a", "new", "c"), s.queue.map { it.id })
        assertEquals(1, s.index)
        assertEquals(listOf(2, 1, 0), s.order)
        assertTrue(s.playing)
        assertEquals(4_000L, s.positionMs)
        assertEquals(25_000L, s.durationMs)
    }

    @Test fun soundFromRulesFollowThePhone() {
        assertTrue(SoundFromRules.wontPlayHere(StreamException("This song isn't available")))
        assertTrue(SoundFromRules.wontPlayHere(RuntimeException("unavailable"), refused = true))
        assertFalse(SoundFromRules.wontPlayHere(RuntimeException("This video is age-restricted")))
        assertFalse(SoundFromRules.wontPlayHere(RuntimeException("Premium only")))
        assertFalse(SoundFromRules.wontPlayHere(RuntimeException("YouTube is limiting playback")))
        assertFalse(SoundFromRules.wontPlayHere(RuntimeException("Please sign in to confirm")))
        assertTrue(SoundFromRules.wontPlayHere(RuntimeException("This song is not available in your country")))
        assertTrue(SoundFromRules.fits(200, 207))
        assertTrue(SoundFromRules.fits(200, 200))
        assertFalse(SoundFromRules.fits(200, 209))
        assertFalse(SoundFromRules.fits(200, 0))
        assertTrue(SoundFromRules.fits(0, 42))
        assertTrue(SoundFromRules.eligible(song("s")))
        assertFalse(SoundFromRules.eligible(song("v").copy(isVideo = true)))
        assertFalse(SoundFromRules.eligible(song("l").copy(isLive = true)))
        assertFalse(SoundFromRules.eligible(song("e").copy(isEpisode = true)))
        assertFalse(SoundFromRules.eligible(song("rss:ep1")))
        assertFalse(SoundFromRules.eligible(song("local:1")))
    }

    @Test fun soundFromOpenerRoutesOpensAndForgetsToTheVideo() {
        val file = TestMedia.sine("sound_opener", 48000, 0.0, 1.0, "opus")
        class Recording : TrackOpener {
            val opens = ArrayList<Triple<String, Long, Long>>()
            val forgets = ArrayList<Triple<String, Boolean, Boolean>>()
            override fun open(song: Song, startMs: Long, key: Long): Track {
                opens += Triple(song.id, startMs, key)
                return Track(key, Decoders.open(FileSource(file)))
            }
            override fun forget(song: Song, refused: Boolean, unavailable: Boolean) {
                forgets += Triple(song.id, refused, unavailable)
            }
        }
        val inner = Recording()
        val map = mutableMapOf<String, String>()
        val opener = SoundFromOpener(inner) { map }
        val s = song("song")
        opener.open(s, 123, 7).close()
        assertEquals(Triple("song", 123L, 7L), inner.opens.last())
        opener.forget(s, refused = true, unavailable = false)
        assertEquals(Triple("song", true, false), inner.forgets.last())

        map["song"] = "video"
        opener.open(s, 456, 8).close()
        assertEquals(Triple("video", 456L, 8L), inner.opens.last())
        opener.forget(s, refused = false, unavailable = true)
        assertEquals(Triple("video", false, true), inner.forgets.last())
        assertEquals("the song itself is unchanged", "song", s.id)
    }

    @Test fun thePlayersFallsBackToTheMusicVideosSoundAndKeepsItsLoudnessForm() {
        Strings.withLanguage("en") {
            val tone = TestMedia.sine("sound_player", 48000, 0.0, 30.0, "opus")
            val inner = PlayerTest.FileOpener(mapOf("song" to tone, "vid" to tone))
            inner.failing = setOf("song")
            val map = HashMap<String, String>()
            val calls = CopyOnWriteArrayList<Pair<String, String>>()
            val store = LoudnessStore(null).apply { putMeasured("vid", Measured(-8f, -6f)) }
            val p = DesktopPlayer(
                SoundFromOpener(inner) { map }, NullOutput(paced = true, speed = 4.0), initialVolume = 0f,
                skipAfterFailureMs = 200, tickMs = 50, watch = false,
                prefs = { PlayerPrefs(normalize = true, normalizeTarget = -14) },
                loudness = store, soundFrom = { map }, onSoundFrom = { sid, vid -> calls += sid to vid; map[sid] = vid },
                videoSoundFor = { s -> if (s.id == "song") SoundVideo("vid", 30) else null },
            ).also { players += it }
            val s = song("song", 30)
            p.playQueue(listOf(s))
            await("fallback playing the video's sound") {
                p.state.value.playing && inner.opens.any { it.startsWith("vid@") } && p.state.value.error?.isNotBlank() == true
            }
            assertEquals("the song playing stays the song", "song", p.state.value.current?.id)
            assertEquals("song", p.state.value.queue.single().id)
            assertEquals(listOf("song" to "vid"), calls.toList())
            assertEquals("song tried its retries first", 3, inner.opens.count { it.startsWith("song@") })
            assertEquals("only the fallback opened the video", 1, inner.opens.count { it.startsWith("vid@") })
            assertTrue("the message says why (${p.state.value.error})", p.state.value.error!!.contains("music video"))
            // The form heard is the video's: loudness comes from its figure and the scan/form knows it.
            assertEquals("vid", p.formIdOf("song"))
            await("the video form's loudness is in the snapshot") { p.nerdStats().loudnessMeasured && p.nerdStats().loudnessDb == -8.0 }
            assertEquals(-6.0f, p.nerdStats().normalizationGainDb, 0.2f)
        }
    }

    @Test fun aVideoOfTheWrongLengthIsNotTakenAndTheSongIsSkipped() {
        Strings.withLanguage("en") {
            val tone = TestMedia.sine("sound_long", 48000, 0.0, 30.0, "opus")
            val inner = PlayerTest.FileOpener(mapOf("song" to tone))
            inner.failing = setOf("song")
            val map = HashMap<String, String>()
            val calls = CopyOnWriteArrayList<Pair<String, String>>()
            val p = DesktopPlayer(
                SoundFromOpener(inner) { map }, NullOutput(paced = true, speed = 4.0), initialVolume = 0f,
                skipAfterFailureMs = 100, tickMs = 50, watch = false, prefs = { PlayerPrefs(spatial = false) },
                soundFrom = { map }, onSoundFrom = { sid, vid -> calls += sid to vid; map[sid] = vid },
                videoSoundFor = { SoundVideo("vid", 90) },
            ).also { players += it }
            p.playQueue(listOf(song("song", 30)))
            await("refused and skipped") { p.state.value.error?.isNotBlank() == true && !p.state.value.playing && !p.state.value.buffering }
            assertTrue("no fallback was recorded", calls.isEmpty())
            assertTrue("the video wasn't opened", inner.opens.none { it.startsWith("vid@") })
            assertTrue("no loop after the retries", inner.opens.none { it.startsWith("song@") && it.substringAfter('@').toLong() > 0 })
        }
    }
}
