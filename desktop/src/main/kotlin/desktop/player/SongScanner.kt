package desktop.player

import android.content.SharedPreferences
import com.prism.music.data.SongTraits
import com.prism.music.data.SongWaves
import com.prism.music.data.TraitsSink
import com.prism.music.data.model.Song
import com.prism.music.playback.Downmix
import com.prism.music.playback.Energy
import com.prism.music.playback.MixTempo
import com.prism.music.playback.MusicKey
import com.prism.music.playback.Tempo
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingDeque
import kotlin.math.abs
import kotlin.math.max

/**
 * The song scan (milestone 5, B19; normalization parity Wave 2): a song's tempo, beats, edges, key, loudness, peak and
 * energy, read with the phone's own maths ([MixTempo.analyse]: the same bands, key detector, loudness, descriptors,
 * tagger windows and song shape) from sound decoded by the desktop's own decoders. Crossfade places its blends by it,
 * Automix picks its moves by it, DJ mode orders by it and volume normalization uses its loudness/peak.
 *
 * What it finds is kept where the phone keeps it: the `mix_tempo`, `song_key`, `song_loudness`, `song_peak`,
 * `song_loudness_version` ([MixTempo.LUFS_VERSION]) and `mix_skipped` prefs (the same names and encodings, [prefs]) and
 * the `song_traits` table ([traits]). Figures are filed by the form actually heard ([Loudness.formId], [formOf]).
 *
 * One song at a time on one thread at the lowest priority, and as the phone does ([MixTempo.ease]): it steps aside while
 * the listener is busy ([busy]: a song opening, the sound just run dry), and asks only for the songs worth it
 * ([MixTempo.worthScanning]). A song's end waiting for its scan ([want] with `urgent`) goes first.
 *
 * [measure] is the blocking entry for "Measure songs now" and the scans the player makes ahead for Normalize: it
 * writes the phone-shaped figures, version, peak, waves shape, traits and analysis ([analyzer]).
 */
class SongScanner(
    /** Where a scan's sound comes from: the song's whole audio, from its start (the player's own opener; closed after). */
    private val open: (Song) -> Track,
    /** The phone's prefs files, by name (FilePrefsContext on the desktop). */
    private val prefs: (String) -> SharedPreferences,
    private val traits: TraitsSink? = null,
    /** The listener is busy now: a scan waits (checked between pieces of a song). */
    private val busy: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    /** Where each song's outline goes (the phone's files/waves): Mix it yourself's waveforms, the waveform bar's. */
    val waves: com.prism.music.data.SongWaves? = null,
    private val now: () -> Long = System::currentTimeMillis,
    /** The form id ([Loudness.formId]) for a song id; identity until wired to the player's picks/matched files. */
    @Volatile var formOf: (String) -> String = { it },
    /** Whether a form's audio is already on this computer (so `network = false` may still scan it). */
    @Volatile var onDevice: (Song, String) -> Boolean = { song, form -> song.isLocal || form.startsWith(Song.LOCAL_PREFIX) },
) : Closeable, SongScans {
    private val tempoPrefs = prefs("mix_tempo")
    private val loudPrefs = prefs("song_loudness")
    private val peakPrefs = prefs("song_peak")
    private val keyPrefs = prefs("song_key")
    private val versionPrefs = prefs("song_loudness_version")
    private val skippedPrefs = prefs("mix_skipped")
    /** Songs whose scan failed, and when each may be tried again. */
    private val failed = ConcurrentHashMap<String, Long>()
    private fun hasFailed(id: String) = failed[id]?.let { now() < it } == true

    /** Lets [id] be scanned again now, even inside the failure wait ([hasFailed]). */
    fun forgetFailed(id: String) { if (id.isNotBlank()) failed.remove(id) }

    /** Lets every id in [ids] be scanned again now, even inside the failure wait. */
    fun forgetFailed(ids: Collection<String>) { ids.filter { it.isNotBlank() }.forEach { failed.remove(it) } }

    /** The sound analysis hook (AnalysisStore on the app; a fake in tests), set by the integration. */
    @Volatile var analyzer: com.prism.music.analysis.SongAnalyzer? = null

    private class Wanted(val song: Song, val form: String)
    private val queue = LinkedBlockingDeque<Wanted>()
    private val queuedForms = ConcurrentHashMap.newKeySet<String>()
    private val queuedSongs = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var running = true
    /** The song being scanned now (its id), for tests and the diagnostics. */
    @Volatile var scanning: String? = null; private set
    /** The form being scanned now. */
    @Volatile private var scanningForm: String? = null
    /** Called on the scan thread after each song is done (found or not). */
    @Volatile var onScanned: (String, Tempo?) -> Unit = { _, _ -> }

    private val thread = Thread({ run() }, "prism-song-scan").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }

    /** A song's tempo and edges (the phone's MixTempo.cached), or null when it hasn't been scanned or has no clear beat. */
    override fun cached(id: String): Tempo? = tempoPrefs.getString(id, null)?.let(Tempo::decode)

    /** Its key (the phone's MixTempo.key), or null. */
    override fun key(id: String): MusicKey? = keyPrefs.getString(id, null)?.let(MusicKey::decode)

    override fun loudness(id: String): Float? = loudPrefs.getFloat(id, Float.NaN).takeIf { it.isFinite() }

    /** Whether the form's stored loudness is from the current measurement ([MixTempo.LUFS_VERSION]). */
    fun loudnessCurrent(id: String): Boolean = versionPrefs.getInt(id, 0) >= MixTempo.LUFS_VERSION

    /**
     * Whether [id]'s normalization figure can be used as it is: measured with the current meter and with its peak, or
     * measured and found to have nothing measurable (silence). Same rule as the phone's MixTempo.normalizationReady.
     */
    fun normalizationReady(id: String): Boolean {
        if (!loudPrefs.contains(id)) return false
        val lufs = loudness(id) ?: return true
        return loudnessCurrent(id) && peakPrefs.contains(id)
    }

    override fun scanned(id: String): Boolean {
        val lufs = loudness(id)
        val current = lufs == null || loudnessCurrent(id)
        return loudPrefs.contains(id) && current &&
            tempoPrefs.getString(id, null)?.let(Tempo::isOld) != true &&
            keyPrefs.getString(id, null).let { it != null && (it.startsWith("${MusicKey.VERSION}|") || it == "none:${MusicKey.VERSION}") }
    }

    /** Whether [id] (a form, or a song id) is kept from being scanned ([skip]). */
    fun skipped(id: String): Boolean = skippedPrefs.getBoolean(id, false)

    /** Keeps [id] from being scanned, now and after a restart. */
    fun skip(id: String) { if (id.isNotBlank()) skip(listOf(id)) }

    /** Keeps [ids] from being scanned, now and after a restart: a scan never starts for them. */
    fun skip(ids: Collection<String>) {
        val keep = ids.filter { it.isNotBlank() }.toSet()
        if (keep.isEmpty()) return
        val e = skippedPrefs.edit()
        keep.forEach { e.putBoolean(it, true) }
        e.apply()
        failed.keys.removeAll(keep)
    }

    /** Lets [id] be scanned again ([skip]). */
    fun unskip(id: String) { if (id.isNotBlank()) unskip(listOf(id)) }

    /** Lets [ids] be scanned again. */
    fun unskip(ids: Collection<String>) {
        val again = ids.filter { it.isNotBlank() }.toSet()
        if (again.isEmpty()) return
        val e = skippedPrefs.edit()
        again.forEach { e.remove(it) }
        e.apply()
        failed.keys.removeAll(again)
    }

    /** Lets every song kept from being scanned be scanned again. */
    fun unskipAll() {
        skippedPrefs.edit().clear().apply()
        failed.clear()
    }

    /** Whether [form] and its [song] have every figure this scanner keeps (loudness/peak, and the sound analysis when wanted). */
    private fun scanComplete(song: Song, form: String): Boolean {
        if (!scanned(form) || !normalizationReady(form)) return false
        val a = analyzer ?: return true
        if (a.needs(form)) return false
        if (song.id != form && a.needs(song.id)) return false
        return true
    }

    /** Asks for [songs] to be scanned (those not yet, current and with a peak), in order; [urgent] ones go first. */
    override fun want(songs: List<Song>, urgent: Boolean) {
        val todo = songs.filter { s ->
            if (s.id.isBlank() || s.isLive || s.isEpisode || s.isRss) false
            else {
                val form = runCatching { formOf(s.id) }.getOrDefault(s.id)
                !skipped(s.id) && !skipped(form) &&
                    !scanComplete(s, form) &&
                    !hasFailed(form) && !hasFailed(s.id)
            }
        }
        val list = if (urgent) todo.reversed() else todo
        for (s in list) {
            val form = runCatching { formOf(s.id) }.getOrDefault(s.id)
            if (urgent) {
                queue.removeIf { it.form == form }
                queuedForms.add(form); queuedSongs.add(s.id)
                queue.addFirst(Wanted(s, form))
                continue
            }
            if (!queuedForms.add(form)) continue
            queuedSongs.add(s.id)
            queue.addLast(Wanted(s, form))
        }
    }

    override fun pending(id: String): Boolean =
        id in queuedSongs || id in queuedForms || scanning == id || scanningForm == id

    override fun close() {
        running = false
        thread.interrupt()
    }

    private fun run() {
        while (running) {
            val w = try { queue.take() } catch (_: InterruptedException) { continue }
            // Marked as being scanned before it leaves the queue, so [pending] never reads false in between.
            scanning = w.song.id
            scanningForm = w.form
            queuedForms.remove(w.form)
            queuedSongs.remove(w.song.id)
            if (skipped(w.form) || skipped(w.song.id) || scanComplete(w.song, w.form) || hasFailed(w.form)) {
                scanning = null; scanningForm = null; continue
            }
            val started = System.nanoTime()
            val found = runCatching { scanNow(w.song, w.form) }
            scanning = null; scanningForm = null
            val ms = (System.nanoTime() - started) / 1_000_000
            found.onFailure {
                if (it is InterruptedException) return
                // A failure isn't forever: a file back on the computer, or a read that went wrong, is tried again later.
                failed[w.form] = now() + TRY_AGAIN_MS
                log("song scan of ${w.form} failed after $ms ms: $it")
            }
            // Too short (under 20 s of sound) or not read at all: kept as such, so it isn't fetched and read again each time.
            if (found.isSuccess && found.getOrNull() == null) {
                storeNone(w.form); log("scanned ${w.form} in $ms ms: too short to read")
            }
            found.getOrNull()?.let { s ->
                store(w.form, s, w.song.id)
                val t = s.tempo
                log("scanned ${w.form} in $ms ms: " + (if (t == null) "no clear beat" else "%.1f BPM (confidence %.1f), music %d–%d ms".format(t.bpm, t.confidence, t.firstSoundMs, t.lastSoundMs)) +
                    ", key ${s.key?.let { "${it.name} (${it.camelot})" } ?: "unclear"}")
            }
            runCatching { onScanned(w.form, found.getOrNull()?.tempo) }
        }
    }

    private fun scanNow(song: Song, form: String): MixTempo.Scan? {
        // Not even opened (a whole song fetched) while the listener is busy.
        waitWhileBusy()
        val t = open(song)
        try {
            val a = analyzer
            val source = song.id.takeIf { it != form }
            val describe = listOfNotNull(form, source).any { a?.needs(it) == true }
            val tagger = describe && a?.taggerReady() == true
            return scan(
                t.decoder,
                onWave = { w -> waves?.let { runCatching { it.put(form, w) } } },
                step = { waitWhileBusy() },
                describe = describe,
                tagger = tagger,
            )
        } finally {
            runCatching { t.close() }
        }
    }

    /**
     * Measures one song/form now, blocking the caller's thread (for "Measure songs now" and the player's scans ahead).
     * Writes the phone-shaped `mix_tempo`, `song_key`, `song_loudness`, `song_loudness_version`, `song_peak`, waves
     * shape, `song_traits` and, when [analyse] asks or the [analyzer] needs the form, its descriptors/tagger windows
     * ([com.prism.music.analysis.SongAnalyzer.record]). Respects [skipped] and [onDevice] with [network] false.
     * Returns null when the form is already current or the sound is too short/unavailable; ordinary decode/network
     * failures are logged and returned as null; only cancellation/interruption is thrown.
     */
    internal fun measure(
        form: String,
        song: Song,
        sourceSongId: String = song.id,
        network: Boolean = true,
        analyse: Boolean = false,
        peak: Boolean = true,
    ): MixTempo.Scan? {
        val id = form.ifBlank { sourceSongId }
        if (id.isBlank() || id.startsWith(Song.RSS_PREFIX) || song.isLive || song.isEpisode) return null
        val src = sourceSongId.ifBlank { song.id }
        if (skipped(id) || skipped(src)) return null
        val a = analyzer
        fun wantsAnalysis(x: String) = analyse && a?.needs(x) == true
        val analysisWanted = wantsAnalysis(id) || (src != id && wantsAnalysis(src))
        // Loudness work: a form already measured with the current meter and its peak (or found silent) is done; the
        // Mix/DJ tempo and key don't matter for an explicit normalization walk.
        val scanDone = if (peak) normalizationReady(id)
            else loudPrefs.contains(id) && (loudness(id) == null || loudnessCurrent(id))
        if (scanDone && !analysisWanted) return null
        if (hasFailed(id)) return null
        if (!running || Thread.interrupted()) throw InterruptedException("measurement of $id interrupted")
        // Open the form itself (its picked stream, or its local file): the caller's song may be the source song.
        val target = if (song.id == id) song else song.copy(id = id)
        if (!network && !runCatching { onDevice(target, id) }.getOrDefault(false)) return null
        val describe = listOfNotNull(id, src.takeIf { it != id }).any { a?.needs(it) == true }
        val tagger = describe && a?.taggerReady() == true
        val started = System.nanoTime()
        val found: Result<MixTempo.Scan?> = try {
            val t = open(target)
            try {
                Result.success(
                    scan(
                        t.decoder,
                        onWave = { w -> waves?.let { runCatching { it.put(id, w) } } },
                        step = { if (!running || Thread.interrupted()) throw InterruptedException() },
                        describe = describe,
                        tagger = tagger,
                    ),
                )
            } finally {
                runCatching { t.close() }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("measurement of $id interrupted").also { it.initCause(e) }
            Result.failure(e)
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        // A stop (interrupting this worker) means nothing of this scan is stored, even if it finished decoding meanwhile.
        if (Thread.interrupted()) throw InterruptedException("measurement of $id interrupted")
        if (found.isFailure) {
            val e = found.exceptionOrNull()!!
            failed[id] = now() + TRY_AGAIN_MS
            log("song scan of $id failed after $ms ms: $e")
            return null
        }
        val s = found.getOrNull()
        if (s == null) {
            storeNone(id)
            log("scanned $id in $ms ms: too short to read")
            return null
        }
        store(id, s, src)
        val t = s.tempo
        log("scanned $id in $ms ms: " + (if (t == null) "no clear beat" else "%.1f BPM (confidence %.1f), music %d–%d ms".format(t.bpm, t.confidence, t.firstSoundMs, t.lastSoundMs)) +
            ", key ${s.key?.let { "${it.name} (${it.camelot})" } ?: "unclear"}")
        runCatching { onScanned(id, s.tempo) }
        return s
    }

    /** Waits while the listener is busy (up to a minute at a time, as the phone's touches). */
    private fun waitWhileBusy() {
        var waited = 0
        while (running && waited < 60_000 && runCatching { busy() }.getOrDefault(false)) { Thread.sleep(100); waited += 100 }
        if (Thread.interrupted()) throw InterruptedException()
    }

    /** Read, and nothing to find (under 20 s of sound): no beat, no key, no loudness, but [scanned]. */
    private fun storeNone(id: String) {
        tempoPrefs.edit().putString(id, "none").apply()
        loudPrefs.edit().putFloat(id, Float.NaN).apply()
        peakPrefs.edit().putFloat(id, Float.NaN).apply()
        keyPrefs.edit().putString(id, "none:${MusicKey.VERSION}").apply()
        versionPrefs.edit().remove(id).apply()
    }

    private fun store(id: String, s: MixTempo.Scan, sourceSongId: String = id) {
        tempoPrefs.edit().putString(id, s.tempo?.encode() ?: "none").apply()
        loudPrefs.edit().putFloat(id, s.lufs ?: Float.NaN).apply()
        // A figure that couldn't be worked out (silence) isn't "measured" with the current version.
        val lufs = s.lufs
        versionPrefs.edit().let { e ->
            if (lufs != null && lufs.isFinite()) e.putInt(id, MixTempo.LUFS_VERSION) else e.remove(id)
            e.apply()
        }
        peakPrefs.edit().putFloat(id, s.peakDb?.takeIf { it.isFinite() } ?: Float.NaN).apply()
        keyPrefs.edit().putString(id, s.key?.encode() ?: "none:${MusicKey.VERSION}").apply()
        s.shape?.let { shape -> waves?.let { w -> runCatching { w.putShape(id, shape) } } }
        runCatching { traits?.record(SongTraits(id, s.tempo, s.key, s.lufs, Energy.of(s.lufs, s.tempo?.confidence, s.brightness), whole = true)) }
        s.features?.let { f ->
            runCatching { analyzer?.record(id, sourceSongId.takeIf { it != id }, f, s.tagWindows) }
        }
    }

    companion object {
        private const val TRY_AGAIN_MS = 10 * 60_000L

        /**
         * The app's scanner: prefs in [dataDir]`/prefs` (beside the others, shared through FilePrefsContext so the
         * player's loudness store sees the same files), traits in [database]'s `song_traits`, its steps logged to the
         * diagnostics.
         */
        fun create(
            dataDir: java.io.File,
            database: desktop.data.DesktopDatabase?,
            open: (Song) -> Track,
            busy: () -> Boolean,
            formOf: (String) -> String = { it },
            onDevice: (Song, String) -> Boolean = { song, form -> song.isLocal || form.startsWith(Song.LOCAL_PREFIX) },
        ): SongScanner {
            val ctx = android.content.FilePrefsContext.shared(java.io.File(dataDir, "prefs"))
            val sink = database?.let { db ->
                TraitsSink { t -> runCatching { db.write { r -> r.traits().let { dao -> if (SongTraits.replaces(t, dao.get(t.id))) dao.put(t.entity()) } } } }
            }
            return SongScanner(
                open, { name -> ctx.getSharedPreferences(name, 0) }, sink, busy, { line ->
                    com.prism.music.playback.AudioDiagnostics.log("background", line)
                }, runCatching { com.prism.music.data.SongWaves(android.content.Context(dataDir)) }.getOrNull(),
                formOf = formOf, onDevice = onDevice,
            )
        }

        /**
         * Reads a song from [d] (from its start) the way the phone's scan does: mono at about 11–12 kHz (every
         * rate/11025-th average, [Downmix]), at most 15 minutes, in [MixTempo.STREAM_CHUNK] pieces; [step] between
         * pieces. Its loudness is measured over its channels by the phone's shared BS.1770 meter; when [describe] asks
         * (the sound analysis needs it) descriptors and curves are read from the same decode, and with [tagger] the
         * tagger's 16 kHz windows are collected. Null under 20 s of sound.
         */
        internal fun scan(
            d: Decoder,
            onWave: (FloatArray) -> Unit = {},
            step: () -> Unit = {},
            describe: Boolean = false,
            tagger: Boolean = false,
        ): MixTempo.Scan? {
            if (d.sampleRate <= 0) return null
            val factor = max(1, d.sampleRate / 11025)
            val sr = d.sampleRate / factor
            val maxSamples = (MAX_SECONDS * sr).toInt()
            var buf = FloatArray(minOf(sr * 60, maxSamples))
            var count = 0
            var peak = 0f
            var acc = 0f
            var n = 0
            val meter = com.prism.music.playback.LoudnessMeter(d.sampleRate, 2)
            val stereo = FloatArray(2)
            val tap = if (tagger) com.prism.music.analysis.TaggerTap(d.sampleRate, d.durationUs / 1000) else null
            d.seek(0)
            while (true) {
                val c = d.read() ?: break
                step()
                val data = c.data
                for (f in 0 until c.frames) {
                    val l = data[2 * f]; val r = data[2 * f + 1]
                    val a = max(abs(l), abs(r)); if (a > peak) peak = a
                    stereo[0] = l; stereo[1] = r
                    meter.frame(stereo)
                    val mono = (l + r) * 0.5f
                    tap?.sample(mono)
                    acc += mono
                    if (++n == factor) {
                        if (count == buf.size) buf = buf.copyOf(minOf(buf.size * 2, maxSamples))
                        buf[count++] = acc / factor
                        acc = 0f
                        n = 0
                        if (count >= maxSamples) break
                    }
                }
                if (count >= maxSamples) break
            }
            if (count < sr * 20) return null
            val lufs = meter.loudness()
            val stats = if (describe) meter.stats() else null
            val decoded = MixTempo.Decoded(
                buf, count, sr, peak, lufs = lufs,
                loudness = stats,
                truePeak = if (describe) peak else 0f,
                tagWindows = tap?.windows().orEmpty(),
            )
            return MixTempo.analyse(
                decode = { decoded },
                onSamples = { pcm, n2, _ -> onWave(SongWaves.outline(pcm, n2)) },
                step = step,
                describe = describe,
            )
        }

        private const val MAX_SECONDS = 15 * 60L
    }
}
