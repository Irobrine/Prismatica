package desktop.player

import android.content.MemoryPrefs
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Volume normalization's loudness index (the phone's Loudness.kt): form-aware figures (song, video, picked version,
 * picked local file, matched local file, soundFrom), the measured-current version gate, YouTube's reference, the
 * catch-up window and the phone-shaped canonical prefs store (with old-version/NaN rejection and legacy migration).
 */
class LoudnessParityTest {
    private val target = -14f

    private fun prefs() = MemoryPrefs()

    private fun index(
        measured: MutableMap<String, Float> = mutableMapOf(),
        current: Set<String> = measured.keys.toSet(),
        peaks: Map<String, Float> = emptyMap(),
        picks: Map<String, String> = emptyMap(),
        matched: Map<String, String> = emptyMap(),
        soundFrom: Map<String, String> = emptyMap(),
        youtube: Map<String, Float> = emptyMap(),
    ): Loudness {
        val p = prefs()
        youtube.forEach { (id, db) -> p.edit().putFloat(id, db).apply() }
        return Loudness(
            p,
            measuredOf = { measured[it] },
            peakOf = { peaks[it] },
            measuredCurrentOf = { it in current },
            pickedOf = { picks[it] },
            fileMatchedId = { matched[it] },
            soundFrom = soundFrom,
        )
    }

    // ---------------------------------------------------------------- the form heard

    @Test fun formIdFollowsTheRecordingActuallyHeard() {
        assertEquals("song", index().formId("song"))
        assertEquals("vid", index().formId("song", videoId = "vid"))
        assertEquals("cover", index(picks = mapOf("song" to "cover")).formId("song"))
        assertEquals("local:abc", index(picks = mapOf("song" to "local:abc")).formId("song"))
        assertEquals("a local file ignores a pick", "local:abc", index(picks = mapOf("local:abc" to "cover")).formId("local:abc"))
        assertEquals("vid", index(soundFrom = mapOf("song" to "vid")).formId("song"))
        assertEquals("local:9", index(measured = mutableMapOf("local:9" to -16f), matched = mapOf("song" to "local:9")).formId("song"))
        assertEquals("matched file beats a streamed pick", "local:9", index(picks = mapOf("song" to "cover"), matched = mapOf("song" to "local:9")).formId("song"))
        assertEquals("picked file beats matched file", "local:7", index(picks = mapOf("song" to "local:7"), matched = mapOf("song" to "local:9")).formId("song"))
        assertEquals("video wins over a pick", "vid", index(picks = mapOf("song" to "cover")).formId("song", videoId = "vid"))
    }

    // ---------------------------------------------------------------- the figure

    @Test fun measuredFigureWinsAndPeakBoundsLifts() {
        val f = index(measured = mutableMapOf("a" to -9f)).figure("a", null, target)
        assertEquals(Loudness.Source.MEASURED, f.source)
        assertEquals(-5f, f.gainDb, 0.01f)
        assertEquals(-9f, f.level!!, 0.01f)
        val quiet = index(measured = mutableMapOf("a" to -30f), peaks = mapOf("a" to -6f)).figure("a", null, target)
        assertEquals("16 dB wanted, 11 dB room over its peaks", 11f, quiet.gainDb, 0.01f)
    }

    @Test fun youtubeFigureConvertsFromReferenceAndNeverLifts() {
        val loud = index(youtube = mapOf("a" to 4f)).figure("a", null, target)
        assertEquals(Loudness.Source.YOUTUBE, loud.source)
        assertEquals(-4f, loud.gainDb, 0.01f)
        assertEquals(4f, loud.level!!, 0.01f)
        val quiet = index(youtube = mapOf("a" to -8f)).figure("a", null, target)
        assertEquals("YouTube never lifts an unmeasured song", 0f, quiet.gainDb, 0.001f)
        assertEquals(0f, index().figure("a", null, target).gainDb, 0f)
        assertEquals(Loudness.Source.NONE, index().figure("a", null, target).source)
    }

    @Test fun oldVersionAndNonFiniteFiguresAreRejected() {
        val f = index(measured = mutableMapOf("a" to -9f), current = emptySet()).figure("a", null, target)
        assertEquals(Loudness.Source.NONE, f.source)
        val nan = index(measured = mutableMapOf("a" to Float.NaN), peaks = mapOf("a" to Float.NaN)).figure("a", null, target)
        assertEquals(Loudness.Source.NONE, nan.source)
        val inf = index(youtube = mapOf("a" to Float.POSITIVE_INFINITY)).figure("a", null, target)
        assertEquals(Loudness.Source.NONE, inf.source)
        assertEquals("a picked version gets no fallback to the song's figures", Loudness.Source.NONE,
            index(measured = mutableMapOf("song" to -9f), youtube = mapOf("song" to 4f), picks = mapOf("song" to "cover")).figure("song", null, target).source)
    }

    @Test fun videoFallsBackToTheSongsFigureUntilItsOwnIsIn() {
        val m = mutableMapOf("song" to -9f)
        val l = index(mutableMapOf("song" to -9f), peaks = emptyMap(), youtube = mapOf("song" to 4f))
        val fallback = l.figure("song", "vid", target)
        assertEquals(Loudness.Source.MEASURED_FALLBACK, fallback.source)
        assertEquals(-5f, fallback.gainDb, 0.01f)
        val yt = index(youtube = mapOf("song" to 4f)).figure("song", "vid", target)
        assertEquals(Loudness.Source.YOUTUBE_FALLBACK, yt.source)
        assertEquals(-4f, yt.gainDb, 0.01f)
        val own = index(measured = mutableMapOf("song" to -9f, "vid" to -16f)).figure("song", "vid", target)
        assertEquals(Loudness.Source.MEASURED, own.source)
        assertEquals(2f, own.gainDb, 0.01f)
    }

    // ---------------------------------------------------------------- catch-up

    @Test fun catchUpAppliesABetterFigureOnceInTheTwentySecondWindow() {
        val none = Loudness.Figure(0f, Loudness.Source.NONE)
        val youtube = Loudness.Figure(0f, Loudness.Source.YOUTUBE)
        val measured = Loudness.Figure(-3f, Loudness.Source.MEASURED)
        val c = LoudnessCatchUp()
        c.start("song", atMs = 1_000)
        c.note("song", youtube)
        assertTrue(c.wants("song", measured, 0f, 3_000))
        c.took("song", measured)
        assertFalse("one per listen", c.wants("song", Loudness.Figure(-8f, Loudness.Source.MEASURED), -3f, 5_000))
        // Another listen/form opens the window again.
        c.start("cover", atMs = 30_000)
        assertTrue(c.wants("cover", measured, 0f, 32_000))
        // Only a better source; a change too small to hear is left alone; different forms don't take over.
        val d = LoudnessCatchUp()
        d.start("song", atMs = 0)
        d.note("song", measured)
        assertFalse(d.wants("song", youtube, -3f, 3_000))
        assertFalse("a same-source figure is not a better source", d.wants("song", Loudness.Figure(-3.5f, Loudness.Source.MEASURED), -3f, 3_000))
        // A change under 0.5 dB is left alone even for a better source; 0.5 dB or more takes over.
        val d2 = LoudnessCatchUp()
        d2.start("song", atMs = 0)
        d2.note("song", Loudness.Figure(0f, Loudness.Source.NONE))
        assertFalse(d2.wants("song", Loudness.Figure(-3.4f, Loudness.Source.MEASURED), -3f, 3_000))
        assertTrue(d2.wants("song", Loudness.Figure(-3.5f, Loudness.Source.MEASURED), -3f, 3_000))
        assertFalse(d.wants("other", measured, 0f, 3_000))
        // The window is the first 20 s.
        val e = LoudnessCatchUp()
        e.start("song", atMs = 1_000)
        assertTrue(e.wants("song", measured, 0f, 1_000 + CATCHUP_MS - 1))
        e.start("song", atMs = 1_000)
        assertFalse(e.wants("song", measured, 0f, 1_000 + CATCHUP_MS))
        assertEquals(20_000L, CATCHUP_MS)
        assertEquals(1.5f, CATCHUP_GLIDE_SEC, 1e-6f)
        assertEquals(0.5f, CATCHUP_MIN_CHANGE_DB, 1e-6f)
        // Fallback's own figure takes over once.
        val f = LoudnessCatchUp()
        f.start("video", atMs = 0)
        f.note("video", Loudness.Figure(-5f, Loudness.Source.MEASURED_FALLBACK))
        assertTrue(f.wants("video", Loudness.Figure(2f, Loudness.Source.MEASURED), -5f, 4_000))
        assertNotNull(none)
    }

    // ---------------------------------------------------------------- canonical store

    private fun canonical(): Pair<LoudnessStore, Map<String, SharedPreferences>> {
        val map = HashMap<String, SharedPreferences>()
        val store = LoudnessStore({ name -> map.getOrPut(name) { MemoryPrefs() } })
        return store to map
    }

    @Test fun canonicalStoreWritesPhonePrefsAndVersion() {
        val (store, prefs) = canonical()
        store.putMeasured("form", Measured(-9.5f, -0.4f))
        assertEquals(Measured(-9.5f, -0.4f), store.measured("form"))
        assertTrue(store.measuredCurrent("form"))
        assertEquals(-9.5f, prefs.getValue("song_loudness").getFloat("form", Float.NaN), 0f)
        assertEquals(-0.4f, prefs.getValue("song_peak").getFloat("form", Float.NaN), 0f)
        assertEquals(2, prefs.getValue("song_loudness_version").getInt("form", 0))
        store.putYouTube("form", 4f)
        assertEquals(4f, store.youtube("form")!!, 0f)
        assertTrue(store.hasYoutube("form"))
        assertEquals(4f, prefs.getValue("loudness").getFloat("form", Float.NaN), 0f)
        store.putMeasured("silence", Measured(Float.NaN, null))
        assertNull("NaN isn't a measured figure", store.measured("silence"))
        assertFalse(store.measuredCurrent("silence"))
        assertTrue(store.measured("none") == null)
    }

    @Test fun canonicalStoreRejectsOldVersionAndNonFiniteValues() {
        val (store, prefs) = canonical()
        prefs.getValue("song_loudness").edit().putFloat("old", -8f).apply()
        prefs.getValue("song_peak").edit().putFloat("old", -3f).apply()
        prefs.getValue("song_loudness_version").edit().putInt("old", 1).apply()
        assertFalse(store.measuredCurrent("old"))
        assertNull("an old-version measurement is re-measured", store.measured("old"))
        val idx = store.index()
        assertEquals(Loudness.Source.NONE, idx.figure("old", null, -14f).source)
        // Version 2 is current.
        prefs.getValue("song_loudness_version").edit().putInt("old", 2).apply()
        assertNotNull(store.measured("old"))
        assertEquals(Loudness.Source.MEASURED, idx.figure("old", null, -14f).source)
        // Non-finite stored values read as none.
        prefs.getValue("song_loudness").edit().putFloat("nan", Float.NaN).apply()
        prefs.getValue("song_loudness_version").edit().putInt("nan", 2).apply()
        prefs.getValue("loudness").edit().putFloat("y", Float.NaN).apply()
        assertNull(store.measured("nan"))
        assertNull(store.youtube("y"))
    }

    @Test fun legacyLoudnessPropertiesMigrateOnceIntoTheCanonicalPrefs() {
        val file = File.createTempFile("loudness_legacy", ".properties").apply {
            writeText("m.song=-10.0,-2.5\nm.nan=NaN,\ny.yt=3.0\ny.bad=NaN\n")
            deleteOnExit()
        }
        val map = HashMap<String, SharedPreferences>()
        val store = LoudnessStore({ name -> map.getOrPut(name) { MemoryPrefs() } }, legacyFile = file)
        assertEquals(Measured(-10f, -2.5f), store.measured("song"))
        assertEquals(2, map.getValue("song_loudness_version").getInt("song", 0))
        assertEquals(3f, store.youtube("yt")!!, 0f)
        assertNull("NaN migration skipped", store.measured("nan"))
        assertNull(store.youtube("bad"))
        // Canonical values already present win over the legacy copy.
        map.getValue("song_loudness").edit().putFloat("song", -12f).apply()
        val again = LoudnessStore({ name -> map.getValue(name) }, legacyFile = file)
        assertEquals(-12f, again.measured("song")!!.lufs, 0f)
    }

    @Test fun nonFiniteYoutubePrefsAreRejectedAndCanBeFetchedAgain() {
        val p = prefs()
        p.edit().putFloat("nan", Float.NaN).putFloat("inf", Float.POSITIVE_INFINITY).putFloat("ninf", Float.NEGATIVE_INFINITY).apply()
        val l = Loudness(p, { null }, { null }, { false })
        assertFalse(l.hasYoutube("nan"))
        assertFalse(l.hasYoutube("inf"))
        assertFalse(l.hasYoutube("ninf"))
        assertNull(l.youtubeDb("nan"))
        assertNull(l.youtubeDb("inf"))
        l.rememberYoutube("nan", 2f)
        assertTrue(l.hasYoutube("nan"))
        assertEquals(2f, l.youtubeDb("nan")!!, 0f)
        l.rememberYoutube("nan", Float.NaN)
        assertFalse("a non-finite write removes the invalid entry", l.hasYoutube("nan"))

        val (store, map) = canonical()
        map.getValue("loudness").edit().putFloat("bad", Float.NaN).putFloat("inf", Float.POSITIVE_INFINITY).apply()
        assertFalse(store.hasYoutube("bad"))
        assertFalse(store.hasYoutube("inf"))
        assertNull(store.youtube("bad"))
        store.putYouTube("ok", 3f)
        assertTrue(store.hasYoutube("ok"))
        assertEquals(3f, store.youtube("ok")!!, 0f)
        store.putYouTube("ok", Float.NaN)
        assertFalse(store.hasYoutube("ok"))
        assertNull("the invalid value is removed, not kept", map.getValue("loudness").getString("ok", null))

        val file = File.createTempFile("loudness_nan_legacy", ".properties").apply {
            writeText("y.good=1.5\ny.nan=NaN\ny.inf=Infinity\n")
            deleteOnExit()
        }
        val legacyMap = HashMap<String, SharedPreferences>()
        val legacy = LoudnessStore({ name -> legacyMap.getOrPut(name) { MemoryPrefs() } }, legacyFile = file)
        assertTrue(legacy.hasYoutube("good"))
        assertFalse(legacy.hasYoutube("nan"))
        assertFalse(legacy.hasYoutube("inf"))
    }

    @Test fun meterIsTheSharedBs1770MeterAtVersionTwo() {
        val rate = 48_000
        val n = rate * 10
        val pcm = FloatArray(n * 2) { i -> (0.5 * kotlin.math.sin(2 * kotlin.math.PI * 997.0 * (i / 2) / rate)).toFloat() }
        val m = LoudnessMeter(rate).apply { feed(pcm, n) }.result()!!
        // The phone's shared meter (RBJ-approximated BS.1770 K-weighting) reads -6.278 at 997 Hz rather than the ideal
        // filter's -6.02; desktop delegates to that same meter for scan/playback parity.
        assertEquals(-6.278, m.lufs.toDouble(), 0.05)
        assertEquals(-6.02, m.peakDb!!.toDouble(), 0.02)
        assertEquals(2, LoudnessMeter.VERSION)
        val quiet = FloatArray(n * 2) { i -> (0.05 * kotlin.math.sin(2 * kotlin.math.PI * 997.0 * (i / 2) / rate)).toFloat() }
        assertEquals(-26.278, LoudnessMeter(rate).apply { feed(quiet, n) }.result()!!.lufs.toDouble(), 0.05)
        assertNull(LoudnessMeter(rate).apply { feed(FloatArray(rate * 5 * 2), rate * 5) }.result())
    }
}
