package desktop.player

import com.prism.music.Strings
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.EqSettings
import desktop.offline.OfflineTrackOpener
import desktop.offline.PlayFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Stats for nerds: TrackInfo from openers, the desktop snapshot while playing, and the model's helpers. */
class NerdStatsTest {
    private val players = ArrayList<DesktopPlayer>()
    @After fun close() = players.forEach { runCatching { it.close() } }

    @Volatile private var prefs = PlayerPrefs(spatial = false)

    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    @Test fun codecNamesAndSampleRatesReadLikeThePhone() {
        Strings.withLanguage("en") {
            assertEquals("Opus", codecName("opus"))
            assertEquals("AAC", codecName("mp4a.40.2"))
            assertEquals("FLAC", codecName("flac"))
            assertEquals("MP3", codecName("mpeg"))
            assertEquals("—", codecName(""))
            assertEquals("48 kHz", sampleRateText(48000))
            assertEquals("44.1 kHz", sampleRateText(44100))
            assertEquals("—", sampleRateText(0))
        }
    }

    @Test fun thePlayerSnapshotCarriesStreamTrackInfoLoudnessEffectsAndOutput() {
        val file = TestMedia.sine("nerd_tone", 48000, 0.0, 12.0, "opus")
        val song = Song("nerd-song", "Made-up nerd", durationSec = 12)
        val fileLength = file.length()
        val opener = object : TrackOpener {
            override fun open(song: Song, startMs: Long, key: Long): Track {
                val d = Decoders.open(FileSource(file))
                if (startMs > 0) d.seek(startMs * d.sampleRate / 1000)
                val info = TrackInfo(
                    source = "Streaming", videoId = song.id, itag = 251, container = "audio/webm", codec = "opus",
                    decoder = "WebmOpusDecoder", streamBitrateKbps = 160, sampleRate = 48000, channels = 2,
                    contentLength = fileLength, client = "WEB_REMIX",
                )
                return Track(key, d, "itag 251 opus 160 kbps 48 kHz", info)
            }
            override fun forget(song: Song, refused: Boolean, unavailable: Boolean) {}
        }
        val store = LoudnessStore(null).apply { putMeasured("nerd-song", Measured(-8f, -6f)) }
        prefs = PlayerPrefs(
            normalize = true, normalizeTarget = -14,
            eq = EqSettings(enabled = true, bands = List(10) { 0f }, bassBoost = 500),
            spatial = true, spatialAmount = 0.5f,
        )
        val p = DesktopPlayer(
            opener, NullOutput(paced = true, speed = 4.0), initialVolume = 0f, skipAfterFailureMs = 200, tickMs = 50,
            watch = false, prefs = { prefs }, loudness = store, outputDevice = { "Made-up Speakers" },
        ).also { players += it }
        p.playQueue(listOf(song))
        await("stats filled") { p.state.value.playing && p.nerdStats().codec.isNotBlank() }
        val stats = p.nerdStats()
        assertEquals("nerd-song", stats.videoId)
        assertEquals("Streaming", stats.source)
        assertEquals(251, stats.itag)
        assertEquals("audio/webm", stats.container)
        assertEquals("opus", stats.codec)
        assertEquals("WebmOpusDecoder", stats.decoder)
        assertEquals(160, stats.streamBitrateKbps)
        assertEquals(48000, stats.sampleRate)
        assertEquals(2, stats.channels)
        assertEquals(fileLength, stats.contentLength)
        assertEquals("WEB_REMIX", stats.client)
        assertEquals("Made-up Speakers", stats.outputDevice)
        assertTrue(stats.outputSampleRate > 0)
        assertEquals("PCM float", stats.outputEncoding)
        assertTrue("measured loudness shown as LUFS", stats.loudnessMeasured)
        assertEquals(-8.0, stats.loudnessDb!!, 0.01)
        assertEquals("gain to -14 LUFS with peak room", -6.0f, stats.normalizationGainDb, 0.2f)
        assertTrue("equalizer active: ${stats.effects}", stats.effects.contains("EQ") && stats.effects.contains("Bass"))
        assertTrue("spatializer: ${stats.spatializer}", stats.spatializer.contains("Prism Spatial"))
        assertEquals(0, stats.underruns)
        // The snapshot follows playback's buffer/underruns (the test output runs dry into the paced clock slowly).
        val buffer = stats.bufferMs
        assertTrue("buffer is known ($buffer ms)", buffer >= 0)
    }

    @Test fun offlineOpenerPopulatesTrackInfo() {
        val file = TestMedia.sine("nerd_file", 48000, 0.0, 2.0, "opus")
        val track = OfflineTrackOpener.openFile(PlayFile(file, "audio/webm", "Downloaded"), 0, 3)
        try {
            val info = track.info
            assertEquals("Downloaded", info.source)
            assertEquals("audio/webm", info.container)
            assertEquals("opus", info.codec)
            assertEquals(48000, info.sampleRate)
            assertEquals(2, info.channels)
            assertEquals(file.length(), info.contentLength)
            assertNotNull(info.decoder)
        } finally {
            track.close()
        }
    }

    @Test fun soundEffectsSummariesDescribeTheActiveEffects() {
        val fx = SoundEffects()
        assertEquals("None", fx.summary)
        assertEquals("Off", fx.spatializer)
        fx.setEq(EqSettings(enabled = true, bands = List(10) { 0f }, bassBoost = 500, loudnessGainMb = 200))
        assertTrue(fx.summary.contains("EQ") && fx.summary.contains("Bass") && fx.summary.contains("Loudness"))
        fx.setEq(EqSettings())
        assertEquals("None", fx.summary)
        fx.setSpatial(true, 0.5f)
        assertEquals("Prism Spatial · 50%", fx.spatializer)
        fx.setSpatial(false, 0.5f)
        assertEquals("Off", fx.spatializer)
        assertEquals("Headphone correction: Profile", fx.effectsSummary("Profile"))
    }
}
