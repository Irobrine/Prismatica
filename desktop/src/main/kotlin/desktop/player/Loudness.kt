package desktop.player

import android.content.SharedPreferences
import com.prism.music.data.model.Song
import com.prism.music.playback.MixTempo
import java.io.File
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/**
 * Volume leveling's numbers, as the phone's NormalizerProcessor has them: how many dB a song moves to reach the level
 * picked (Settings → Sound & quality, -14 LUFS unless changed), from its measured loudness, else from YouTube's figure.
 */
object Leveling {
    /** The phone's TARGET_LUFS: the reference YouTube's loudnessDb is counted from. */
    const val REFERENCE_LUFS = -14f
    private const val CEILING_DB = -1f
    private const val LIMITED_DB = 6f
    private const val MAX_LIFT_DB = 20f
    private const val MAX_CUT_DB = 24f

    /** dB to bring a song measured at [lufs] (peaks at [peakDb], when known) to [target]. */
    fun gainFor(target: Float, lufs: Float, peakDb: Float? = null): Float {
        val want = target - lufs
        if (want <= 0f) return want.coerceAtLeast(-MAX_CUT_DB)
        val room = peakDb?.let { CEILING_DB - it + LIMITED_DB } ?: LIMITED_DB
        return minOf(want, room, MAX_LIFT_DB).coerceAtLeast(0f)
    }

    /** #628: YouTube's figure only ever turns a song down; lifting waits for Prism's own measurement. */
    fun gainForYouTube(target: Float, ytLoudnessDb: Float): Float = gainFor(target, REFERENCE_LUFS + ytLoudnessDb).coerceAtMost(0f)

    /**
     * The gain (dB) for one song: off is 0; with [album] (the loudest measured song of an album playing through, and
     * the album's highest peak) every song gets the album's; else its own measurement; else YouTube's [yt]; else 0.
     */
    fun gainDb(on: Boolean, target: Float, measured: Measured?, yt: Float?, album: Measured?): Float = when {
        !on -> 0f
        album != null -> gainFor(target, album.lufs, album.peakDb)
        measured != null -> gainFor(target, measured.lufs, measured.peakDb)
        yt != null -> gainForYouTube(target, yt)
        else -> 0f
    }

    /** "Albums as they are": the loudest of [songs] measured so far, with the highest peak (null while any is unknown). */
    fun album(songs: List<Measured?>): Measured? {
        val known = songs.filterNotNull()
        if (known.isEmpty()) return null
        val peaks = known.map { it.peakDb }
        return Measured(known.maxOf { it.lufs }, if (songs.any { it == null } || null in peaks) null else peaks.maxOf { it!! })
    }

    fun linear(db: Float): Float = 10f.pow(db / 20f)
}

/** A song's measured loudness: integrated LUFS and its sample peak (dBFS, null when not known). */
data class Measured(val lufs: Float, val peakDb: Float?)

/**
 * What a song's sound is, and how loud it is: the one place that knows which id names the recording actually heard (its
 * *form*) and which loudness figure applies to it (the phone's playback/Loudness.kt).
 *
 * A song can be heard as several recordings: its own, a music video of it (watched, or playing in its place), a version
 * the listener picked to hear instead (SongVersions), a file picked for it, or a file matched to it on this computer.
 * Every figure — measured by the scan ([SongScanner]/[MixTempo]) and YouTube's — is keyed by [formId], and no other
 * code reads or writes one.
 */
class Loudness(
    /** YouTube's figure per form heard ([formId]); the pref file is `loudness`, as on the phone. */
    private val prefs: SharedPreferences,
    /** A form's measured integrated loudness (LUFS), once it's been scanned. */
    private val measuredOf: (id: String) -> Float?,
    /** A form's loudest sample (dBFS), measured with its loudness. */
    private val peakOf: (id: String) -> Float?,
    /** Whether what's measured of the form is from the current measurement ([MixTempo.LUFS_VERSION]). */
    private val measuredCurrentOf: (id: String) -> Boolean,
    /** SongVersions.of: the recording picked for a song (a streamed version, or a local file). */
    private val pickedOf: (songId: String) -> String? = { null },
    /** The local file matched to a song (OwnFileMatcher): when one is, that file is what plays, so it is the form. */
    private val fileMatchedId: (songId: String) -> String? = { null },
    /** The music video whose sound plays in a song's place (#93). Empty on the desktop (no video fallback yet). */
    private val soundFrom: Map<String, String> = emptyMap(),
) {
    /**
     * The id of the audio actually heard when [songId] plays with [videoId] armed: the video, else the file picked for
     * it, else the computer's own file matched to it, else the video whose sound plays in its place, else the recording
     * picked for it, else the song itself.
     *
     * A song that is itself a local file ([isLocal]) ignores a pick: the player plays that file, so the file's own
     * figure is the one that describes what's heard.
     */
    fun formId(songId: String, videoId: String? = null): String =
        videoId
            // A file picked for the song plays from the file, whatever its version would stream.
            ?: pickedOf(songId)?.takeIf { isLocal(it) }
            // The own file matched to it: the file is what plays, so its id is the form.
            ?: fileMatchedId(songId)
            ?: soundFrom[songId]
            ?: (if (isLocal(songId)) songId else pickedOf(songId))
            ?: songId

    /** Whether [id] names one of the computer's own files ([Song.LOCAL_PREFIX]): measured from the file, never asked of YouTube. */
    fun isLocal(id: String): Boolean = id.startsWith(Song.LOCAL_PREFIX)

    /**
     * Where a [Figure] came from, worst first, so that a later figure from a better one may take over ([LoudnessCatchUp]):
     * a measured figure describes the form heard; YouTube's stands in until it's measured; a fallback is another
     * recording's (the song's own, while its video just started).
     */
    enum class Source {
        NONE, YOUTUBE_FALLBACK, YOUTUBE, MEASURED_FALLBACK, MEASURED;

        /** Whether a figure from this source says more than one from [other] (a later, better figure may take over). */
        fun improves(on: Source): Boolean = ordinal > on.ordinal

        /** How the figure is named in the diagnostics and the PrismNormalize log. */
        val label: String get() = when (this) {
            NONE -> "none"
            YOUTUBE -> "YouTube"
            YOUTUBE_FALLBACK -> "YouTube (the song's)"
            MEASURED -> "measured"
            MEASURED_FALLBACK -> "measured (the song's, video just switched)"
        }
    }

    /**
     * The figure for a form: what it's played at, and where that came from.
     *
     * @property gainDb the gain (dB) to play the form at ([Leveling.gainFor]: loud ones lowered, quiet ones lifted as far
     *   as their peaks allow).
     * @property source where it came from; [Source.NONE] is 0 dB, played as it is.
     * @property level the figure itself, for diagnostics: LUFS when measured, YouTube's dB when not, null for none.
     */
    data class Figure(val gainDb: Float, val source: Source, val level: Float? = null)

    /**
     * The figure that applies to the form heard when [songId] plays with [videoId] armed, at [target] LUFS, best first:
     * the form's measured loudness (current version only), its YouTube figure, else nothing. A video of the song may
     * start on the song's own figures until its own are in; a picked version or a soundFrom video gets none of that.
     */
    fun figure(songId: String, videoId: String?, target: Float): Figure {
        val form = formId(songId, videoId)
        // A video armed for the song: the only form that may fall back to the song's figures (not a pick, not soundFrom).
        val videoForm = videoId != null && videoId != songId
        measuredFigure(form, target, Source.MEASURED)?.let { return it }
        if (videoForm) measuredFigure(songId, target, Source.MEASURED_FALLBACK)?.let { return it }
        youtubeFigure(form, target, Source.YOUTUBE)?.let { return it }
        if (videoForm) youtubeFigure(songId, target, Source.YOUTUBE_FALLBACK)?.let { return it }
        return Figure(0f, Source.NONE)
    }

    /**
     * [id]'s measured figure, if what's measured of it is from the current [MixTempo.LUFS_VERSION]. An older measurement
     * may describe another recording (or another meter), so it isn't trusted; the scan measures the form again and
     * [LoudnessCatchUp] puts the figure on when it lands.
     */
    private fun measuredFigure(id: String, target: Float, source: Source): Figure? {
        if (!measuredCurrentOf(id)) return null
        val lufs = measuredOf(id) ?: return null
        if (!lufs.isFinite()) return null
        return Figure(Leveling.gainFor(target, lufs, peakOf(id)), source, lufs)
    }

    /** [id]'s YouTube figure as a gain: its `loudnessDb` is relative to [YOUTUBE_REFERENCE_LUFS]; it only turns down. */
    private fun youtubeFigure(id: String, target: Float, source: Source): Figure? {
        val db = youtubeDb(id) ?: return null
        if (!db.isFinite()) return null
        return Figure(Leveling.gainForYouTube(target, db), source, db)
    }

    /** YouTube's loudness figure for [id] (dB from its reference level), or null when it hasn't been asked for. */
    fun youtubeDb(id: String): Float? =
        runCatching { prefs.getFloat(id, Float.NaN) }.getOrNull()?.takeIf { it.isFinite() }

    /** Whether YouTube's figure for [id] is a finite, usable figure (a corrupt NaN doesn't block asking again). */
    fun hasYoutube(id: String): Boolean = youtubeDb(id) != null

    /** Keeps YouTube's figure for [id] for the next start, offline too; a non-finite value removes any invalid entry. */
    fun rememberYoutube(id: String, db: Float) {
        if (db.isFinite()) prefs.edit().putFloat(id, db).apply()
        else prefs.edit().remove(id).apply()
    }

    /** The form's measured integrated loudness (LUFS), once it's been scanned: its own recording's. */
    fun measured(id: String): Float? = measuredOf(id)?.takeIf { it.isFinite() }

    /** Whether what's measured of [id] is from the current measurement. */
    fun measuredCurrent(id: String): Boolean = measuredCurrentOf(id)

    /** The form's loudest sample (dBFS), measured with its loudness. */
    fun peak(id: String): Float? = peakOf(id)?.takeIf { it.isFinite() }

    companion object {
        /**
         * What YouTube's `loudnessDb` is measured from: 0 is a song at YouTube's own -14 LUFS, positive means louder than
         * that (so it's brought down that much at Prism's default target).
         */
        const val YOUTUBE_REFERENCE_LUFS = -14f
    }
}

/** A better figure still sets a form's volume this far into it (the phone's CATCHUP_MS). */
const val CATCHUP_MS = 20_000L
/** A better figure landing after SETTLE_MS has to be at least this far from the one in use to be worth hearing (dB). */
const val CATCHUP_MIN_CHANGE_DB = 0.5f
/** How long that change takes (s): slow enough not to be a jump, quick enough to be right through the song. */
const val CATCHUP_GLIDE_SEC = 1.5f

/**
 * The catch-up window: a better figure that lands in the first [windowMs] of a form still sets its volume, once, so a
 * song's first play lands at the same level as every later one. One catch-up per listen: a song, or another form of it
 * (its video, the version picked for it), is a new listen ([start]), and opens the window again.
 */
class LoudnessCatchUp(
    private val windowMs: Long = CATCHUP_MS,
    private val minChangeDb: Float = CATCHUP_MIN_CHANGE_DB,
) {
    /** The form this listen is of, and when it started. */
    private var form: String? = null
    private var startedAtMs = 0L
    /** The source of the figure now in use (what a better one must say more than). */
    private var source = Loudness.Source.NONE
    /** The catch-up has been used for this listen: no figure moves it again. */
    private var used = false

    /** The form [formId] starts now, at [atMs]: its window opens, and a better figure may set its volume. */
    fun start(formId: String?, atMs: Long) {
        form = formId
        startedAtMs = atMs
        source = Loudness.Source.NONE
        used = false
    }

    /** The figure now in use for [formId]: later arrivals improve on this one. */
    fun note(formId: String?, figure: Loudness.Figure) {
        if (formId != null && formId == form) source = figure.source
    }

    /**
     * Whether [figure], landing at [atMs], should take over the volume in use ([gainDbNow]): the form is this listen's,
     * the window is open, it hasn't been used yet, the figure says more than the one in use, and it's at least
     * [minChangeDb] away.
     */
    fun wants(formId: String?, figure: Loudness.Figure, gainDbNow: Float, atMs: Long): Boolean =
        formId != null && formId == form && !used && atMs - startedAtMs < windowMs &&
            figure.source.improves(source) && abs(figure.gainDb - gainDbNow) >= minChangeDb

    /** The figure is the volume now: no figure moves this listen's volume a second time. */
    fun took(formId: String?, figure: Loudness.Figure) {
        used = true
        note(formId, figure)
    }
}

/**
 * Integrated loudness (ITU-R BS.1770 / EBU R128) of a stereo stream, delegating to the phone's shared channel-aware
 * meter ([com.prism.music.playback.LoudnessMeter], the same BS.1770 weighting/gating and [MixTempo.LUFS_VERSION] as the
 * song scan). Measures a song as it is decoded, so a song played through from its start is measured once and leveled by
 * its real loudness next time.
 */
class LoudnessMeter(rate: Int) {
    private val meter = com.prism.music.playback.LoudnessMeter(rate, 2)
    private val frame = FloatArray(2)
    private var peak = 0f
    var frames = 0L; private set

    fun feed(data: FloatArray, n: Int) {
        for (i in 0 until n) {
            val l = data[2 * i]; val r = data[2 * i + 1]
            val a = maxOf(abs(l), abs(r))
            if (a > peak) peak = a
            frame[0] = l; frame[1] = r
            meter.frame(frame)
        }
        frames += n
    }

    /** The integrated loudness so far, or null when there's too little (under a block) or it's all silence. */
    fun result(): Measured? {
        val lufs = meter.loudness() ?: return null
        return Measured(lufs, if (peak > 0f) (20 * log10(peak.toDouble())).toFloat() else null)
    }

    companion object {
        /** The measurement version stored with each figure ([MixTempo.LUFS_VERSION]). */
        const val VERSION = MixTempo.LUFS_VERSION
    }
}

/** A tiny SharedPreferences over a map (the legacy standalone store's YouTube figures). */
private class MapPrefs(private val onChange: () -> Unit = {}) : SharedPreferences {
    private val map = ConcurrentHashMap<String, String>()
    fun loadFloat(key: String, value: Float) { map[key] = value.toString() }
    override fun getString(key: String, def: String?): String? = map[key] ?: def
    override val all: Map<String, *> get() = HashMap(map)
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = LinkedHashMap<String, String?>()
        private var clear = false
        override fun putString(key: String, value: String?) = apply { puts[key] = value }
        override fun remove(key: String) = apply { puts[key] = null }
        override fun clear() = apply { clear = true }
        override fun apply() { commit() }
        override fun commit(): Boolean {
            if (clear) map.clear()
            puts.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            onChange()
            return true
        }
    }
}

/**
 * Measured songs and YouTube's loudness figures, kept between runs in the phone's own preference files under
 * `<data>/prefs`: `song_loudness` (LUFS or NaN), `song_peak` (dBFS or NaN), `song_loudness_version`
 * ([MixTempo.LUFS_VERSION]) and `loudness` (YouTube's dB per form). SongScanner reads and writes the very same files,
 * so player measurements, scans, "Measure songs now" and phone backups share one source of truth.
 *
 * The no-arg/[LoudnessStore] constructor over a [File] is the legacy standalone properties-file form, kept for tests
 * and old runs; [LoudnessStore] with a prefs provider is the canonical phone-shaped store. A legacy
 * `loudness.properties` can be migrated once into the canonical files. Old-version and non-finite figures are rejected.
 */
class LoudnessStore private constructor(private val backing: Backing) {
    /** Canonical phone prefs, with an optional old loudness.properties migrated once into them. */
    constructor(prefs: (String) -> SharedPreferences, legacyFile: File? = null) :
        this(PrefsBacking(prefs, legacyFile))

    /** Legacy standalone .properties file (or null: in memory), kept source-compatible with older callers/tests. */
    constructor(file: File?) : this(LegacyBacking(file))

    fun measured(id: String): Measured? {
        if (!backing.measuredCurrent(id)) return null
        val lufs = backing.measuredLufs(id)?.takeIf { it.isFinite() } ?: return null
        val peak = backing.measuredPeak(id)?.takeIf { it.isFinite() }
        return Measured(lufs, peak)
    }

    fun measuredCurrent(id: String): Boolean = backing.measuredCurrent(id)

    fun youtube(id: String): Float? = backing.youtubeDb(id)?.takeIf { it.isFinite() }

    fun hasYoutube(id: String): Boolean = backing.hasYoutube(id)

    fun putMeasured(id: String, m: Measured) = backing.putMeasured(id, m)

    fun putYouTube(id: String, db: Float) = backing.putYouTube(id, db)

    /** The form-aware index over this store's figures (picked version, matched local file, soundFrom). */
    fun index(
        pickedOf: (String) -> String? = { null },
        fileMatchedId: (String) -> String? = { null },
        soundFrom: Map<String, String> = emptyMap(),
    ): Loudness = Loudness(
        prefs = backing.youtubePrefs(),
        measuredOf = { id -> backing.measuredLufs(id) },
        peakOf = { id -> backing.measuredPeak(id) },
        measuredCurrentOf = { id -> backing.measuredCurrent(id) },
        pickedOf = pickedOf,
        fileMatchedId = fileMatchedId,
        soundFrom = soundFrom,
    )

    /** Writes what is waiting to be written now (legacy properties file; canonical prefs already applied). */
    fun flush() = backing.flush()

    private interface Backing {
        fun measuredLufs(id: String): Float?
        fun measuredPeak(id: String): Float?
        fun measuredCurrent(id: String): Boolean
        fun youtubeDb(id: String): Float?
        fun hasYoutube(id: String): Boolean
        fun youtubePrefs(): SharedPreferences
        fun putMeasured(id: String, m: Measured)
        fun putYouTube(id: String, db: Float)
        fun flush()
    }

    /** The phone's prefs files (`song_loudness`, `song_peak`, `song_loudness_version`, `loudness`), canonical on the desktop. */
    private class PrefsBacking(private val prefs: (String) -> SharedPreferences, legacyFile: File?) : Backing {
        private val loud = prefs("song_loudness")
        private val peak = prefs("song_peak")
        private val version = prefs("song_loudness_version")
        private val youtube = prefs("loudness")

        init { migrate(legacyFile) }

        /** One-time copy of old desktop `loudness.properties` into the canonical prefs (absent keys only, finite only). */
        private fun migrate(file: File?) {
            val f = file ?: return
            if (!f.isFile) return
            runCatching {
                val p = Properties().apply { f.inputStream().use { load(it) } }
                val loudEdit = loud.edit()
                val peakEdit = peak.edit()
                val versionEdit = version.edit()
                val ytEdit = youtube.edit()
                var touched = false
                for (k in p.stringPropertyNames()) {
                    val v = p.getProperty(k)
                    when {
                        k.startsWith("m.") -> {
                            val id = k.substring(2)
                            if (id.isBlank() || loud.contains(id) || version.contains(id)) continue
                            val parts = v.split(',')
                            val lufs = parts[0].toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                            val peakDb = parts.getOrNull(1)?.toFloatOrNull()?.takeIf { it.isFinite() }
                            loudEdit.putFloat(id, lufs)
                            peakEdit.putFloat(id, peakDb ?: Float.NaN)
                            // Old desktop measurements were made by the stereo meter; the shared meter agrees on stereo.
                            versionEdit.putInt(id, MixTempo.LUFS_VERSION)
                            touched = true
                        }
                        k.startsWith("y.") -> {
                            val id = k.substring(2)
                            if (id.isBlank() || youtube.contains(id)) continue
                            val db = v.toFloatOrNull()?.takeIf { it.isFinite() } ?: continue
                            ytEdit.putFloat(id, db)
                            touched = true
                        }
                    }
                }
                if (touched) { loudEdit.apply(); peakEdit.apply(); versionEdit.apply(); ytEdit.apply() }
            }
        }

        override fun measuredLufs(id: String): Float? = loud.getFloat(id, Float.NaN).takeIf { it.isFinite() }

        override fun measuredPeak(id: String): Float? = peak.getFloat(id, Float.NaN).takeIf { it.isFinite() }

        override fun measuredCurrent(id: String): Boolean = version.getInt(id, 0) >= MixTempo.LUFS_VERSION

        override fun youtubeDb(id: String): Float? =
            runCatching { youtube.getFloat(id, Float.NaN) }.getOrNull()?.takeIf { it.isFinite() }

        override fun hasYoutube(id: String): Boolean = youtubeDb(id) != null

        override fun youtubePrefs(): SharedPreferences = youtube

        override fun putMeasured(id: String, m: Measured) {
            val lufs = m.lufs.takeIf { it.isFinite() }
            val peakDb = m.peakDb?.takeIf { it.isFinite() }
            if (lufs == null) {
                // Nothing measurable (silence): not "measured current", so scan work sees there is no figure to trust.
                loud.edit().putFloat(id, Float.NaN).apply()
                version.edit().remove(id).apply()
                peak.edit().putFloat(id, Float.NaN).apply()
                return
            }
            loud.edit().putFloat(id, lufs).apply()
            peak.edit().putFloat(id, peakDb ?: Float.NaN).apply()
            version.edit().putInt(id, MixTempo.LUFS_VERSION).apply()
        }

        override fun putYouTube(id: String, db: Float) {
            if (db.isFinite()) youtube.edit().putFloat(id, db).apply()
            else youtube.edit().remove(id).apply()
        }

        override fun flush() {}
    }

    /** Old standalone .properties store (`m.<id>=lufs,peak`, `y.<id>=db`), for tests and compatibility. */
    private class LegacyBacking(private val file: File?) : Backing {
        private val measured = ConcurrentHashMap<String, Measured>()
        private val youtube = MapPrefs { save() }
        private val waiting = AtomicBoolean(false)

        init {
            val f = file
            if (f != null && f.isFile) runCatching {
                val p = Properties().apply { f.inputStream().use { load(it) } }
                for (k in p.stringPropertyNames()) {
                    val v = p.getProperty(k)
                    when {
                        k.startsWith("m.") -> v.split(',').let { parts ->
                            val lufs = parts[0].toFloatOrNull()?.takeIf { it.isFinite() } ?: return@let
                            val peak = parts.getOrNull(1)?.toFloatOrNull()?.takeIf { it.isFinite() }
                            measured[k.substring(2)] = Measured(lufs, peak)
                        }
                        k.startsWith("y.") -> v.toFloatOrNull()?.takeIf { it.isFinite() }?.let {
                            youtube.loadFloat(k.substring(2), it)
                        }
                    }
                }
            }
        }

        override fun measuredLufs(id: String): Float? = measured[id]?.lufs?.takeIf { it.isFinite() }

        override fun measuredPeak(id: String): Float? = measured[id]?.peakDb?.takeIf { it.isFinite() }

        override fun measuredCurrent(id: String): Boolean = measured[id]?.lufs?.isFinite() == true

        override fun youtubeDb(id: String): Float? =
            runCatching { youtube.getFloat(id, Float.NaN) }.getOrNull()?.takeIf { it.isFinite() }

        override fun hasYoutube(id: String): Boolean = youtubeDb(id) != null

        override fun youtubePrefs(): SharedPreferences = youtube

        override fun putMeasured(id: String, m: Measured) {
            if (!m.lufs.isFinite()) measured.remove(id)
            else measured[id] = Measured(m.lufs, m.peakDb?.takeIf { it.isFinite() })
            save()
        }

        override fun putYouTube(id: String, db: Float) {
            if (db.isFinite()) youtube.edit().putFloat(id, db).apply()
            else youtube.edit().remove(id).apply()
        }

        private fun save() {
            if (file == null || !waiting.compareAndSet(false, true)) return
            writer.schedule({ flush() }, 3, TimeUnit.SECONDS)
        }

        override fun flush() {
            val f = file ?: return
            if (!waiting.getAndSet(false)) return
            runCatching {
                val p = Properties()
                measured.forEach { (k, v) -> p.setProperty("m.$k", "${v.lufs},${v.peakDb ?: ""}") }
                youtube.all.forEach { (k, v) -> if (v != null) p.setProperty("y.$k", v.toString()) }
                val out = java.io.ByteArrayOutputStream()
                p.store(out, "Prism: songs' loudness for volume leveling")
                desktop.data.writeWhole(f.absoluteFile, out.toString(Charsets.ISO_8859_1))
            }
        }
    }

    private companion object {
        val writer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "prism-loudness").apply { isDaemon = true } }
    }
}
