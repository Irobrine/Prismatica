package com.prism.music.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.prism.music.data.stream.StreamResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * What Mix knows about a song's rhythm and edges, all in ms from the song's start.
 *
 * @property bpm tempo, as heard (an octave can be off: 85 for a 170 BPM song); Mix compares tempos octave-free.
 * @property confidence how clearly the beat stood out (a z-score of the tempo's autocorrelation peak); ambient
 *   songs and spoken intros score low, and Mix then blends without lining beats up.
 * @property firstSoundMs where the music starts (leading silence ends).
 * @property lastSoundMs where the music ends (trailing silence or a fade-out's tail begins).
 * @property firstBeatMs the first beat at or after [firstSoundMs].
 * @property outroBeatMs a beat close to [lastSoundMs]; the song's last bars lie on `outroBeatMs + k × periodMs`.
 * @property fadeOutMs how long the song takes to die away before [lastSoundMs] (its fade-out, or a quiet last
 *   passage), up to 20 s; about 0 for a song that ends on a hit. -1 when measured before this was.
 * @property quietIntroMs how long after [firstSoundMs] the song stays quiet before it comes up to full level, up to
 *   20 s; about 0 for one that starts at full tilt. -1 when measured before this was.
 */
data class Tempo(
    val bpm: Double,
    val confidence: Double,
    val firstSoundMs: Long,
    val lastSoundMs: Long,
    val firstBeatMs: Long,
    val outroBeatMs: Long,
    val fadeOutMs: Long = -1,
    val quietIntroMs: Long = -1,
) {
    val periodMs: Double get() = 60_000.0 / bpm
    /** Clear enough to line beats up on. */
    val steady: Boolean get() = confidence >= MIN_CONFIDENCE

    fun encode() = "$VERSION|$bpm|$confidence|$firstSoundMs|$lastSoundMs|$firstBeatMs|$outroBeatMs|$fadeOutMs|$quietIntroMs"

    /** Measured before the song's fade-out and intro were (Mix's Auto length measures it again). */
    val edgesUnknown: Boolean get() = fadeOutMs < 0 || quietIntroMs < 0

    companion object {
        const val MIN_CONFIDENCE = 3.0
        /** Bumped when [analyze] changes, so songs measured the old way are measured again. */
        private const val VERSION = 3

        /** Version 2 (no fade-out or intro measured) still reads; [MixTempo.measure] scans those songs again. */
        fun decode(s: String): Tempo? = runCatching {
            val p = s.split('|')
            when (p[0].toInt()) {
                VERSION -> Tempo(p[1].toDouble(), p[2].toDouble(), p[3].toLong(), p[4].toLong(), p[5].toLong(), p[6].toLong(), p[7].toLong(), p[8].toLong())
                2 -> Tempo(p[1].toDouble(), p[2].toDouble(), p[3].toLong(), p[4].toLong(), p[5].toLong(), p[6].toLong())
                else -> null
            }
        }.getOrNull()

        /** Whether a stored reading is from before [VERSION] 3. */
        fun isOld(s: String) = s.startsWith("2|")

        /**
         * Reads tempo and edges from a song's band energies ([VideoSync.bandFeatures]: log energy per band, one frame
         * every [frameMs]). Onsets are rises in band energy; the tempo is the autocorrelation lag (60–200 BPM) that
         * stands out most, weighted toward 120 BPM so a song's half or double time isn't picked over it; beats are
         * placed by sliding that period over the onsets near each end of the song. [offsetMs] is added to every time
         * read: a frame's energy is its whole window's, so half a window puts each frame at its window's middle.
         */
        fun analyze(bands: Array<FloatArray>, frameMs: Double, offsetMs: Double = 0.0): Tempo? {
            val frames = bands.firstOrNull()?.size ?: return null
            if (frames < 3000 / frameMs) return null
            val fps = 1000.0 / frameMs

            // Loudness per frame (all bands together), for the music's start and end.
            val loud = FloatArray(frames) { t ->
                var m = Float.NEGATIVE_INFINITY
                for (b in bands) m = max(m, b[t])
                var s = 0.0
                for (b in bands) s += exp((b[t] - m).toDouble())
                (m + ln(s)).toFloat()
            }
            val sorted = loud.sortedArray()
            val peak = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.lastIndex)]
            val floor = peak - SILENCE_BELOW_PEAK
            val smooth = 5
            fun audible(t: Int): Boolean {
                var n = 0
                for (i in t until min(frames, t + smooth)) if (loud[i] > floor) n++
                return n >= smooth - 1
            }
            val first = (0 until frames).firstOrNull(::audible) ?: return null
            val last = (frames - 1 downTo 0).firstOrNull(::audible) ?: return null
            if (last - first < 10 * fps) return null

            // Onset strength: summed rises in band energy, minus its local average, kept positive.
            val flux = FloatArray(frames)
            for (t in 1 until frames) {
                var s = 0f
                for (b in bands) { val d = b[t] - b[t - 1]; if (d > 0) s += d }
                flux[t] = s
            }
            val half = (0.2 * fps).toInt().coerceAtLeast(1)
            val pre = DoubleArray(frames + 1).also { for (i in 0 until frames) it[i + 1] = it[i] + flux[i] }
            val od = FloatArray(frames) { t ->
                val lo = max(0, t - half); val hi = min(frames, t + half + 1)
                max(0.0, flux[t] - (pre[hi] - pre[lo]) / (hi - lo)).toFloat()
            }

            // Tempo: autocorrelation over the music (up to two minutes of it, from its middle).
            val span = min(last - first, (120 * fps).toInt())
            val from = first + ((last - first) - span) / 2
            val to = from + span
            val lagMin = (fps * 60 / 200).toInt()
            val lagMax = (fps * 60 / 60).toInt() + 1
            // Autocorrelation out to four beats of the slowest tempo, so every candidate gets its multiples' support.
            val acfMax = lagMax * 4
            if (to - from <= acfMax * 2) return null
            val acf = DoubleArray(acfMax + 1)
            for (lag in lagMin..acfMax) {
                var s = 0.0
                for (t in from until to - lag) s += od[t].toDouble() * od[t + lag]
                acf[lag] = s / (to - from - lag)
            }
            fun weighted(lag: Int): Double {
                val bpm = 60 * fps / lag
                val prior = exp(-0.5 * sq(ln(bpm / 120.0) / ln(2.0) / 0.9))
                // A beat also lines up with itself two and four beats on (a bar), which a 3:2 or 4:3 cousin of
                // the tempo (a triplet feel, a syncopated hook) doesn't: those multiples back the true period.
                return (acf[lag] + 0.5 * acf[2 * lag] + 0.25 * acf[4 * lag]) * prior
            }
            val scores = (lagMin..lagMax).map { weighted(it) }
            val bestIdx = scores.indices.maxBy { scores[it] }
            val best = lagMin + bestIdx
            val mean = scores.average()
            val sd = sqrt(scores.sumOf { sq(it - mean) } / scores.size).takeIf { it > 1e-12 } ?: return null
            val confidence = (scores[bestIdx] - mean) / sd
            // Sub-frame period from a parabola through the peak and its neighbours.
            var lag = if (best in lagMin + 1 until lagMax) {
                val a = acf[best - 1]; val b = acf[best]; val c = acf[best + 1]
                val d = a - 2 * b + c
                best + (if (d < 0) (0.5 * (a - c) / d).coerceIn(-0.5, 0.5) else 0.0)
            } else best.toDouble()

            /** Onset strength landing on a comb of beats [period] apart, starting at [start], up to frame [b]. */
            fun comb(start: Double, b: Int, period: Double): Double {
                var s = 0.0
                var t = start
                while (t < b - 1) { s += interp(od, t); t += period }
                return s
            }

            /** The first beat in [a, b) of the comb that lands on the most onset strength. */
            fun phase(a: Int, b: Int, period: Double = lag): Double {
                var bestPhase = 0.0; var bestScore = -1.0
                var ph = 0.0
                while (ph < period) {
                    val s = comb(a + ph, b, period)
                    if (s > bestScore) { bestScore = s; bestPhase = ph }
                    ph += 0.5
                }
                return a + bestPhase
            }

            // Fast tempos are often a song's eighth notes (kick on the beat, hi-hat between). If every other "beat"
            // is clearly stronger, the song is at half that tempo and the strong ones are its beats; otherwise
            // (drum & bass: kick and snare both hit hard) the fast tempo stands. Only above 152: a rock song at
            // 145–150 (Mr. Brightside, 148) has a kick on 1 and 3 louder than its snare on 2 and 4, and was halved
            // to 74; the ballads this is for read 158–184 here (Hello, Ain't No Sunshine, Creep).
            if (60 * fps / lag > HALVE_ABOVE_BPM && 60 * fps / (2 * lag) >= 70) {
                val strong = phase(from, to, 2 * lag)
                val a = comb(strong, to, 2 * lag)
                val b = comb(strong + lag, to, 2 * lag)
                if (a > 1.25 * b) lag *= 2
            }
            // Fine tempo: the autocorrelation's peak is good to about a frame; a beat comb laid over the whole
            // stretch drifts off the onsets with even a tiny error, so the period whose best comb scores highest
            // is the exact one. (A 1% error is a beat's worth of drift over a minute, and a blend leans on the
            // ending song's beats being where its last bars put them.)
            run {
                var bestP = lag; var bestS = -1.0
                var p = lag * 0.985
                while (p <= lag * 1.015) {
                    var ph = 0.0
                    while (ph < p) {
                        val s = comb(from + ph, to, p)
                        if (s > bestS) { bestS = s; bestP = p }
                        ph += 1.0
                    }
                    p += lag * 0.0005
                }
                lag = bestP
            }
            val bpm = 60 * fps / lag

            val window = (20 * fps).toInt()
            val introAnchor = phase(first, min(last, first + window))
            // First beat at or after the music starts (a hair early still counts: onsets lead the peak slightly).
            var firstBeat = introAnchor
            while (firstBeat - lag >= first - 3) firstBeat -= lag
            while (firstBeat < first - 3) firstBeat += lag
            val outroFrom = max(first, last - window)
            val outroAnchor = phase(outroFrom, last + 1)
            var outroBeat = outroAnchor
            while (outroBeat + lag <= last) outroBeat += lag

            val (fadeOut, quietIntro) = edges(loud, first, last, fps)
            return Tempo(
                bpm = bpm,
                confidence = confidence,
                firstSoundMs = (first * frameMs + offsetMs).toLong(),
                lastSoundMs = (last * frameMs + offsetMs).toLong(),
                firstBeatMs = (firstBeat * frameMs + offsetMs).toLong(),
                outroBeatMs = (outroBeat * frameMs + offsetMs).toLong(),
                fadeOutMs = (fadeOut * frameMs).toLong(),
                quietIntroMs = (quietIntro * frameMs).toLong(),
            )
        }

        /**
         * How the song dies away and comes in, in frames: from where its level (averaged over a second) last stands
         * near the song's typical level to where its music ends, and from where its music starts to where that level
         * is first reached. [loud] is per-frame log power over the music [first]..[last].
         */
        private fun edges(loud: FloatArray, first: Int, last: Int, fps: Double): Pair<Int, Int> {
            // A second's level is its energy averaged (not its log): the quiet gaps between beats would otherwise weigh as
            // much as the beats, and hide a fade until it was nearly over.
            val ref = loud.max()
            val half = (fps / 2).toInt().coerceAtLeast(1)
            val sums = DoubleArray(loud.size + 1).also { for (i in loud.indices) it[i + 1] = it[i] + exp((loud[i] - ref).toDouble()) }
            fun level(t: Int): Double {
                val lo = max(first, t - half); val hi = min(last + 1, t + half + 1)
                return ln(((sums[hi] - sums[lo]) / (hi - lo)).coerceAtLeast(1e-30)) + ref
            }
            // The song's usual level: the median of its seconds.
            val seconds = (first..last step half).map(::level).sorted()
            val typical = seconds[seconds.size / 2]
            val reach = (EDGE_MAX_S * fps).toInt()
            // Back from the end: the last moment the song is still near its usual level begins its fade.
            var fadeFrom = last
            while (fadeFrom > max(first, last - reach) && level(fadeFrom) < typical - FADE_BELOW) fadeFrom--
            // On from the start: the intro is quiet until it first comes near the usual level.
            var fullFrom = first
            while (fullFrom < min(last, first + reach) && level(fullFrom) < typical - INTRO_BELOW) fullFrom++
            return (last - fadeFrom) to (fullFrom - first)
        }

        /** A song's edges are looked for this far in (s): a longer fade or intro counts as this long. */
        private const val EDGE_MAX_S = 20.0
        /** Under the song's typical level by this much (log power: 4.5 dB), its ending is fading. */
        private const val FADE_BELOW = 1.04
        /** Under it by this much (6 dB), its intro is still quiet. */
        private const val INTRO_BELOW = 1.38

        /** Below the song's loud parts by this much (natural log of power: 40 dB), it counts as silence. */
        private const val SILENCE_BELOW_PEAK = 9.2f
        /** A tempo read faster than this may be a song's eighth notes, and is halved when every other beat leads. */
        const val HALVE_ABOVE_BPM = 152.0

        private fun sq(x: Double) = x * x

        private fun interp(x: FloatArray, t: Double): Double {
            val i = floor(t).toInt()
            if (i < 0 || i + 1 >= x.size) return 0.0
            val f = t - i
            return x[i] * (1 - f) + x[i + 1] * f
        }
    }
}

/**
 * Scans songs, once each: their tempo and edges for Mix ([Tempo]) and their loudness for normalization
 * ([LoudnessMeter]). The song's audio is read from the phone when it's there ([local]: a download, the song
 * cache, a local file), else its smallest stream is fetched whole (1–4 MB, on Wi-Fi unless mobile data is allowed);
 * it's decoded to mono ~11 kHz for the tempo and key, and every channel is measured for its loudness. Results are
 * kept per recording scanned (`mix_tempo` and `song_loudness` prefs).
 *
 * Since 1.1.3 a scan is asked for the *form* that plays ([Loudness.formId]: the song, its video, the version picked for
 * it), and its figures are filed under that id: a version's loudness is the version's, never the song's ([sourceSongId]
 * is only where its audio may be found when the form's own copy isn't here).
 */
class MixTempo(
    private val context: Context,
    private val http: OkHttpClient,
    private val streams: StreamResolver,
    /**
     * Where a form's audio is on the phone, if it is (may copy it to the file it's given), else null. [songId] is the
     * queue's song it plays for: a picked version's download is the song's ([com.prism.music.AppContainer.audioOnPhone]).
     */
    private val local: (id: String, songId: String, scratch: File) -> android.net.Uri? = { _, _, _ -> null },
    /** Blocks while the playing song is still loading (a scan starting then competed with it); off the main thread. */
    private val yieldToPlaying: () -> Unit = {},
    /** Music is playing right now (DJ mode's quick scans then go one at a time). */
    private val playing: () -> Boolean = { false },
    /** Where each scanned song's outline goes, for the waveform progress bar (1.7.4). */
    private val waves: com.prism.music.data.SongWaves? = null,
    /** Where what's measured goes too, in one table that can be filtered (1.8.3: `song_traits`). */
    private val traits: com.prism.music.data.TraitsSink? = null,
    /** The sound analysis (sleep score, tags, similarity), read from the same decode ([com.prism.music.analysis]). */
    private val analyzer: com.prism.music.analysis.SongAnalyzer? = null,
    /**
     * The player is loading (buffering) right now. With [playing], what keeps a listener's walk ([measure]'s `eager`) at
     * background priority: its scans only run at default priority with nothing playing or loading.
     */
    private val buffering: () -> Boolean = { false },
) {
    private val prefs = context.getSharedPreferences("mix_tempo", Context.MODE_PRIVATE)
    /** Form id ([Loudness.formId]) -> integrated loudness (LUFS; NaN when it couldn't be measured). Also marks it as scanned. */
    private val loudPrefs = context.getSharedPreferences("song_loudness", Context.MODE_PRIVATE)
    /** Form id -> the [LUFS_VERSION] its loudness was measured with: one measured by another way is measured again. */
    private val loudVersion = context.getSharedPreferences("song_loudness_version", Context.MODE_PRIVATE)
    /** Form id -> its loudest sample (dBFS), measured with its loudness since 1.8.0: how far Normalize may lift it. */
    private val peakPrefs = context.getSharedPreferences("song_peak", Context.MODE_PRIVATE)
    /** Song id -> its key ([MusicKey.encode], or "none" when it has no clear one); DJ mode's harmonic ordering. */
    private val keyPrefs = context.getSharedPreferences("song_key", Context.MODE_PRIVATE)
    /** Form id -> when its scan last failed: a failure isn't forever (a file back on the phone, a read that went wrong). */
    private val failed = ConcurrentHashMap<String, Long>()
    /** Form or song id -> kept from being scanned ([skip]): a stream that can't play, so no figure can ever be had. */
    private val skippedPrefs = context.getSharedPreferences("mix_skipped", Context.MODE_PRIVATE)

    // The decode loops' [ease] asks this instance's player whether music is playing or loading.
    init { musicBusy = { playing() || buffering() } }
    /**
     * Whole scans at once (see [scanSlots]): decoding a whole song is the heaviest thing Prism does in the background,
     * so it's one unless a walk the listener started has the processor to itself ([mayScanTwice]) — then two, which
     * overlaps one song's decoding and analysis with the next's, and up to four for a listener's eager walk where the
     * heap has room ([admitted]).
     */
    private val scanSlots = ScanSlots(MAX_SCANS)
    /**
     * The two places every shared scan had before 1.9's eager walks ([admitted]): a walk that isn't the listener's (the
     * daily analysis, SmartMeasure) never goes past them, so its limits are what they were.
     */
    private val basePlaces = kotlinx.coroutines.sync.Semaphore(BASE_SCANS)
    /** The places past those, for a listener's walk ([measure]'s `eager`) only, each while the heap has room ([extraFits]). */
    private val extraPlaces = kotlinx.coroutines.sync.Semaphore(MAX_SCANS - BASE_SCANS)
    /** Taken while an extra place's heap check and its count are made as one ([admitted]). */
    private val extraLock = Any()
    /** Shared scans holding a place now (base or extra): what an extra place's heap check counts. */
    private val sharedRunning = java.util.concurrent.atomic.AtomicInteger()
    /** The width [walkWidth] last chose, for the per-song log line. */
    @Volatile private var lastWalkWidth = 0

    /**
     * Scratch copies a run that ended part-way through a scan left behind ([measure]'s are named per call, so a new run
     * doesn't overwrite them as it did the old per-form name): cleared once, before this run's first is made.
     */
    private val staleScratchSwept: Unit by lazy {
        runCatching {
            context.cacheDir.listFiles { f -> f.name.startsWith("mix_") && f.name.endsWith(".part") }?.forEach { it.delete() }
        }
        Unit
    }

    /**
     * Whether [id]'s scan failed so lately that it isn't worth asking again yet (1.2.1). It used to be for the rest of
     * the run: one transient failure — READ_MEDIA_AUDIO revoked, a half-copied file, an SD card out for a moment —
     * kept that recording unmeasured (and so unnormalized) until Prism restarted.
     */
    private fun hasFailed(id: String): Boolean =
        failed[id]?.let { android.os.SystemClock.elapsedRealtime() - it < FAILED_RETRY_MS } == true

    /**
     * Whether [id] (a form, or a song kept with the form it plays as) is one the listener has kept from being scanned
     * ([skip]): a stream that can't play, a file that won't decode. Its figure can't be had, so no scan starts for it.
     */
    fun skipped(id: String): Boolean = skippedPrefs.getBoolean(id, false)

    /** Keeps [ids] from being scanned, now and after a restart: "Measure songs now" leaves them out, and no scan starts. */
    fun skip(ids: Collection<String>) {
        val keep = ids.filter { it.isNotBlank() }.toSet()
        if (keep.isEmpty()) return
        skippedPrefs.edit().apply { keep.forEach { putBoolean(it, true) } }.apply()
        failed.keys.removeAll(keep)
    }

    /** Lets [ids] be scanned again ([skip]). */
    fun unskip(ids: Collection<String>) {
        val again = ids.filter { it.isNotBlank() }.toSet()
        if (again.isEmpty()) return
        skippedPrefs.edit().apply { again.forEach { remove(it) } }.apply()
        failed.keys.removeAll(again)
    }

    /** Lets every song kept from being scanned be scanned again ([skip]). */
    fun unskipAll() = skippedPrefs.edit().clear().apply()

    /**
     * Forgets what was measured of [id] as a song's sound for Mix (tempo, edges, key, DJ mode's quick scan), so it's
     * measured again. Its loudness and peak stay (1.1.3): a figure belongs to the recording it was measured from (a
     * [Loudness.formId]), and a pick changing says which recording plays next, not that this one's figure was wrong.
     */
    fun forget(id: String) {
        for (p in listOf(prefs, keyPrefs, quickPrefs)) p.edit().remove(id).apply()
        failed.remove(id)
        traits?.forget(id)
    }

    /** Every song measured so far, whole or by a quick scan (what [measuredCount] counts). */
    fun measuredIds(): Set<String> = loudPrefs.all.keys + quickPrefs.all.keys

    /**
     * What the prefs hold of [id], as a `song_traits` row (1.8.3's one-time copy). Its energy goes without brightness,
     * which wasn't kept before 1.8.3 ([Energy.of]).
     */
    fun traitsFromPrefs(id: String): com.prism.music.data.SongTraits? {
        if (scanned(id)) {
            val tempo = cached(id)
            val lufs = loudness(id)
            return com.prism.music.data.SongTraits(id, tempo, key(id), lufs, Energy.of(lufs, tempo?.confidence, null), whole = true)
        }
        val (bpm, confidence, lufs) = quick(id) ?: return null
        val tempo = if (bpm > 0) Tempo(bpm, confidence, 0, 0, 0, 0) else null
        return com.prism.music.data.SongTraits(id, tempo, key(id), lufs, Energy.of(lufs, tempo?.confidence, null), whole = false)
    }

    fun cached(id: String): Tempo? = prefs.getString(id, null)?.let(Tempo::decode)

    /** How many songs have been measured so far, whole or by a quick scan: what a calm ↔ energetic radio has to go by. */
    fun measuredCount(): Int = (loudPrefs.all.keys + quickPrefs.all.keys).size

    /** The form's measured loudness (integrated LUFS), once it's been scanned: the recording heard, not its song's. */
    fun loudness(id: String): Float? = loudPrefs.getFloat(id, Float.NaN).takeIf { !it.isNaN() }

    /** Whether the form's stored loudness is from the current measurement (1.8.5: every channel; 1.1.3: of this form). */
    fun loudnessCurrent(id: String): Boolean = loudVersion.getInt(id, 0) >= LUFS_VERSION

    /** Measured before the loudness heard every channel: it's measured again when Normalize wants it. */
    private fun loudnessOld(id: String) = loudPrefs.contains(id) && !loudnessCurrent(id)

    /** The song's loudest sample (dBFS), once it's been scanned (by 1.8.0 or later). */
    fun peak(id: String): Float? = peakPrefs.getFloat(id, Float.NaN).takeIf { !it.isNaN() }

    /** Measured before peaks were (1.8.0): Normalize can lift it no more than 6 dB until it's scanned again. */
    private fun noPeak(id: String) = loudness(id) != null && !peakPrefs.contains(id)

    /**
     * Whether [id]'s normalization figure is one the player can use as it is: measured with the current meter
     * ([LUFS_VERSION], every channel) and with its peak (the lift's headroom), or measured and found to have nothing
     * measurable (silence: a scan that would say the same again). A song without one is work for the analysis walk, whose
     * scan measures it on the way ([measure]).
     */
    fun normalizationReady(id: String): Boolean = normalizationReady(
        scanned = loudPrefs.contains(id), lufs = loudness(id), current = loudnessCurrent(id), hasPeak = peakPrefs.contains(id),
    )

    /** The song's key once it's been scanned for one (null for none clear, or not scanned yet). */
    fun key(id: String): MusicKey? = keyPrefs.getString(id, null)?.let(MusicKey::decode)

    /** Scanned for its key by the current [KeyDetector] (with or without a clear answer). */
    fun keyed(id: String) = keyPrefs.getString(id, null)?.let { it.startsWith("${MusicKey.VERSION}|") || it == "none:${MusicKey.VERSION}" } == true

    private fun scanned(id: String) = loudPrefs.contains(id)

    /** Scanned before the song's fade-out and intro were measured (for Mix's Auto length): scanned again once. */
    private fun old(id: String) = prefs.getString(id, null)?.let(Tempo::isOld) == true

    internal class Scan(
        val tempo: Tempo?, val lufs: Float?, val key: MusicKey?, val peakDb: Float?, val brightness: Double?,
        /** The sound analysis' descriptors, when the scan was asked for them ([com.prism.music.analysis.SongAnalyzer]). */
        val features: com.prism.music.analysis.SongFeatures? = null,
        /** The tagger's 16 kHz windows ([com.prism.music.analysis.TaggerTap]), when its model is on the phone. */
        val tagWindows: List<FloatArray> = emptyList(),
    )

    // ---------------------------------------------------------------- DJ mode's quick scan

    /** Song id -> "bpm|confidence|lufs" from a [QuickScan] (the full scan's figures win when there are both). */
    private val quickPrefs = context.getSharedPreferences("dj_quick", Context.MODE_PRIVATE)
    /** A few quick scans at once (each is a third of a song, at background priority); separate from the full scans. */
    private val quickGate = kotlinx.coroutines.sync.Semaphore(QUICK_AT_ONCE)

    enum class QuickResult { KEYED, NEEDS_NETWORK, FAILED }

    /** The tempo DJ mode goes by: the full scan's when it's steady, else the quick scan's when that's steady. */
    fun djBpm(id: String): Double? = cached(id)?.takeIf { it.steady }?.bpm ?: quick(id)?.takeIf { it.second >= Tempo.MIN_CONFIDENCE }?.first

    /** The loudness DJ mode goes by (its energy): measured whole, else from the quick scan. */
    fun djLoudness(id: String): Float? = loudness(id) ?: quick(id)?.third

    private fun quick(id: String): Triple<Double, Double, Float?>? = quickPrefs.getString(id, null)?.split('|')?.let { p ->
        val bpm = p.getOrNull(0)?.toDoubleOrNull() ?: return null
        Triple(bpm, p.getOrNull(1)?.toDoubleOrNull() ?: 0.0, p.getOrNull(2)?.toFloatOrNull()?.takeIf { !it.isNaN() })
    }

    /**
     * DJ mode's look at a song: its key, tempo and loudness from three stretches of it ([QuickScan]), fetched by range
     * when it isn't on the phone ([network] allowing). A song already scanned for its key is [QuickResult.KEYED] at once.
     */
    suspend fun quickScan(
        id: String, network: Boolean, priority: Int = android.os.Process.THREAD_PRIORITY_BACKGROUND,
        /** A job Android scheduled (charging, screen off), which has limits of its own rather than [BackgroundBudget]'s. */
        scheduled: Boolean = false,
    ): QuickResult {
        if (keyed(id)) return QuickResult.KEYED
        if (hasFailed(id)) return QuickResult.FAILED
        // While music plays, one at a time (Reddit 1.7: "DJ mode is so laggy": three decodes beside playback were too
        // much for mid-range phones); while paused, a few at once.
        // A scheduled job does one at a time, with music off, and doesn't wait behind scans held while the listener's away.
        if (scheduled) return quickScanNow(id, network, priority, scheduled = true)
        return quickGate.withPermit { if (playing()) playingGate.withLock { quickScanNow(id, network, priority, scheduled) } else quickScanNow(id, network, priority, scheduled) }
    }

    /** One quick scan at a time while music plays ([quickScan]). */
    private val playingGate = kotlinx.coroutines.sync.Mutex()

    private suspend fun quickScanNow(id: String, network: Boolean, priority: Int, scheduled: Boolean): QuickResult {
        if (keyed(id)) return QuickResult.KEYED
        return run {
            withContext(Dispatchers.IO) {
                val started = System.nanoTime()
                val before = android.os.Process.getThreadPriority(android.os.Process.myTid())
                android.os.Process.setThreadPriority(priority)
                runCatching { yieldToPlaying() }
                AudioDiagnostics.log("background", "DJ quick scan of $id started")
                try {
                    val (r, bytes) = BackgroundBudget.asJob(scheduled) { quickRead(id, network) } ?: return@withContext QuickResult.NEEDS_NETWORK
                    keyPrefs.edit().putString(id, r.key?.encode() ?: "none:${MusicKey.VERSION}").apply()
                    quickPrefs.edit().putString(id, "${r.tempo?.bpm ?: 0.0}|${r.tempo?.confidence ?: 0.0}|${r.lufs ?: Float.NaN}").apply()
                    traits?.record(com.prism.music.data.SongTraits(id, r.tempo, r.key, r.lufs, Energy.of(r.lufs, r.tempo?.confidence, r.brightness), whole = false))
                    Log.i(
                        TAG, "quick-scanned $id in ${(System.nanoTime() - started) / 1_000_000} ms (${bytes / 1024} KB): key " +
                            (r.key?.let { "${it.name} (${it.camelot})" } ?: "unclear") + ", " +
                            (r.tempo?.let { "%.1f BPM (confidence %.1f)".format(it.bpm, it.confidence) } ?: "no clear beat"),
                    )
                    QuickResult.KEYED
                } catch (e: Exception) {
                    Log.w(TAG, "quick scan of $id failed: $e")
                    failed[id] = android.os.SystemClock.elapsedRealtime()
                    QuickResult.FAILED
                } finally {
                    android.os.Process.setThreadPriority(before)
                    AudioDiagnostics.log("background", "DJ quick scan of $id ended after ${(System.nanoTime() - started) / 1_000_000} ms")
                }
            }
        }
    }

    /** The quick scan's result and the bytes it downloaded; null when the song isn't on the phone and [network] says no. */
    private fun quickRead(id: String, network: Boolean): Pair<QuickScan.Result, Long>? {
        val scratch = File(context.cacheDir, "djq_$id.part")
        val ex = MediaExtractor()
        var ranged: RangedSource? = null
        try {
            var durationMs = 0L
            val uri = local(id, id, scratch)
            if (uri != null) ex.setDataSource(context, uri, null)
            else {
                if (!network || id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX)) return null
                val a = streams.analysisAudio(id)
                if (a.contentLength <= 0) throw java.io.IOException("the stream's length is unknown")
                ranged = RangedSource(http, a.url, a.contentLength)
                ex.setDataSource(ranged)
                durationMs = a.durationSec * 1000
            }
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: throw java.io.IOException("no audio track")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            if (fmt.containsKey(MediaFormat.KEY_DURATION)) durationMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000
            if (durationMs <= 0) throw java.io.IOException("the song's length is unknown")
            val (pieces, sr) = QuickScan.decode(ex, track, QuickScan.windows(durationMs)) ?: throw java.io.IOException("couldn't decode its audio")
            // The extractor takes a failed read for the end of the song. A key from part of one isn't kept (a link that
            // ran out while the scan waited for the listener to come back, say); it's asked again another time.
            ranged?.failure?.let { throw it }
            return QuickScan.analyse(pieces, sr) to (ranged?.fetched ?: 0L)
        } finally {
            ex.release()
            ranged?.close()
            scratch.delete()
        }
    }

    /**
     * Scans the song now if it hasn't been ([network]: whether its audio may be downloaded when it isn't on the phone),
     * and returns its tempo; null when it has none that's clear, or it can't be scanned yet. [edges]: a song scanned
     * before its fade-out and intro were measured is scanned again (only Crossfade's automatic length needs them), and
     * with [key], one scanned before its key was (DJ mode), with [wave], one with no outline for the waveform bar, and
     * with [peak], one scanned before its peak was, or before its loudness heard every channel (Normalize).
     *
     * [id] is the form scanned ([Loudness.formId]): the recording that actually plays, whose figure is what Normalize
     * needs. [sourceSongId] is the queue's song it plays for, when that's another id (a picked version, a video): where
     * its audio may be found on the phone when the form's own copy isn't ([local]).
     *
     * [priority] (1.2.1): this scan is for the form being heard, whose volume waits for it ([LoudnessCatchUp]'s first
     * seconds), so other scans make way for it ([ScanPriority]). [deferToPlaying]: this scan belongs to a background
     * walk (the settings' "Measure songs now"): it starts no song while the heard form's scan waits, and gives up its
     * own where it next checks ([ease]) so that figure lands in the window rather than behind whole songs nobody is
     * hearing. A scan given up this way isn't a failure — the form is still unmeasured, so a later walk takes it up.
     */
    suspend fun measure(
        id: String, network: Boolean = true, edges: Boolean = true, key: Boolean = false, wave: Boolean = false, peak: Boolean = false,
        sourceSongId: String? = null, priority: Boolean = false, deferToPlaying: Boolean = false,
        /** The sound analysis wants this song (Settings → Sound analysis): scanned again when it has no current one. */
        analyse: Boolean = false,
        /**
         * The sound analysis this song already has is from older descriptors or an older tagger: scanned again to redo it.
         * Playback asks for this of the song being heard, so a version's change reaches the songs the listener actually
         * plays instead of waiting for the daily job to come round.
         */
        refresh: Boolean = false,
        /** A job Android scheduled (charging, screen off), with limits of its own rather than [BackgroundBudget]'s. */
        scheduled: Boolean = false,
        /**
         * A walk the listener started and is waiting on (the settings' "Measure songs now", "Analyse now"). Per song, with
         * nothing playing or loading and the phone not severely hot, its scan runs at default priority instead of
         * background ([scanThreadPriority]); and it may take a third or fourth place where the heap has room for it
         * ([extraFits], [walkWidth]). Every other scan keeps the background priority and the two places it always had.
         */
        eager: Boolean = false,
    ): Tempo? {
        // The analyses this scan would redo: the recording's, and the song's own when it plays as that recording (a
        // version picked for it, a file matched to it) — the song's row is the one its page shows, so it counts as work.
        fun wantsAnalysis(x: String) = (analyse && analyzer?.needs(x) == true) || (refresh && analyzer?.stale(x) == true)
        fun outOfDate() = wantsAnalysis(id) || (sourceSongId?.takeIf { it != id }?.let(::wantsAnalysis) == true)
        fun done() = scanned(id) && !(edges && old(id)) && !(key && !keyed(id)) && !(wave && waves?.has(id) == false) &&
            !(peak && (noPeak(id) || loudnessOld(id))) && !outOfDate()
        // Kept from being scanned ([skip]): its figure can't be had, so neither a walk nor a play asks again.
        if (skipped(id) || (sourceSongId != null && skipped(sourceSongId))) return cached(id)
        if (done() || hasFailed(id)) return cached(id)
        if (priority) scanPriority.playingWants()
        // This call's own copy of the form's audio, when it's copied off the phone's caches ([local]): its own name, as it
        // is now taken before the place ([withScanSlot]), where two calls for the same form could otherwise share one.
        var scratch: File? = null
        try {
            // A walk starts no song while the form being heard is waiting for its own scan.
            if (deferToPlaying) while (scanPriority.anyPlaying()) kotlinx.coroutines.delay(PLAYING_SCAN_POLL_MS)
            // Waiting for the player to finish loading is the player's, not this scan's: done before the lock is taken,
            // so a scan the volume is waiting for isn't held behind it.
            withContext(Dispatchers.IO) { runCatching { yieldToPlaying() } }
            // Decided per song, here, and never part-way through one: the thread priority, and whether it may share.
            val note = ScanNote(eager = eager)
            note.priority = scanThreadPriority(eager)
            note.freeHeap = freeHeap()
            note.width = lastWalkWidth
            note.two = deferToPlaying && mayScanTwice(note.freeHeap)
            // Where its audio is read from, before its place is taken (1.9): a stream's address is a network lookup (and
            // a signature solved), which used to hold a place no decode could use meanwhile.
            val located = withContext(Dispatchers.IO) {
                withThreadPriority(note.priority) {
                    val t = System.nanoTime()
                    runCatching {
                        staleScratchSwept
                        val file = File.createTempFile("mix_", ".part", context.cacheDir).also { scratch = it }
                        locate(id, network, sourceSongId, file, note)
                    }.also { note.locateMs = (System.nanoTime() - t) / 1_000_000 }
                }
            }
            located.exceptionOrNull()?.let { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(TAG, "scan of $id failed: $e")
                note.result = "failed before its place"
                logScan(id, note)
                failed[id] = android.os.SystemClock.elapsedRealtime()
                return cached(id)
            }
            // Not on the phone, and no network for it now.
            val source = located.getOrNull() ?: return cached(id)
            val file = scratch!!
            val waitFrom = System.nanoTime()
            return withScanSlot(note.two, eager, note) {
                note.waitMs = (System.nanoTime() - waitFrom) / 1_000_000
                if (done()) return@withScanSlot cached(id)
                withContext(Dispatchers.IO) {
                    if (deferToPlaying) scanPriority.markWalkScan(true)
                    try {
                        val started = System.nanoTime()
                        // Decoding a whole song is heavy: at background priority, so the playing song's own loading comes
                        // first; a listener's walk with nothing playing at default ([scanThreadPriority]).
                        val before = android.os.Process.getThreadPriority(android.os.Process.myTid())
                        android.os.Process.setThreadPriority(note.priority)
                        // Raised for a listener's walk: [ease] puts it back to background the moment music plays or loads.
                        raised.set(note.priority < android.os.Process.THREAD_PRIORITY_BACKGROUND)
                        AudioDiagnostics.log("background", "song scan of $id started (Normalize/Crossfade/DJ)")
                        // Any scan reads the sound analysis' descriptors too when the song has none yet (they come from
                        // the same decode, for a fraction of its cost); the tagger's windows only when its model is here.
                        val describe = listOfNotNull(id, sourceSongId?.takeIf { it != id }).any { analyzer?.needs(it) == true }
                        val tagger = describe && analyzer?.taggerReady() == true
                        // The key pass' spare thread runs at the scan's own priority when that's above background.
                        val passPriority = note.priority.takeIf { it != android.os.Process.THREAD_PRIORITY_BACKGROUND }
                        val r = try {
                            runCatching { BackgroundBudget.asJob(scheduled) { scan(id, source, file, describe, tagger, note, passPriority) } }
                                .onFailure { if (it !is ScansAbandoned) Log.w(TAG, "scan of $id failed: $it") }
                        } finally {
                            raised.set(false)
                            android.os.Process.setThreadPriority(before)
                            AudioDiagnostics.log("background", "song scan of $id ended after ${(System.nanoTime() - started) / 1_000_000} ms")
                        }
                        note.result = when (r.exceptionOrNull()) {
                            null -> "measured"
                            is kotlinx.coroutines.CancellationException -> "stopped"
                            is ScansAbandoned -> "gave way to the song playing"
                            else -> "failed"
                        }
                        logScan(id, note)
                        // A scan the listener stopped (a second tap on the settings' "Measure songs now", or Prism going) isn't
                        // the song's failure: it's measured next time, not set aside as failed for the rest of the run.
                        (r.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { throw it }
                        // Nor is one a walk gave up for the form being heard: nothing is kept of it, and it's walked again.
                        if (r.exceptionOrNull() is ScansAbandoned) return@withContext cached(id)
                        val s = r.getOrNull()
                        when {
                            r.isFailure -> { failed[id] = android.os.SystemClock.elapsedRealtime(); cached(id) }
                            s == null -> cached(id) // (a scan that didn't fail has its figures: see [locate] for "not here")
                            else -> {
                                prefs.edit().putString(id, s.tempo?.encode() ?: "none").apply()
                                loudPrefs.edit().putFloat(id, s.lufs ?: Float.NaN).apply()
                                // A figure that couldn't be worked out (silence, or a file that decodes to nothing) isn't
                                // "measured": leaving it current would keep the form at 0 dB for good, as a figure from
                                // the current scan is never asked for again (1.2.1).
                                if (s.lufs != null) loudVersion.edit().putInt(id, LUFS_VERSION).apply()
                                else loudVersion.edit().remove(id).apply()
                                peakPrefs.edit().putFloat(id, s.peakDb ?: Float.NaN).apply()
                                keyPrefs.edit().putString(id, s.key?.encode() ?: "none:${MusicKey.VERSION}").apply()
                                traits?.record(com.prism.music.data.SongTraits(id, s.tempo, s.key, s.lufs, Energy.of(s.lufs, s.tempo?.confidence, s.brightness), whole = true))
                                val ms = (System.nanoTime() - started) / 1_000_000
                                val t = s.tempo
                                Log.i(TAG, "scanned $id in $ms ms: loudness ${s.lufs?.let { "%.1f LUFS".format(it) } ?: "unknown"}, " +
                                    (if (t == null) "no clear music" else "%.1f BPM (confidence %.1f), music %d–%d ms, first beat %d ms"
                                        .format(t.bpm, t.confidence, t.firstSoundMs, t.lastSoundMs, t.firstBeatMs)) +
                                    ", key ${s.key?.let { "${it.name} (${it.camelot}, confidence %.3f)".format(it.confidence) } ?: "unclear"}")
                                // The analysis last: its tagger's inference never holds up the figure Normalize waits for.
                                s.features?.let { f ->
                                    val a = System.nanoTime()
                                    runCatching { BackgroundBudget.asJob(scheduled) { analyzer?.record(id, sourceSongId, f, s.tagWindows) } }
                                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; Log.w(TAG, "analysis of $id failed: $it") }
                                    Log.i(TAG, "analysed $id in ${(System.nanoTime() - a) / 1_000_000} ms after its scan (${s.tagWindows.size} tagger windows)")
                                }
                                t
                            }
                        }
                    } finally {
                        if (deferToPlaying) scanPriority.markWalkScan(false)
                    }
                }
            }
        } finally {
            if (priority) scanPriority.playingDone()
            scratch?.delete()
        }
    }

    /**
     * Holds a whole scan's place. A walk's scan ([measure]'s `deferToPlaying`) may share the processor with others when
     * [mayScanTwice] ([shared]): two at once, as always, and a listener's walk ([eager]) a third and a fourth where the
     * heap has room ([admitted]). Every other scan, and a walk's on a phone that can't, has the slots to itself — the
     * same one-at-a-time the scans always had.
     */
    private suspend fun <T> withScanSlot(shared: Boolean, eager: Boolean, note: ScanNote, block: suspend () -> T): T {
        if (!shared) {
            note.place = "alone"
            return scanSlots.with(shared = false, block = block)
        }
        return admitted(eager, note) { scanSlots.with(shared = true, block = block) }
    }

    /**
     * A shared scan's admission: one of the two places every shared scan had ([basePlaces], waited for as before), or,
     * for a listener's walk only, a place past them ([extraPlaces]) taken only while the heap has room for one more song
     * beside those running ([extraFits]: looked at again each time, so a scan waits rather than risk the heap). An eager
     * scan looks every [EXTRA_POLL_MS] for either; nothing is failed for want of a place.
     */
    private suspend fun <T> admitted(eager: Boolean, note: ScanNote, block: suspend () -> T): T {
        if (!eager) {
            basePlaces.acquire()
            note.place = "shared"
            return holding(basePlaces, note, block)
        }
        while (true) {
            if (basePlaces.tryAcquire()) {
                note.place = "shared"
                return holding(basePlaces, note, block)
            }
            // Past the two only with nothing playing or loading: four decodes beside the music could make it stutter.
            if (extraPlaces.availablePermits > 0 && !playing() && !buffering()) {
                // The heap's check, the place and the count together: two scans looking at once could otherwise both
                // see room for one more, before either had counted itself.
                val free = synchronized(extraLock) {
                    val f = freeHeap()
                    if (extraFits(f, sharedRunning.get()) && extraPlaces.tryAcquire()) { sharedRunning.incrementAndGet(); f } else null
                }
                if (free != null) {
                    note.place = "extra"
                    note.freeHeap = free
                    return holding(extraPlaces, note, block, counted = true)
                }
            }
            kotlinx.coroutines.delay(EXTRA_POLL_MS)
        }
    }

    /** Holds [gate]'s place for [block], counted as running ([counted]: already counted when it was let in). */
    private suspend fun <T> holding(
        gate: kotlinx.coroutines.sync.Semaphore, note: ScanNote, block: suspend () -> T, counted: Boolean = false,
    ): T {
        try {
            note.running = if (counted) sharedRunning.get() else sharedRunning.incrementAndGet()
            return block()
        } finally {
            sharedRunning.decrementAndGet()
            gate.release()
        }
    }

    /** [mayScanTwice]'s rule, on its own so it can be read (and tested) without a phone ([twoAtOnce]). */
    internal fun mayScanTwice(freeHeap: Long = freeHeap()): Boolean {
        val runtime = Runtime.getRuntime()
        return twoAtOnce(
            cores = runtime.availableProcessors(),
            where = BackgroundBudget.where(),
            slow = slowPhone(),
            // Unknown counts as low: a second song's samples aren't risked on a phone that won't say.
            lowRam = runCatching { context.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice }.getOrNull() ?: true,
            freeHeap = freeHeap,
            maxHeap = runtime.maxMemory(),
        )
    }

    /**
     * How many songs a walk the listener started may measure at once ([measure]'s `eager`): one where [mayScanTwice]
     * says no or the phone is severely hot; else two, three or four by the heap and cores ([walkWidthOf]). Read when a
     * walk starts; each song past the second still waits for room in the heap ([extraFits]).
     */
    fun walkWidth(): Int {
        val runtime = Runtime.getRuntime()
        val free = freeHeap()
        val width = if (!mayScanTwice(free)) 1 else walkWidthOf(
            maxHeap = runtime.maxMemory(), freeHeap = free, cores = runtime.availableProcessors(), thermalStatus = thermalStatus(),
        )
        lastWalkWidth = width
        Log.i(SCAN_TAG, "walk width $width (free heap ${free / MB} MB of ${runtime.maxMemory() / MB} MB, ${runtime.availableProcessors()} cores)")
        return width
    }

    /** Heap the app may still take: its limit less what it uses now. */
    private fun freeHeap(): Long {
        val runtime = Runtime.getRuntime()
        return runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
    }

    /** [android.os.PowerManager.getCurrentThermalStatus], null where Android doesn't say (before 10) or it can't be read. */
    private fun thermalStatus(): Int? = if (android.os.Build.VERSION.SDK_INT < 29) null else runCatching {
        context.getSystemService(android.os.PowerManager::class.java)?.currentThermalStatus
    }.getOrNull()

    /** The priority this song's scan runs at ([scanThreadPriorityOf]), from what the phone says now. */
    private fun scanThreadPriority(eager: Boolean): Int {
        if (!eager) return android.os.Process.THREAD_PRIORITY_BACKGROUND
        val busy = runCatching { playing() || buffering() }.getOrDefault(true)
        return scanThreadPriorityOf(eager = true, busy = busy, thermalStatus = thermalStatus())
    }

    /** [block] at [priority] on this thread, and the thread's own priority back after. */
    private inline fun <T> withThreadPriority(priority: Int, block: () -> T): T {
        val before = android.os.Process.getThreadPriority(android.os.Process.myTid())
        android.os.Process.setThreadPriority(priority)
        try { return block() } finally { android.os.Process.setThreadPriority(before) }
    }

    /** What one song's scan did, for its line in the log ([logScan]). */
    private class ScanNote(val eager: Boolean) {
        var priority = android.os.Process.THREAD_PRIORITY_BACKGROUND
        var freeHeap = 0L
        var width = 0
        var two = false
        var place = "-"
        var running = 0
        var waitMs = 0L
        var locateMs = 0L
        var from = "-"
        var downloadMs = 0L
        var decodeMs = -1L
        /** Of [decodeMs]: waiting on the codec, reading the source, and the work on each buffer ([decodeSplit]). */
        var codecMs = 0L
        var readMs = 0L
        var workMs = 0L
        /** Of [decodeMs]: in [MixTempo.ease] (giving way to playback, the touch, the background budget). */
        var easeMs = 0L
        /** Of [decodeMs]: handing input to the codec (queue and the extractor's advance), handing outputs back. */
        var queueMs = 0L
        var releaseMs = 0L
        /** Of [decodeMs]: opening the source and the codec; the loop as a whole (the rest is the ending and closing). */
        var setupMs = 0L
        var loopMs = 0L
        var analyseMs = -1L
        var audioSec = 0.0
        var result = "-"
    }

    /** One line a song ([measure]): where its time went, where its audio came from, and how it was run. */
    private fun logScan(id: String, n: ScanNote) {
        val perSecond = if (n.audioSec > 0 && n.decodeMs >= 0) " (%.1f ms decoding per second of audio)".format(n.decodeMs / n.audioSec) else ""
        Log.i(
            SCAN_TAG,
            "$id ${n.result}: decode ${n.decodeMs} ms (setup ${n.setupMs}, loop ${n.loopMs}: codec waits ${n.codecMs}, reading ${n.readMs}, queueing ${n.queueMs}, per-buffer work ${n.workMs}, releasing ${n.releaseMs}, easing ${n.easeMs}; ending ${n.decodeMs - n.setupMs - n.loopMs}), analysis ${n.analyseMs} ms, ${"%.1f".format(n.audioSec)} s of audio$perSecond" +
                ", from ${n.from} (found in ${n.locateMs} ms${if (n.downloadMs > 0) ", downloaded in ${n.downloadMs} ms" else ""})" +
                ", waited ${n.waitMs} ms for a place (${n.place}, ${n.running} running, walk width ${n.width})" +
                ", priority ${n.priority}${if (n.eager) " (eager walk)" else ""}" +
                ", free heap ${n.freeHeap / MB} MB, two at once ${if (n.two) "yes" else "no"}",
        )
    }

    /** Where a form's audio is read from ([locate]). */
    private sealed class Source {
        class Phone(val uri: android.net.Uri) : Source()
        class Stream(val audio: StreamResolver.AnalysisStream) : Source()
    }

    /**
     * Where [id]'s audio is: on the phone (copied into [file] when it's in a cache), else its stream's address. Null when
     * it isn't on the phone and [network] doesn't allow fetching it.
     */
    private fun locate(id: String, network: Boolean, sourceSongId: String?, file: File, note: ScanNote): Source? {
        val uri = local(id, sourceSongId ?: id, file)
        if (uri != null) {
            note.from = "the phone"
            return Source.Phone(uri)
        }
        if (!network || id.startsWith(com.prism.music.data.model.Song.LOCAL_PREFIX)) return null
        note.from = "the network"
        return Source.Stream(streams.analysisAudio(id))
    }

    /** The form's scan, from [source] ([locate]); [file] is the call's scratch copy. */
    private fun scan(
        id: String, source: Source, file: File, describe: Boolean, tagger: Boolean, note: ScanNote, passPriority: Int?,
    ): Scan {
        /** [decode], timed, and the audio's length noted. */
        fun timed(decode: () -> Decoded?): () -> Decoded = {
            val t = System.nanoTime()
            val d = try { decode() } finally {
                note.decodeMs = (System.nanoTime() - t) / 1_000_000
                decodeSplit.get()!!.let { s ->
                    note.codecMs = s[0] / 1_000_000; note.readMs = s[1] / 1_000_000; note.workMs = s[2] / 1_000_000; note.easeMs = s[3] / 1_000_000
                    note.queueMs = s[4] / 1_000_000; note.releaseMs = s[5] / 1_000_000; note.setupMs = s[6] / 1_000_000; note.loopMs = s[7] / 1_000_000
                }
            }
            d?.also { note.audioSec = it.count.toDouble() / it.rate } ?: throw java.io.IOException("couldn't decode its audio")
        }
        /** [analyse], its time after the decode noted. */
        fun analysed(decode: () -> Decoded, onSamples: (FloatArray, Int, Int) -> Unit): Scan {
            val t = System.nanoTime()
            try {
                return analyse(decode, onSamples = onSamples, describe = describe, passPriority = passPriority)
            } finally {
                note.analyseMs = (System.nanoTime() - t) / 1_000_000 - note.decodeMs.coerceAtLeast(0)
            }
        }
        try {
            val a = when (source) {
                is Source.Phone -> return analysed(timed { decodeAll(source.uri, describe, tagger) }, onSamples(id))
                is Source.Stream -> source.audio
            }
            if (a.contentLength <= 0) {
                // The stream won't say how long it is, so its bytes can't be asked for by range: fetched whole first,
                // as every stream used to be.
                Log.d(TAG, "downloading $id to scan it (its length is unknown)")
                note.from = "the network (whole)"
                val t = System.nanoTime()
                http.newCall(Request.Builder().url(a.url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw java.io.IOException("audio returned HTTP ${r.code}")
                    file.outputStream().use { out -> r.body.byteStream().copyTo(out) }
                }
                note.downloadMs = (System.nanoTime() - t) / 1_000_000
                return analysed(timed { decodeAll(android.net.Uri.fromFile(file), describe, tagger) }, onSamples(id))
            }
            // Decoded as it arrives rather than downloaded whole first (1.9): the smallest stream is what the scan
            // reads either way, and only what's needed for the first [MAX_SECONDS] is fetched at all. Its blocks are
            // fetched one ahead while the decoder works, so the network and the decoding overlap.
            Log.d(TAG, "streaming $id to scan it")
            note.from = "the network (streamed)"
            val ranged = RangedSource(http, a.url, a.contentLength, prefetch = true)
            try {
                // Its outline and debug copy are kept only if the stream was read whole: a failed read is the
                // extractor's end of the song, and an outline of its first seconds would outlive the discarded
                // figure (SongWaves.has would then stop the song being measured again).
                val scan = analysed(
                    timed { decodeAll(ranged, describe, tagger) },
                    onSamples = { pcm, count, rate -> if (ranged.failure == null) keepSamples(id, pcm, count, rate) },
                )
                // A read that failed is the extractor's end of the song: a figure from part of one isn't kept (it's
                // asked again another time), as the quick scan does with the same source.
                ranged.failure?.let { throw it }
                return scan
            } finally {
                ranged.close()
            }
        } finally {
            file.delete()
        }
    }

    /** What a scan reads from the samples it decoded once, beside the figures proper ([analyse]). */
    private fun onSamples(id: String): (FloatArray, Int, Int) -> Unit = { pcm, count, rate -> keepSamples(id, pcm, count, rate) }

    private fun keepSamples(id: String, pcm: FloatArray, count: Int, rate: Int) {
        // The waveform progress bar's outline, from the same audio (1.7.4).
        waves?.let { w -> runCatching { w.put(id, com.prism.music.data.SongWaves.outline(pcm, count)) } }
        // Debug builds keep the decoded audio when asked (adb shell touch …/files/mix_dump), for tuning [Tempo.analyze].
        if (com.prism.music.BuildConfig.DEBUG) context.getExternalFilesDir(null)?.let { dir ->
            if (File(dir, "mix_dump").exists()) runCatching {
                val bb = java.nio.ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until count) bb.putFloat(pcm[i])
                File(dir, "mix_${id}_$rate.f32").writeBytes(bb.array())
            }
        }
    }

    /** A song as mono PCM: the first [count] samples of [pcm], at [rate], its loudest sample before (0 … 1), and its measured loudness (LUFS). */
    internal class Decoded(
        val pcm: FloatArray, val count: Int, val rate: Int, val peak: Float, val lufs: Float?,
        /** The loudness curves and range, when the sound analysis asked ([LoudnessMeter.stats]). */
        val loudness: com.prism.music.analysis.LoudnessStats? = null,
        /** The loudest point between samples too (0 … 1), when the sound analysis asked; 0 when not measured. */
        val truePeak: Float = 0f,
        /** The tagger's 16 kHz windows ([com.prism.music.analysis.TaggerTap]). */
        val tagWindows: List<FloatArray> = emptyList(),
    )

    private fun decodeAll(uri: android.net.Uri, describe: Boolean = false, tagger: Boolean = false): Decoded? {
        val open: (MediaExtractor) -> Unit = { ex -> ex.setDataSource(context, uri, null) }
        val began = System.nanoTime()
        val decoded = decodeAll(describe, tagger, reopenable = true, open)
        // A debug build decodes a batched song once more the classic way and says whether the two agree ([checkBatched]).
        if (com.prism.music.BuildConfig.DEBUG && decoded != null && lastBatched) {
            checkBatched(uri.toString(), describe, tagger, decoded, System.nanoTime() - began, open)
        }
        return decoded
    }

    /**
     * [decodeAll] of a source read on demand (a stream fetched as the decoder reads it), not a file. Never read twice: a
     * second read would fetch the song over the network again, and the extractor closes the source when it's released.
     */
    private fun decodeAll(source: android.media.MediaDataSource, describe: Boolean = false, tagger: Boolean = false): Decoded? =
        decodeAll(describe, tagger, reopenable = false) { ex -> ex.setDataSource(source) }

    /**
     * [decodeOnce], with several access units to a buffer where the codec takes them ([decodeBatched]) and the classic loop
     * everywhere else. A batched decode that fails is decoded again the classic way when the source can be read again
     * ([reopenable]), and the codec is not asked to batch again in this process.
     */
    private fun decodeAll(describe: Boolean, tagger: Boolean, reopenable: Boolean, open: (MediaExtractor) -> Unit): Decoded? {
        lastBatched = false
        if (Batched.usable() && reopenable && batchFailures < 2) {
            try {
                decodeBatched(describe, tagger, open)?.let { batchFailures = 0; lastBatched = true; return it }
            } catch (e: Exception) {
                if (e is ScansAbandoned || e is InterruptedException || e is kotlinx.coroutines.CancellationException) throw e
                // A decoder that won't batch is asked twice, then never again in this process: the classic loop.
                batchFailures++
                Log.w(TAG, "a batched decode failed ($e): decoding it the classic way")
            }
        }
        return decodeOnce(describe, tagger, open)
    }

    /** Whether the last [decodeAll] decoded in batches (the debug check reads a batched song again, the classic way). */
    private var lastBatched = false
    /** Batched decodes that failed in a row: a phone whose codec won't batch is decoded the classic way from then on. */
    private var batchFailures = 0

    /**
     * The whole file as mono PCM, decimated to roughly 11 kHz, and its loudness over every channel as it decodes
     * ([LoudnessMeter]). One array for the mono, sized from the song's length (it used to grow by doubling, 4 + 8 +
     * 16 MB for a song of 12, and be copied once more at the end); the loudness needs no copy of its own. [open] gives
     * the extractor its source (a file or a stream).
     */
    private fun decodeOnce(describe: Boolean, tagger: Boolean, open: (MediaExtractor) -> Unit): Decoded? {
        // Where the decode's time goes, for the scan's log line ([decodeSplit]).
        val began = System.nanoTime()
        val split = decodeSplit.get()!!.also { it.fill(0L) }
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            open(ex)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
            dec.configure(fmt, null, null, 0)
            dec.start()
            // Everything a decoded buffer becomes (mono, loudness, peaks, the tagger's windows): the same for the classic
            // loop here and for a batched one ([decodeBatched]), so both hear exactly the same audio.
            val sink = DecodeSink(describe, tagger, fmt)
            val info = MediaCodec.BufferInfo()
            // Kept fed ([CodecLoop]): every free input filled and every ready output read, without waiting, before it
            // waits at all. The outputs come in the order they always did, and each is read as before.
            // Where the decode's time goes, for the scan's log line ([decodeSplit]): waiting on the codec, reading the file
            // or stream, and Prism's own work on each buffer (the mono, the loudness, the true peak, the tagger's windows).
            split[6] = System.nanoTime() - began
            val loopFrom = System.nanoTime()
            CodecLoop.run(
                dequeueInput = { timeoutUs ->
                    val s = System.nanoTime()
                    dec.dequeueInputBuffer(timeoutUs).also { split[0] += System.nanoTime() - s }
                },
                feed = { i ->
                    val s = System.nanoTime()
                    val size = runCatching { ex.readSampleData(dec.getInputBuffer(i)!!, 0) }.getOrDefault(-1)
                    split[1] += System.nanoTime() - s
                    val q = System.nanoTime()
                    val end = if (size < 0) {
                        dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        true
                    } else {
                        dec.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                        ex.advance()
                        false
                    }
                    split[4] += System.nanoTime() - q
                    end
                },
                dequeueOutput = { timeoutUs ->
                    val s = System.nanoTime()
                    dec.dequeueOutputBuffer(info, timeoutUs).also { split[0] += System.nanoTime() - s }
                },
                // After the end went in, a wait that brings nothing ends the decode once it has samples (as it always did).
                idle = { sink.count > 0 },
                ease = {
                    val s = System.nanoTime()
                    ease()
                    split[3] += System.nanoTime() - s
                },
            ) { o ->
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    sink.formatChanged(dec.outputFormat)
                    false
                } else if (o >= 0) {
                    val buf = dec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                    val s = System.nanoTime()
                    val end = sink.frame(buf, info.offset, info.size) ||
                        info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    split[2] += System.nanoTime() - s
                    val r = System.nanoTime()
                    dec.releaseOutputBuffer(o, false)
                    split[5] += System.nanoTime() - r
                    end
                } else false
            }
            split[7] = System.nanoTime() - loopFrom
            return sink.finish()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }

    /**
     * What a decoder's output becomes, buffer by buffer: the mono at ~11 kHz, the loudness of every channel, the samples'
     * peak (and the true peak, for the analysis), and the tagger's windows. One place, so the classic loop
     * ([decodeOnce]) and the batched one ([decodeBatched]) hear exactly the same samples the same way.
     */
    private class DecodeSink(private val describe: Boolean, private val tagger: Boolean, fmt: MediaFormat) {
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            private set
        var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            private set
        private var isFloat = false
        private var factor = max(1, rate / 11025)
        private var out = FloatArray(decodedSize(if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) / 1000 else 0, rate / factor))
        var count = 0
            private set
        private val mono = Downmix().also { it.measureTruePeak = describe }
        private val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        private var tap: com.prism.music.analysis.TaggerTap? = null
        private var tapRate = 0
        private var meter: LoudnessMeter? = null
        private var meterRate = 0
        private var meterChannels = 0

        fun formatChanged(f: MediaFormat) {
            rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            if (count == 0) factor = max(1, rate / 11025)
        }

        /** Reads [size] bytes of [buf] from [offset] into the mono, the loudness and the analysis; true once the cut-off is reached. */
        fun frame(buf: java.nio.ByteBuffer, offset: Int, size: Int): Boolean {
            if (size <= 0) return false
            buf.position(offset)
            buf.limit(offset + size)
            val frames = size / (channels * (if (isFloat) 4 else 2))
            // The loudness hears every channel at the decimated rate, from the same frames the mono comes from.
            val sr = rate / factor
            val loudChannels = channels.coerceAtMost(MAX_LOUDNESS_CHANNELS)
            if (meter == null || meterRate != sr || meterChannels != loudChannels) {
                if (count > 0 && meter != null) Log.w(TAG, "the decoder's format changed mid-scan: its loudness is measured from here")
                meter = LoudnessMeter(sr, loudChannels).also { mono.meter = it }
                meterRate = sr
                meterChannels = loudChannels
            }
            if (tagger && tapRate != rate) {
                // A new rate part-way (rare) starts the windows over at it: none is ever resampled from two rates.
                tap = com.prism.music.analysis.TaggerTap(rate, durationUs / 1000).also { t -> mono.tap = t::sample }
                tapRate = rate
            }
            mono.add(buf, frames, channels, isFloat, factor) { v ->
                if (count == out.size) out = out.copyOf(out.size + out.size / 2)
                out[count++] = v
            }
            // The end of the song, or as much of it as is measured ([MAX_SECONDS]): nothing after it is read.
            return count > MAX_SECONDS * (rate / factor)
        }

        /** The decoded song, or null when it was too short to be one. */
        fun finish(): Decoded? {
            val sr = rate / factor
            if (count < sr * 20) return null
            // A mono file is heard on both speakers: one channel's power is 3 dB short of what plays.
            val lufs = meter?.loudness()?.let { if (channels == 1) it + 3f else it }
            return Decoded(
                out, count, sr, mono.peak, lufs,
                loudness = if (describe) meter?.stats()?.let { st ->
                    if (channels == 1) com.prism.music.analysis.LoudnessStats(
                        st.integrated?.plus(3f), st.lra, st.maxMomentary?.plus(3f),
                        FloatArray(st.momentary.size) { st.momentary[it] + 3f }, FloatArray(st.shortTerm.size) { st.shortTerm[it] + 3f },
                    ) else st
                } else null,
                truePeak = mono.truePeak,
                tagWindows = tap?.windows().orEmpty(),
            )
        }
    }

    /**
     * Decoding with several access units to a buffer (Android 15's large audio frames), where the phone's decoder says it
     * takes them ([FEATURE_MultipleFrames]). A song of two minutes in 20 ms packets was some 7,000 round trips to the
     * codec's process each way (measured: 45% of a decode's time in handing input over); a batch of [Batched.UNITS] makes
     * one of them. The samples are read frame by frame, in order, through [DecodeSink], exactly as one buffer at a time.
     *
     * Only in asynchronous mode ([MediaCodec.queueInputBuffers] requires it): a handler thread takes the codec's
     * callbacks, which are handed to this thread in order through a queue. Nothing batched is kept after an exception:
     * the caller decodes the song again the classic way.
     */
    private fun decodeBatched(describe: Boolean, tagger: Boolean, open: (MediaExtractor) -> Unit): Decoded? {
        val began = System.nanoTime()
        val split = decodeSplit.get()!!.also { it.fill(0L) }
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        val handlerThread = android.os.HandlerThread("prism-decode").apply { start() }
        try {
            open(ex)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val dec = MediaCodec.createDecoderByType(mime).also { codec = it }
            val queue = java.util.concurrent.LinkedBlockingQueue<Batched.Event>()
            val batchFmt = MediaFormat(fmt)
            batchFmt.setInteger(MediaFormat.KEY_BUFFER_BATCH_MAX_OUTPUT_SIZE, Batched.OUTPUT_BYTES)
            batchFmt.setInteger(MediaFormat.KEY_BUFFER_BATCH_THRESHOLD_OUTPUT_SIZE, Batched.OUTPUT_BYTES / 4)
            val asked = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            if (asked < Batched.INPUT_BYTES) batchFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Batched.INPUT_BYTES)
            dec.setCallback(Batched.Callback(queue), android.os.Handler(handlerThread.looper))
            dec.configure(batchFmt, null, null, 0)
            dec.start()
            val sink = DecodeSink(describe, tagger, fmt)
            var inputDone = false
            var done = false
            var idle = 0
            val infos = ArrayList<MediaCodec.BufferInfo>(Batched.UNITS)
            split[6] = System.nanoTime() - began
            val loopFrom = System.nanoTime()
            while (!done) {
                val e = queue.poll(Batched.POLL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (e == null) {
                    // Nothing from the codec: after the end went in, a few quiet looks finish it (as a classic loop's do).
                    if (inputDone && sink.count > 0 && ++idle > Batched.IDLE_TURNS) done = true
                    continue
                }
                idle = 0
                when (e.kind) {
                    Batched.Event.Kind.FORMAT -> if (e.format != null) sink.formatChanged(e.format)
                    Batched.Event.Kind.ERROR -> throw java.io.IOException("the decoder failed: ${e.error}")
                    Batched.Event.Kind.INPUT -> if (!inputDone) inputDone = Batched.fill(dec, ex, e.index, infos)
                    Batched.Event.Kind.OUTPUT, Batched.Event.Kind.OUTPUTS -> {
                        val frames = if (e.infos != null) e.infos else arrayListOf(e.info!!)
                        val t = System.nanoTime()
                        for (bi in frames) {
                            if (sink.frame(dec.getOutputBuffer(e.index)!!.order(ByteOrder.nativeOrder()), bi.offset, bi.size)) done = true
                            if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
                            if (done) break
                        }
                        split[2] += System.nanoTime() - t
                        val r = System.nanoTime()
                        dec.releaseOutputBuffer(e.index, false)
                        split[5] += System.nanoTime() - r
                    }
                }
                val es = System.nanoTime()
                ease()
                split[3] += System.nanoTime() - es
            }
            split[7] = System.nanoTime() - loopFrom
            return sink.finish()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { handlerThread.quitSafely() }
            ex.release()
        }
    }

    /** Android 15's batched decoding ([decodeBatched]): when it can be had, and what it hands over. */
    internal object Batched {
        /** Access units in one input buffer: ~0.6 s of a 20 ms packet's audio, well inside one buffer. */
        const val UNITS = 32
        /** The input buffer asked for: room for those, of the largest packets (a FLAC frame, say). */
        const val INPUT_BYTES = 512 * 1024
        /** Output of a batched buffer: a second or so of 48 kHz stereo PCM. */
        const val OUTPUT_BYTES = 192 * 1024
        const val POLL_MS = 50L
        /** Quiet looks, after the end went in, before a decode with samples is taken as finished. */
        const val IDLE_TURNS = 4

        /** Whether this phone's Android and a decoder take several access units at once. */
        fun usable(): Boolean = android.os.Build.VERSION.SDK_INT >= 35

        class Event private constructor(
            val kind: Kind, val index: Int = 0, val info: MediaCodec.BufferInfo? = null,
            val infos: ArrayList<MediaCodec.BufferInfo>? = null, val format: MediaFormat? = null, val error: Exception? = null,
        ) {
            enum class Kind { INPUT, OUTPUT, OUTPUTS, FORMAT, ERROR }
            companion object {
                fun input(index: Int) = Event(Kind.INPUT, index)
                fun output(index: Int, info: MediaCodec.BufferInfo) = Event(Kind.OUTPUT, index, info)
                fun outputs(index: Int, infos: ArrayList<MediaCodec.BufferInfo>) = Event(Kind.OUTPUTS, index, infos = infos)
                fun format(f: MediaFormat) = Event(Kind.FORMAT, format = f)
                fun error(e: Exception) = Event(Kind.ERROR, error = e)
            }
        }

        /** The codec's callbacks, queued for the scan's own thread (never processed here: the samples' work is theirs). */
        @androidx.annotation.RequiresApi(35)
        class Callback(private val queue: java.util.concurrent.BlockingQueue<Event>) : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) { queue.offer(Event.input(index)) }
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) { queue.offer(Event.output(index, info)) }
            override fun onOutputBuffersAvailable(codec: MediaCodec, index: Int, infos: java.util.ArrayDeque<MediaCodec.BufferInfo>) {
                queue.offer(Event.outputs(index, ArrayList(infos)))
            }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) { queue.offer(Event.format(format)) }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) { queue.offer(Event.error(e)) }
        }

        /**
         * Reads up to [UNITS] access units into input buffer [index], contiguous and in order, and queues them as one
         * ([MediaCodec.queueInputBuffers]); true once the end of the stream went in with them.
         */
        @androidx.annotation.RequiresApi(35)
        fun fill(dec: MediaCodec, ex: MediaExtractor, index: Int, infos: ArrayList<MediaCodec.BufferInfo>): Boolean {
            val buf = dec.getInputBuffer(index) ?: return false
            infos.clear()
            val units = pack(buf.capacity(), read = { at -> runCatching { ex.readSampleData(buf, at) }.getOrDefault(-1) }, time = { ex.sampleTime })
                .onEach { if (!it.end) ex.advance() }
            val end = units.lastOrNull()?.end == true
            for (u in units) {
                infos += MediaCodec.BufferInfo().apply {
                    offset = u.offset
                    size = u.size
                    presentationTimeUs = u.timeUs
                    flags = if (u.end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                }
            }
            if (infos.isEmpty()) return end
            dec.queueInputBuffers(index, java.util.ArrayDeque(infos))
            return end
        }

        /** One access unit of a batch: where it sits in the input buffer, its size, its time, and whether it ends the stream. */
        internal data class Packed(val offset: Int, val size: Int, val timeUs: Long, val end: Boolean)

        /**
         * Where up to [UNITS] access units go in an input buffer of [capacity] bytes, contiguous and in order: [read] fills
         * the buffer from the offset it's given and answers the bytes it wrote (-1 at the end of the stream, which is
         * given an empty unit of its own with [end]). The last unit's [Packed.end] says the end went in. Room is left
         * for one more packet at the furthest end explored ([reserve]) so a packet always fits where it's asked to go.
         */
        internal fun pack(capacity: Int, reserve: Int = 4096, read: (offset: Int) -> Int, time: () -> Long = { 0L }): List<Packed> {
            val out = ArrayList<Packed>(UNITS)
            var at = 0
            while (out.size < UNITS) {
                val got = read(at)
                if (got < 0) {
                    out += Packed(at, 0, 0, end = true)
                    break
                }
                out += Packed(at, got, time(), end = false)
                at += got
                if (capacity - at < reserve) break
            }
            return out
        }
    }

    /**
     * Debug builds only ([com.prism.music.BuildConfig.DEBUG]): [batched] against the classic decode of the same source,
     * one after the other, in one line of the scan log. The batched result is the one kept either way.
     */
    private fun checkBatched(what: String, describe: Boolean, tagger: Boolean, batched: Decoded, batchedNs: Long, open: (MediaExtractor) -> Unit) {
        val split = decodeSplit.get()!!
        val kept = split.copyOf()
        val t = System.nanoTime()
        val classic = try { decodeOnce(describe, tagger, open) } catch (e: Exception) {
            Log.w(SCAN_TAG, "batched decode $what: the classic decode to check it against failed: $e")
            null
        }
        val classicNs = System.nanoTime() - t
        // The check's own time stays out of the scan's figures: its split is the batched decode's again.
        kept.copyInto(split)
        if (classic == null) return
        var same = classic.count == batched.count && classic.rate == batched.rate &&
            classic.lufs?.toRawBits() == batched.lufs?.toRawBits() && classic.peak.toRawBits() == batched.peak.toRawBits()
        if (same) for (i in 0 until batched.count) if (batched.pcm[i].toRawBits() != classic.pcm[i].toRawBits()) { same = false; break }
        Log.i(
            SCAN_TAG,
            "batched decode $what: samples match ${if (same) "yes" else "NO"} (${batched.count} vs ${classic.count} at ${batched.rate} Hz, " +
                "lufs ${batched.lufs}/${classic.lufs}, peak ${batched.peak}/${classic.peak}), batched ${batchedNs / 1_000_000} ms vs classic ${classicNs / 1_000_000} ms",
        )
    }

    companion object {
        private const val TAG = "PrismMix"
        /** DJ mode's quick scans running at once. */
        private const val QUICK_AT_ONCE = 3

        /**
         * How [LoudnessMeter] measures a song's loudness; entries measured by an older way are measured again. 1.8.5: every
         * channel (a mono fold-down with a flat +3 dB read a wide mix up to 3 dB quieter than it plays). 2 (1.1.3): a
         * measurement is a form's ([Loudness.formId]) — 1's may describe the version picked when it was scanned — so every
         * one is measured again when Normalize next wants it ([MixTempo.loudnessCurrent]'s gate).
         */
        internal const val LUFS_VERSION = 2

        /** A scan that failed (a file briefly gone, a read that went wrong) may be asked for again after this. */
        internal const val FAILED_RETRY_MS = 5 * 60_000L

    /** [normalizationReady], on its own figures so it can be read (and tested) without a phone. */
    internal fun normalizationReady(scanned: Boolean, lufs: Float?, current: Boolean, hasPeak: Boolean): Boolean = when {
        !scanned -> false
        // Scanned, and there was nothing to measure (silence, a fade): scanning again would say the same.
        lufs == null -> true
        else -> current && hasPeak
    }

        /**
         * Whole scans running at once at most ([MixTempo.withScanSlot]): four, for a listener's walk on a phone with the
         * heap and cores for them ([walkWidthOf], [extraFits]); every other scan stays within [BASE_SCANS].
         */
        private const val MAX_SCANS = 4
        /** Shared scans at once for everything but a listener's eager walk: two, on the phones [MixTempo.mayScanTwice] allows. */
        private const val BASE_SCANS = 2
        /** How often an eager scan waiting for a place looks again (a place freed, or room in the heap). */
        private const val EXTRA_POLL_MS = 100L

        internal const val MB = 1024L * 1024
        /** The per-song timing lines ([MixTempo.logScan]) and the walk width chosen. */
        private const val SCAN_TAG = "PrismScan"

        /** `PowerManager.THERMAL_STATUS_SEVERE` (API 29): a phone this hot keeps every scan at background priority. */
        internal const val THERMAL_SEVERE = 3

        /** Free heap an extra place needs ([extraFits]): this, and [EXTRA_PER_RUNNING] for each shared scan running. */
        internal const val EXTRA_BASE_FREE = 64L * MB
        /** A running scan's share of the heap (a very long song's samples and spectra are about 30 MB). */
        internal const val EXTRA_PER_RUNNING = 40L * MB

        /**
         * Whether an eager scan may take a place past the [BASE_SCANS] ([MixTempo.admitted]): [freeHeap] (the limit less
         * what's used) covers [EXTRA_BASE_FREE] plus [EXTRA_PER_RUNNING] for each of the [running] shared scans.
         */
        internal fun extraFits(freeHeap: Long, running: Int): Boolean =
            freeHeap >= EXTRA_BASE_FREE + EXTRA_PER_RUNNING * running.coerceAtLeast(0)

        /**
         * How many songs a listener's walk measures at once, on a phone [MixTempo.mayScanTwice] allows two on: four with
         * a large heap (448 MB, 256 free) and eight cores, three with 384 MB (192 free) and six, else two; one when the
         * phone is severely hot ([THERMAL_SEVERE] or worse; null: not known).
         */
        internal fun walkWidthOf(maxHeap: Long, freeHeap: Long, cores: Int, thermalStatus: Int?): Int = when {
            thermalStatus != null && thermalStatus >= THERMAL_SEVERE -> 1
            maxHeap >= 448 * MB && freeHeap >= 256 * MB && cores >= 8 -> 4
            maxHeap >= 384 * MB && freeHeap >= 192 * MB && cores >= 6 -> 3
            else -> 2
        }

        /**
         * The thread priority a song's scan runs at: background, as every scan always has, but default (nice 0: below the
         * screen's own threads, level with the rest) for a listener's walk ([eager]) with nothing playing or loading
         * ([busy]) and the phone not severely hot ([thermalStatus]; null: not known).
         */
        internal fun scanThreadPriorityOf(eager: Boolean, busy: Boolean, thermalStatus: Int?): Int =
            if (eager && !busy && (thermalStatus == null || thermalStatus < THERMAL_SEVERE)) android.os.Process.THREAD_PRIORITY_DEFAULT
            else android.os.Process.THREAD_PRIORITY_BACKGROUND

        /** Heap for two songs' samples at once (a song's mono is about 11 MB, its FFT working set as much again). */
        internal const val MIN_HEAP_FOR_TWO = 256L * 1024 * 1024

        /**
         * Free heap a second song needs beside the first: its samples and the key pass's spectra (a song of ten minutes is
         * about 30 MB each), with room for what a decoder holds between them.
         */
        internal const val MIN_FREE_FOR_TWO = 128L * 1024 * 1024

        /** How often a background walk looks whether the form being heard is waiting for its own scan ([measure]). */
        private const val PLAYING_SCAN_POLL_MS = 100L

        /** Room for a song of [lengthMs] at [rate], with a little over; a song whose length isn't known starts at 3 minutes. */
        internal fun decodedSize(lengthMs: Long, rate: Int): Int {
            val seconds = (if (lengthMs > 0) lengthMs / 1000 else 180L).coerceAtMost(MAX_SECONDS.toLong()) + 2
            return (seconds * rate).toInt().coerceAtLeast(1024)
        }

        /**
         * A song's scan from its decoded samples ([decode]; [onSamples] sees them too: the waveform's outline). The
         * samples (a song's are about 11 MB) are read in [hear] and let go when it returns: the steps after it (a wait of
         * its turn, Energy's brightness, the tempo) and the result hold only what was read from them (A16 heap dump,
         * 1.8.7.5). [step] is each analysis step waiting its turn ([ease]).
         */
        internal fun analyse(
            decode: () -> Decoded,
            onSamples: (pcm: FloatArray, count: Int, rate: Int) -> Unit = { _, _, _ -> },
            step: () -> Unit = ::ease,
            /** Read the sound analysis' descriptors too ([com.prism.music.analysis.Descriptors]), from the same samples. */
            describe: Boolean = false,
            /**
             * The thread priority the scan's spare-thread pass runs at ([spreadBandKey]); null for the pool's own (the
             * lowest), as every scan but a listener's eager walk has it.
             */
            passPriority: Int? = null,
        ): Scan {
            val heard = hear(decode, onSamples, step, describe, passPriority)
            step()
            // Energy's brightness from the same bands as the tempo (1.8.3; no extra pass).
            val brightness = runCatching { Energy.brightness(heard.bands) }.getOrNull()
            return Scan(heard.tempo, heard.lufs, heard.key, heard.peakDb, brightness, heard.features, heard.tagWindows)
        }

        /** What a scan reads straight from the samples, and none of the samples themselves. */
        private class Heard(
            val lufs: Float?, val bands: Array<FloatArray>, val frameMs: Double, val offsetMs: Double, val key: MusicKey?, val peakDb: Float?,
            val tempo: Tempo?, val features: com.prism.music.analysis.SongFeatures?, val tagWindows: List<FloatArray>,
        )

        /** The only frame that holds the decoded samples: they go when it returns. */
        private fun hear(
            decode: () -> Decoded, onSamples: (pcm: FloatArray, count: Int, rate: Int) -> Unit, step: () -> Unit, describe: Boolean = false,
            passPriority: Int? = null,
        ): Heard {
            val decoded = decode()
            val pcm = decoded.pcm; val rate = decoded.rate; val count = decoded.count
            // Its loudness was measured as it decoded ([LoudnessMeter]): no second pass over the samples.
            val lufs = decoded.lufs
            onSamples(pcm, count, rate)
            // The analysis steps are seconds of work each on a slow phone: each waits its turn too ([ease]).
            step()
            // The bands and the key are independent passes over the same samples: the key runs on a spare thread while
            // the bands are worked out here, when the phone may spare it ([spreadBandKey]). Neither's figures depend on
            // the other, and the step between them is kept so a scan still gives way there.
            // The key from its chromagram (what KeyDetector.detect does), the chromagram kept for the sound analysis.
            val (bands: Array<FloatArray>, chroma: DoubleArray?) = spreadBandKey(
                bands = { VideoSync.bandFeatures(pcm, rate, count) },
                key = { runCatching { KeyDetector.chroma(pcm, rate, count) }.getOrNull() },
                step = step,
                priority = passPriority,
            )
            val key = chroma?.let { runCatching { KeyDetector.best(it) }.getOrNull() }
            val frameMs = (rate / 100) * 1000.0 / rate
            val offsetMs = VideoSync.WINDOW / 2 * 1000.0 / rate
            val peakDb = decoded.peak.takeIf { it > 0f }?.let { (20 * kotlin.math.log10(it.toDouble())).toFloat() }
            val tempo = Tempo.analyze(bands, frameMs, offsetMs = offsetMs)
            val features = if (!describe) null else runCatching {
                step()
                com.prism.music.analysis.Descriptors.extract(
                    com.prism.music.analysis.Descriptors.Input(
                        pcm, count, rate, bands, frameMs, tempo, key, chroma, decoded.loudness, peakDb,
                        decoded.truePeak.takeIf { it > 0f }?.let { (20 * kotlin.math.log10(it.toDouble())).toFloat() },
                    ),
                    step,
                )
            }.onFailure { if (it is ScansAbandoned) throw it; Log.w(TAG, "descriptors failed: $it") }.getOrNull()
            return Heard(lufs, bands, frameMs, offsetMs, key, peakDb, tempo, features, decoded.tagWindows)
        }

        /**
         * The bands here and the key on a spare thread, at once, when a scan may have the thread ([maySpread]); one
         * after the other otherwise. The two are the scan's own share of its time after decoding, so a walk the listener
         * started halves it; a phone with music playing, or one whose scans already make way, keeps to one
         * ([BackgroundBudget]) — there a second thread beside playback is what #373 was. [step] runs between them, as it
         * did when they were one after the other: the walk gives way to the form being heard at the same points.
         */
        private fun <B> spreadBandKey(bands: () -> Array<FloatArray>, key: () -> B, step: () -> Unit, priority: Int? = null): Pair<Array<FloatArray>, B> {
            if (!maySpread()) {
                val b = bands()
                step()
                return b to key()
            }
            // [priority]: the scan's own (a listener's eager walk), for this pass only; the pool's thread goes back after.
            val ahead = java.util.concurrent.FutureTask(java.util.concurrent.Callable {
                if (priority == null) key() else {
                    val before = android.os.Process.getThreadPriority(android.os.Process.myTid())
                    android.os.Process.setThreadPriority(priority)
                    try { key() } finally { android.os.Process.setThreadPriority(before) }
                }
            })
            passes.execute(ahead)
            val b = bands()
            step()
            return try {
                b to ahead.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
        }

        /**
         * The threads a scan's own passes run on ([spreadBandKey]): one a scan, two scans at once at most, background
         * priority, daemons, nothing kept between scans.
         */
        private val passes: java.util.concurrent.ExecutorService by lazy {
            val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)
            java.util.concurrent.Executors.newFixedThreadPool(threads) { r ->
                Thread(r, "prism-scan-pass").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
            }
        }

        /**
         * Whether a scan may run its key pass beside its bands: cores to spare, and only where the processor is there to
         * be had — on screen, or a walk the listener started. Never while music plays (a scan then has one core's worth,
         * [BackgroundBudget.share]) nor out of sight with nothing playing, and not on a phone whose scans make way for
         * touches (#343).
         */
        internal fun maySpread(
            cores: Int = Runtime.getRuntime().availableProcessors(),
            where: BackgroundBudget.Where = BackgroundBudget.where(),
            slow: Boolean = slowPhone(),
        ): Boolean = cores >= 6 && !slow &&
            (where == BackgroundBudget.Where.ON_SCREEN || where == BackgroundBudget.Where.WORKING)

        /**
         * Whether two songs may be measured at once ([MixTempo.mayScanTwice]): cores to spare, not a phone the scans
         * already make way on, not a low-RAM device, heap for two songs' samples, and only while there's a reason to
         * have the processor — on screen, or a walk the listener started.
         */
        internal fun twoAtOnce(
            cores: Int, where: BackgroundBudget.Where, slow: Boolean, lowRam: Boolean, freeHeap: Long, maxHeap: Long,
        ): Boolean = cores >= 6 && !slow && !lowRam && maxHeap >= MIN_HEAP_FOR_TWO && freeHeap >= MIN_FREE_FOR_TWO &&
            (where == BackgroundBudget.Where.ON_SCREEN || where == BackgroundBudget.Where.WORKING)

        /** When the sound last ran dry (SystemClock.elapsedRealtime; set by the playback service). */
        @Volatile var lastUnderrunAt = 0L

        /**
         * A scan's decoding steps aside while the sound has run dry in the last few seconds (GitHub #103: on a budget
         * phone, a song scan of a minute's work kept running while the output starved, again and again). Called from
         * the decode loops, off the main thread.
         */
        /** The last decode on this thread, in ns: waiting on the codec, reading its source, the work on each buffer. */
        private val decodeSplit = ThreadLocal.withInitial { LongArray(8) }

        /** Whether this thread's scan was raised above background for a listener's walk ([measure]'s `eager`). */
        private val raised = ThreadLocal.withInitial { false }

        /** Whether music is playing or loading now (set by the app's [MixTempo]): a raised scan steps back for it. */
        @Volatile internal var musicBusy: () -> Boolean = { false }

        fun ease() {
            // A background walk's scan gives way here when the form being heard is waiting for its own (1.2.1): that
            // figure is the volume now, and it only lands in the form's first seconds ([ScanPriority], [measure]).
            if (scanPriority.abandonWalkScan()) throw ScansAbandoned()
            // A listener's walk raised while nothing played: music starting part-way through a song gets the processor
            // back at once, not when the song's scan is done (its figures are the same at either priority).
            if (raised.get() && runCatching { musicBusy() }.getOrDefault(false)) {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                raised.set(false)
            }
            var waited = 0
            while (android.os.SystemClock.elapsedRealtime() - lastUnderrunAt < EASE_AFTER_UNDERRUN_MS && waited < MAX_EASE_MS) {
                Thread.sleep(250); waited += 250
            }
            // And on a phone with few cores, while the listener scrolls or taps (GitHub #343: a Redmi A3 lagged
            // scrolling playlists while the next songs were decoded beside it).
            waited = 0
            while (waited < MAX_TOUCH_WAIT_MS && stepsAside(slowPhone, touchDown, android.os.SystemClock.uptimeMillis() - touchedAt, urgentScans.get())) {
                Thread.sleep(100); waited += 100
            }
            // And within what the processor can spare out of sight (#373: Android closed Prism for it). A song's end waiting
            // for a scan doesn't wait for that.
            BackgroundBudget.pace { urgentScans.get() == 0 }
        }

        /**
         * Which of the songs up next get their whole-song scan: on screen, the playing one and those coming ([ahead]); out
         * of sight, only the very next song, whose volume is what's about to be heard (the rest wait until it's their
         * turn, and may never come: A16, 1.8.2: four songs scanned at once took a core and a half for a minute). The
         * playing song itself is only worth scanning out of sight for what reads it as it plays ([readsPlaying]: Crossfade
         * its ending, the waveform bar its outline), or for Normalize when it hasn't been measured yet
         * ([playingUnmeasured]): a first play's figure usually lands too late to use, but its next play then has it.
         */
        internal fun worthScanning(
            comingUp: List<String>, playing: String?, onScreen: Boolean, readsPlaying: Boolean, ahead: Int,
            playingUnmeasured: Boolean = false,
        ): List<String> {
            val coming = comingUp.filter { it != playing }.take(if (onScreen) ahead else 1)
            return if (playing != null && (onScreen || readsPlaying || playingUnmeasured)) listOf(playing) + coming else coming
        }

        /**
         * The order the forms found around the queue are scanned in (1.2.1). The form heard now comes first when its
         * volume is what the listen is waiting for — it has no figure yet ([playingNeedsFigure]) or the waveform bar is
         * drawn from its scan ([wave]) — and last otherwise (the songs after it are got ready while it plays, and
         * Crossfade reads its ending near the end). [forms] are distinct, as `scanAhead` makes them.
         *
         * Before, it was always last, so a first play's figure landed after up to three other songs had been scanned,
         * past [com.prism.music.playback.CATCHUP_MS]: a downloaded or streamed song started on YouTube's near-flat
         * figure until then, and a file on the phone (no YouTube figure at all) played at 0 dB for the whole listen.
         */
        internal fun scanOrder(forms: List<String>, playing: String?, playingNeedsFigure: Boolean, wave: Boolean): List<String> {
            if (playing == null) return forms
            fun rank(form: String) = when {
                form != playing -> 1
                wave || playingNeedsFigure -> 0
                else -> 2
            }
            return forms.sortedBy(::rank)
        }

        /** Whether this phone's scans make way for the listener's touches: few cores, little memory or Performance mode. */
        @Volatile var slowPhone: () -> Boolean = { false }
        @Volatile private var touchDown = false
        @Volatile private var touchedAt = -TOUCH_QUIET_MS
        /** Scans the song's end is waiting for (Crossfade near the end of a song): no scan steps aside meanwhile. */
        private val urgentScans = java.util.concurrent.atomic.AtomicInteger()

        /** Every touch on Prism's screen (MainActivity.dispatchTouchEvent): a volatile write or two, nothing more. */
        fun touched(action: Int) {
            touchedAt = android.os.SystemClock.uptimeMillis()
            when (action) {
                android.view.MotionEvent.ACTION_DOWN -> touchDown = true
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> touchDown = false
            }
        }

        /**
         * A scan waits while a finger is on the screen and for [TOUCH_QUIET_MS] after the last touch (a fling goes on
         * after the finger's lifted), on slow phones only, and never while a song's end is waiting for a scan.
         */
        internal fun stepsAside(slow: () -> Boolean, down: Boolean, sinceTouchMs: Long, urgent: Int): Boolean =
            (down || sinceTouchMs < TOUCH_QUIET_MS) && urgent == 0 && slow()

        /** Cores, memory and Performance mode, as [slowPhone] reads them. */
        internal fun isSlowPhone(cores: Int, mayBeSlow: Boolean, performanceMode: Boolean) = cores <= 4 || mayBeSlow || performanceMode

        /** [block] is a scan a song's end waits for: other scans stop stepping aside for touches until it's done. */
        internal suspend fun <T> urgently(block: suspend () -> T): T {
            urgentScans.incrementAndGet()
            try { return block() } finally { urgentScans.decrementAndGet() }
        }

        private const val TOUCH_QUIET_MS = 2_000L
        /** A minute at most per step: a scan still finishes while someone scrolls on and on. */
        private const val MAX_TOUCH_WAIT_MS = 60_000

        private const val EASE_AFTER_UNDERRUN_MS = 4_000L
        /** At most this long per step, so a scan still finishes on a phone that keeps running dry. */
        private const val MAX_EASE_MS = 4_000
        /** Longer than this (a DJ set, an hour-long mix) isn't measured past this point. */
        private const val MAX_SECONDS = 15 * 60

        /**
         * Integrated loudness after ITU-R BS.1770 / EBU R128 (what Spotify and YouTube normalize by), for one channel:
         * the signal K-weighted (a high shelf ~+4 dB above 1.7 kHz, a high-pass at 38 Hz), its power taken over 400 ms
         * blocks every 100 ms, and averaged over the blocks above -70 LUFS and no more than 10 LU below their mean (so
         * silence and quiet passages don't drag it down). Null for silence or under half a second. A whole song's
         * loudness is measured over all its channels by [LoudnessMeter] as it decodes.
         */
        fun integratedLoudness(pcm: FloatArray, rate: Int, count: Int = pcm.size): Float? {
            if (rate <= 0 || count < (0.5 * rate).toInt()) return null
            val meter = LoudnessMeter(rate, 1)
            for (i in 0 until count) meter.sample(pcm[i])
            return meter.loudness()
        }
    }
}

/**
 * The decode loops' pump ([MixTempo]'s whole-song scan, [QuickScan]'s stretches), on its own so it can be run against a
 * made-up codec in a test.
 *
 * Each turn queues one input ([dequeueInput], waiting [waitUs] at most; [feed] fills and queues it, true once it queued
 * the end of the stream), calls [ease], and reads one output ([dequeueOutput], likewise; [onOutput] handles a buffer's
 * index or an `INFO_` code, true to stop). When none comes after the end went in, [idle] says whether to stop. The
 * same calls, in the same order, as the loops it was taken out of.
 */
internal object CodecLoop {
    /** `MediaCodec.INFO_TRY_AGAIN_LATER`: nothing there yet. */
    const val TRY_AGAIN = -1
    /** The longest a turn waits when nothing moved: what each of the old loop's waits was. */
    const val WAIT_US = 5_000L

    inline fun run(
        dequeueInput: (timeoutUs: Long) -> Int,
        feed: (index: Int) -> Boolean,
        dequeueOutput: (timeoutUs: Long) -> Int,
        idle: () -> Boolean,
        ease: () -> Unit,
        waitUs: Long = WAIT_US,
        onOutput: (code: Int) -> Boolean,
    ) {
        // One input (waiting up to [waitUs] for a buffer), then one output (likewise): the loop the scans always had.
        // A pump that kept every buffer full was tried (1.4.2) and wasn't faster against a modelled codec, so the order
        // of calls stays as it was until the scans' own timings (the PrismScan log's decode ms per audio second) say
        // the decode is what a scan waits on.
        var inputDone = false
        while (true) {
            if (!inputDone) {
                val i = dequeueInput(waitUs)
                if (i >= 0) inputDone = feed(i)
            }
            ease()
            val o = dequeueOutput(waitUs)
            if (o == TRY_AGAIN) {
                if (inputDone && idle()) return
            } else if (onOutput(o)) return
        }
    }
}

/** The most channels the loudness meter reads (7.1); a file with more is measured on its first eight. */
internal const val MAX_LOUDNESS_CHANNELS = 8

/**
 * ITU-R BS.1770 / EBU R128 integrated loudness, measured as a song decodes, over every channel: each channel is
 * K-weighted (a high shelf ~+4 dB above 1.7 kHz, a high-pass at 38 Hz) and its power summed, so a wide or hard-panned
 * mix reads as loud as it plays (folding it to mono first read it up to 3 dB quieter), in 400 ms blocks every 100 ms,
 * and averaged over the blocks above -70 LUFS and no more than 10 LU below their mean (so silence and quiet passages
 * don't drag it down).
 */
internal class LoudnessMeter(private val rate: Int, channels: Int) {
    val channels = channels.coerceAtLeast(1)

    /** BS.1770's weights: 1 for left, right and centre, 0 for LFE, +1.5 dB for the surrounds. */
    private val weights = DoubleArray(this.channels) { c ->
        when {
            c == 3 && this.channels >= 6 -> 0.0
            c >= 4 && this.channels >= 6 -> 1.41
            else -> 1.0
        }
    }
    private val shelf = biquadHighShelf(rate, 1681.974450955533, 3.999843853973347, 0.7071752369554196)
    private val pass = biquadHighPass(rate, 38.13547087602444, 0.5003270373238773)
    private val s1 = DoubleArray(this.channels)
    private val s2 = DoubleArray(this.channels)
    private val p1 = DoubleArray(this.channels)
    private val p2 = DoubleArray(this.channels)

    /** 100 ms hops; a block is four of them (400 ms), as BS.1770 measures. */
    private val hopFrames = (0.1 * rate).toInt().coerceAtLeast(1)
    private var hopDone = 0
    private var hopSum = 0.0
    private val hops = DoubleArray(HOPS)
    private var hopIndex = 0
    private var hopsFilled = 0

    private var powers = DoubleArray(INITIAL)
    private var blocks = 0

    /** The last 3 s of hops, for short-term loudness ([stats]). */
    private val stHops = DoubleArray(ST_HOPS)
    private var stIndex = 0
    private var stFilled = 0
    private var sinceShort = ST_EVERY - 1
    private var shortPowers = DoubleArray(INITIAL / 10)
    private var shorts = 0

    /**
     * The loudness figures the sound analysis reads beside [loudness] (no second pass): loudness range after EBU Tech
     * 3342 (short-term loudness gated at -70 LUFS and 20 LU under its mean, 10th to 95th percentile), the loudest
     * momentary loudness, and both curves.
     */
    fun stats(): com.prism.music.analysis.LoudnessStats {
        fun lufs(power: Double) = if (power > 0) (-0.691 + 10 * kotlin.math.log10(power)).toFloat() else Float.NEGATIVE_INFINITY
        val momentary = FloatArray(blocks) { lufs(powers[it]) }
        val shortTerm = FloatArray(shorts) { lufs(shortPowers[it]) }
        val gated = shortTerm.filter { it > -70f }
        val lra = if (gated.size < 3) null else {
            val mean = -0.691 + 10 * kotlin.math.log10(gated.sumOf { Math.pow(10.0, (it + 0.691) / 10) } / gated.size)
            val kept = gated.filter { it > mean - 20 }.sorted()
            if (kept.size < 3) null else kept[((kept.size - 1) * 0.95).toInt()] - kept[((kept.size - 1) * 0.10).toInt()]
        }
        return com.prism.music.analysis.LoudnessStats(
            integrated = loudness(),
            lra = lra,
            maxMomentary = momentary.filter { it.isFinite() }.maxOrNull(),
            momentary = momentary,
            shortTerm = shortTerm,
        )
    }

    /** One frame, a value per channel; each is a sum of [factor] samples when the sound was decimated. */
    fun frame(values: FloatArray, factor: Int = 1) {
        var power = 0.0
        for (c in 0 until channels) power += weights[c] * kWeighted(c, values[c] / factor)
        addPower(power)
    }

    /** One mono sample, for [MixTempo.integratedLoudness]. */
    fun sample(x: Float) {
        addPower(kWeighted(0, x))
    }

    /** The squared, K-weighted sample for channel [c] (direct form II transposed, one stage into the next). */
    private fun kWeighted(c: Int, x: Float): Double {
        val v = x.toDouble()
        val y1 = shelf[0] * v + s1[c]
        s1[c] = shelf[1] * v - shelf[3] * y1 + s2[c]
        s2[c] = shelf[2] * v - shelf[4] * y1
        val y2 = pass[0] * y1 + p1[c]
        p1[c] = pass[1] * y1 - pass[3] * y2 + p2[c]
        p2[c] = pass[2] * y1 - pass[4] * y2
        return y2 * y2
    }

    private fun addPower(power: Double) {
        hopSum += power
        if (++hopDone < hopFrames) return
        hops[hopIndex] = hopSum
        hopIndex = (hopIndex + 1) % HOPS
        hopsFilled = minOf(HOPS, hopsFilled + 1)
        hopSum = 0.0
        hopDone = 0
        // Short-term loudness (3 s) every second, for the loudness range and the sound analysis' dynamics.
        stHops[stIndex] = hops[(hopIndex + HOPS - 1) % HOPS]
        stIndex = (stIndex + 1) % ST_HOPS
        stFilled = minOf(ST_HOPS, stFilled + 1)
        if (stFilled == ST_HOPS && ++sinceShort >= ST_EVERY) {
            sinceShort = 0
            var s = 0.0
            for (h in 0 until ST_HOPS) s += stHops[h]
            if (shorts == shortPowers.size) shortPowers = shortPowers.copyOf(shortPowers.size * 2)
            shortPowers[shorts++] = s / (ST_HOPS * hopFrames)
        }
        if (hopsFilled < HOPS) return
        var sum = 0.0
        for (h in 0 until HOPS) sum += hops[h]
        if (blocks == powers.size) powers = powers.copyOf(powers.size * 2)
        // The four hops' energy over the four hops' samples: the block's mean square.
        powers[blocks++] = sum / (HOPS * hopFrames)
    }

    /** The integrated loudness (LUFS), or null for a song with nothing above the gate. */
    fun loudness(): Float? {
        if (blocks == 0) return null
        fun lufs(power: Double) = -0.691 + 10 * kotlin.math.log10(power)
        var loudSum = 0.0
        var loudCount = 0
        for (b in 0 until blocks) if (powers[b] > 0 && lufs(powers[b]) > -70) { loudSum += powers[b]; loudCount++ }
        if (loudCount == 0) return null
        val relative = lufs(loudSum / loudCount) - 10
        var gatedSum = 0.0
        var gatedCount = 0
        for (b in 0 until blocks) {
            val p = powers[b]
            if (p > 0 && lufs(p) > -70 && lufs(p) > relative) { gatedSum += p; gatedCount++ }
        }
        return lufs(if (gatedCount > 0) gatedSum / gatedCount else loudSum / loudCount).toFloat()
    }

    private companion object {
        /** 100 ms hops in a 400 ms block. */
        const val HOPS = 4
        /** 100 ms hops in a short-term (3 s) block, and how many hops apart the short-term values are taken (1 s). */
        const val ST_HOPS = 30
        const val ST_EVERY = 10
        /** Room for ten minutes of blocks (a scan reads fifteen at most). */
        const val INITIAL = 8192
    }
}

/** [b0, b1, b2, a1, a2] (a0 = 1) for a high shelf (RBJ's cookbook, as BS.1770's stage 1 at any sample rate). */
private fun biquadHighShelf(rate: Int, fc: Double, gainDb: Double, q: Double): DoubleArray {
    val a = Math.pow(10.0, gainDb / 40)
    val w = 2 * Math.PI * fc / rate
    val cw = kotlin.math.cos(w)
    val alpha = kotlin.math.sin(w) / (2 * q)
    val sa = 2 * kotlin.math.sqrt(a) * alpha
    val b0 = a * ((a + 1) + (a - 1) * cw + sa)
    val b1 = -2 * a * ((a - 1) + (a + 1) * cw)
    val b2 = a * ((a + 1) + (a - 1) * cw - sa)
    val a0 = (a + 1) - (a - 1) * cw + sa
    val a1 = 2 * ((a - 1) - (a + 1) * cw)
    val a2 = (a + 1) - (a - 1) * cw - sa
    return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
}

/** [b0, b1, b2, a1, a2] (a0 = 1) for a high-pass (BS.1770's stage 2, the "RLB" curve). */
private fun biquadHighPass(rate: Int, fc: Double, q: Double): DoubleArray {
    val w = 2 * Math.PI * fc / rate
    val cw = kotlin.math.cos(w)
    val alpha = kotlin.math.sin(w) / (2 * q)
    val a0 = 1 + alpha
    return doubleArrayOf((1 + cw) / 2 / a0, -(1 + cw) / a0, (1 + cw) / 2 / a0, -2 * cw / a0, (1 - alpha) / a0)
}

