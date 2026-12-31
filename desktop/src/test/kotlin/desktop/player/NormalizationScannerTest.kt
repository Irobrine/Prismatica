package desktop.player

import android.content.Context
import android.content.MemoryPrefs
import android.content.SharedPreferences
import com.prism.music.analysis.SongAnalyzer
import com.prism.music.analysis.SongFeatures
import com.prism.music.data.SongTraits
import com.prism.music.data.SongWaves
import com.prism.music.data.TraitsSink
import com.prism.music.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin

/**
 * The desktop song scan's normalization/analysis contract (SongScanner.measure and friends): phone-shaped prefs with
 * `song_loudness_version = 2`, peaks, waves shape, traits, the analyzer's descriptors/tagger windows, skip lists and the
 * blocking `measure` entry for "Measure songs now".
 */
class NormalizationScannerTest {
    private val rate = 48_000
    private val scanners = ArrayList<SongScanner>()
    private val dirs = ArrayList<File>()
    @After fun close() {
        scanners.forEach { runCatching { it.close() } }
        dirs.forEach { it.deleteRecursively() }
    }

    /** A mono song as a stereo decoder at [rate]. */
    private class MonoDecoder(private val mono: FloatArray, override val sampleRate: Int = 48_000) : Decoder {
        override val channels = 2
        override val durationFrames = mono.size.toLong()
        override val codec = "test"
        private var at = 0
        override fun seek(frame: Long) { at = frame.toInt().coerceIn(0, mono.size) }
        override fun read(): PcmChunk? {
            if (at >= mono.size) return null
            val n = minOf(4096, mono.size - at)
            return PcmChunk(FloatArray(n * 2) { mono[at + it / 2] }, n, at.toLong()).also { at += n }
        }
        override fun close() {}
    }

    private fun sine(seconds: Double, amp: Double = 0.5): FloatArray {
        val n = (seconds * rate).toInt()
        return FloatArray(n) { i -> (amp * sin(2 * PI * 440.0 * i / rate)).toFloat() }
    }

    private class FakeAnalyzer(
        var need: Set<String>,
        var tagger: Boolean = false,
    ) : SongAnalyzer {
        val recorded = ArrayList<Triple<String, String?, SongFeatures>>()
        val windows = ArrayList<List<FloatArray>>()
        override fun needs(id: String): Boolean = id in need
        override fun stale(id: String): Boolean = false
        override fun taggerReady(): Boolean = tagger
        override fun record(id: String, songId: String?, features: SongFeatures, windows: List<FloatArray>) {
            recorded += Triple(id, songId, features)
            this.windows += windows
        }
    }

    private fun scanner(
        prefs: MutableMap<String, SharedPreferences>,
        open: (Song) -> Track,
        traits: TraitsSink? = null,
        waves: SongWaves? = null,
        log: (String) -> Unit = {},
    ): SongScanner = SongScanner(
        open = open,
        prefs = { name -> prefs.getOrPut(name) { MemoryPrefs() } },
        traits = traits,
        log = log,
        waves = waves,
    ).also { scanners += it }

    @Test fun measureWritesPhoneShapeVersionPeakAndSkipsCurrentForms() {
        val prefs = HashMap<String, SharedPreferences>()
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val scanner = scanner(prefs, { opened.incrementAndGet(); Track(1, MonoDecoder(sine(25.0))) })
        val song = Song("song1", "Made-up song")
        val s = scanner.measure("form1", song)
        assertNotNull("scanned", s)
        assertEquals(1, opened.get())
        assertNotNull("loudness kept", scanner.loudness("form1"))
        assertTrue("version 2 written", scanner.loudnessCurrent("form1"))
        assertEquals(2, prefs.getValue("song_loudness_version").getInt("form1", 0))
        assertTrue("peak written", prefs.getValue("song_peak").contains("form1"))
        assertTrue("tempo/key written", prefs.getValue("mix_tempo").contains("form1") && prefs.getValue("song_key").contains("form1"))
        assertTrue(scanner.scanned("form1"))
        assertTrue(scanner.normalizationReady("form1"))
        // Already current: measure returns null without opening the song again.
        assertNull(scanner.measure("form1", song))
        assertEquals(1, opened.get())
        // An old-version figure is not current and is re-measured; the version is written again as 2.
        prefs.getValue("song_loudness_version").edit().putInt("form1", 1).apply()
        assertFalse(scanner.loudnessCurrent("form1"))
        assertFalse(scanner.scanned("form1"))
        assertFalse(scanner.normalizationReady("form1"))
        assertNotNull("old version re-measured", scanner.measure("form1", song))
        assertEquals(2, opened.get())
        assertTrue(scanner.loudnessCurrent("form1"))
        // A NaN (silent) loudness isn't a measurement, though it counts as ready (scanning again would say the same).
        prefs.getValue("song_loudness").edit().putFloat("nanform", Float.NaN).apply()
        assertNull(scanner.loudness("nanform"))
        assertTrue(scanner.normalizationReady("nanform"))
    }

    @Test fun measureRecordsTraitsWavesShapeAndTheAnalyzersDescriptorsAndWindows() {
        val prefs = HashMap<String, SharedPreferences>()
        val dir = Files.createTempDirectory("prism-waves-test").toFile().also { dirs += it }
        val waves = SongWaves(Context(dir))
        val traits = ArrayList<SongTraits>()
        val scanner = scanner(prefs, { Track(1, MonoDecoder(sine(25.0))) }, traits = TraitsSink { traits += it }, waves = waves)
        val analyzer = FakeAnalyzer(setOf("form2"), tagger = true)
        scanner.analyzer = analyzer
        val s = scanner.measure("form2", Song("song2", "Song"), sourceSongId = "song2", analyse = true, peak = true)
        assertNotNull(s)
        assertNotNull("features from the same decode", s!!.features)
        assertTrue("tagger windows collected", s.tagWindows.isNotEmpty())
        val row = traits.single()
        assertEquals("form2", row.id)
        assertTrue(row.whole)
        assertTrue("waves outline written under the form", waves.has("form2"))
        assertNotNull("waves shape written under the form", waves.shape("form2"))
        val rec = analyzer.recorded.single()
        assertEquals("form2", rec.first)
        assertEquals("song2", rec.second)
        assertTrue(analyzer.windows.single().isNotEmpty())
    }

    @Test fun skipAndUnskipKeepFormsOutOfMeasurement() {
        val prefs = HashMap<String, SharedPreferences>()
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val scanner = scanner(prefs, { opened.incrementAndGet(); Track(1, MonoDecoder(sine(25.0))) })
        val song = Song("s", "Made-up")
        scanner.skip("s")
        assertTrue(scanner.skipped("s"))
        assertNull("skipped form isn't opened", scanner.measure("s", song))
        assertEquals(0, opened.get())
        scanner.unskip("s")
        assertFalse(scanner.skipped("s"))
        assertNotNull(scanner.measure("s", song))
        assertEquals(1, opened.get())
        scanner.skip(listOf("x", "y"))
        assertTrue(scanner.skipped("x") && scanner.skipped("y"))
        scanner.unskipAll()
        assertFalse(scanner.skipped("x") || scanner.skipped("y"))
    }

    @Test fun measureRespectsNetworkFalseForStreamedFormsButStillReadsLocalOnes() {
        val prefs = HashMap<String, SharedPreferences>()
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val scanner = scanner(prefs, { opened.incrementAndGet(); Track(1, MonoDecoder(sine(25.0))) })
        assertNull(scanner.measure("streamed", Song("streamed", "S"), network = false))
        assertEquals("not opened off-network", 0, opened.get())
        val local = "local:file1"
        assertNotNull(scanner.measure(local, Song(local, "A file"), network = false))
        assertEquals(1, opened.get())
    }

    @Test fun aShortSongIsStoredAsSuchAndMeasureReturnsNull() {
        val prefs = HashMap<String, SharedPreferences>()
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val scanner = scanner(prefs, { opened.incrementAndGet(); Track(1, MonoDecoder(sine(15.0))) })
        val song = Song("short", "Short")
        assertNull(scanner.measure("short", song))
        assertEquals(1, opened.get())
        assertTrue("scanned, nothing found", scanner.scanned("short"))
        assertNull(scanner.loudness("short"))
        assertTrue(scanner.normalizationReady("short"))
        assertNull("not opened again", scanner.measure("short", song))
        assertEquals(1, opened.get())
    }

    @Test fun anOrdinaryDecodeFailureReturnsNullInsteadOfThrowing() {
        val prefs = HashMap<String, SharedPreferences>()
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val scanner = scanner(prefs, { throw java.io.IOException("made-up drop") }, log = { logs += it })
        assertNull(scanner.measure("bad", Song("bad", "Bad")))
        assertTrue(logs.any { "failed" in it })
    }

    @Test fun wantUsesTheFormResolverAndRescansOldVersions() {
        val prefs = HashMap<String, SharedPreferences>()
        val opened = java.util.concurrent.CopyOnWriteArrayList<String>()
        val done = java.util.concurrent.CopyOnWriteArrayList<String>()
        prefs["song_loudness"] = MemoryPrefs().apply { edit().putFloat("cover", -9f).apply() }
        prefs["song_loudness_version"] = MemoryPrefs().apply { edit().putInt("cover", 1).apply() }
        prefs["mix_tempo"] = MemoryPrefs().apply { edit().putString("cover", "none").apply() }
        prefs["song_key"] = MemoryPrefs().apply { edit().putString("cover", "none:${com.prism.music.playback.MusicKey.VERSION}").apply() }
        val scanner = scanner(prefs, { s -> opened += s.id; Track(1, MonoDecoder(sine(25.0))) })
        scanner.formOf = { if (it == "song") "cover" else it }
        scanner.onScanned = { id, _ -> done += id }
        scanner.want(listOf(Song("song", "Song")))
        val until = System.currentTimeMillis() + 15_000
        while (done.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals("the source song is opened, the figure filed under its form", listOf("song"), opened.toList())
        assertEquals(2, prefs.getValue("song_loudness_version").getInt("cover", 0))
        assertEquals(listOf("cover"), done.toList())
    }

    @Test fun normalizationReadyRequiresAPeakAndMeasureFillsAMissingOne() {
        val prefs = HashMap<String, SharedPreferences>()
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val scanner = scanner(prefs, { opened.incrementAndGet(); Track(1, MonoDecoder(sine(25.0))) })
        val song = Song("peakless", "Made-up")
        assertNotNull(scanner.measure("peakless", song))
        assertTrue(scanner.normalizationReady("peakless"))
        assertTrue(scanner.loudnessCurrent("peakless"))
        // A figure from the current meter without its peak isn't ready for Normalize and is measured again.
        prefs.getValue("song_peak").edit().remove("peakless").apply()
        assertTrue(scanner.loudnessCurrent("peakless"))
        assertFalse(scanner.normalizationReady("peakless"))
        assertNotNull("a peak-less form is measured again", scanner.measure("peakless", song))
        assertTrue(scanner.normalizationReady("peakless"))
        assertTrue(prefs.getValue("song_peak").contains("peakless"))
        assertEquals(2, opened.get())
    }

    @Test fun backgroundScanReadsAndRecordsAnalysisWhenTheAnalyzerNeedsIt() {
        val prefs = HashMap<String, SharedPreferences>()
        val analyzer = FakeAnalyzer(setOf("a"), tagger = true)
        val scanner = scanner(prefs, { Track(1, MonoDecoder(sine(25.0))) })
        val done = java.util.concurrent.CopyOnWriteArrayList<String>()
        scanner.analyzer = analyzer
        scanner.onScanned = { id, _ -> done += id }
        scanner.want(listOf(Song("a", "Made-up a")))
        val until = System.currentTimeMillis() + 15_000
        while (done.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals(listOf("a"), done.toList())
        assertTrue("analysis recorded by the background scan", analyzer.recorded.isNotEmpty())
        val rec = analyzer.recorded.first()
        assertEquals("a", rec.first)
        assertNotNull("features from the same decode", rec.third)
        assertTrue("tagger windows collected", analyzer.windows.first().isNotEmpty())
        assertTrue(scanner.scanned("a") && scanner.normalizationReady("a"))
    }

    @Test fun backgroundScanSkipsFormsThatAreCompleteForLoudnessAndAnalysis() {
        val prefs = HashMap<String, SharedPreferences>()
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val analyzer = FakeAnalyzer(setOf("a"))
        val scanner = scanner(prefs, { opened.incrementAndGet(); Track(1, MonoDecoder(sine(25.0))) })
        val done = java.util.concurrent.CopyOnWriteArrayList<String>()
        scanner.analyzer = analyzer
        scanner.onScanned = { id, _ -> done += id }
        val until = System.currentTimeMillis() + 15_000
        scanner.want(listOf(Song("a", "Made-up a")))
        while (done.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals(1, opened.get())
        analyzer.need = emptySet()
        analyzer.recorded.clear()
        scanner.want(listOf(Song("a", "Made-up a")))
        Thread.sleep(300)
        assertEquals("fully measured and analysed: not scanned again", 1, opened.get())
    }
}
