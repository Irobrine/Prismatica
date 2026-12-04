package com.prism.music.data.enhance

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.ModelStore
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.Song
import com.prism.music.playback.sing.OrtLoader
import com.prism.music.playback.sing.Resampler
import com.prism.music.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToLong

/** What a manual enhancement needs and doesn't have. The UI offers the download, never starts it. */
class EnhanceMissingModel(val model: EnhanceModel?, val runtime: Boolean) : IOException(
    when {
        runtime && model != null -> tr(R.string.enhance_needs_runtime_and, model.title)
        runtime -> tr(R.string.enhance_needs_runtime)
        model != null -> tr(R.string.enhance_needs_model, model.title)
        else -> tr(R.string.enhance_needs_something)
    },
)

class EnhanceNoAudio : IOException(tr(R.string.enhance_song_isn_t_on_the_phone))
class EnhanceNoLyrics : IOException(tr(R.string.enhance_no_lyrics))
class EnhanceUnsupportedLanguage : IOException(tr(R.string.enhance_unsupported_language))

/** The three operations are separate: a listener can sync words without separating, or make a karaoke track without them. */
enum class EnhanceKind { LYRICS, VOCALS, INSTRUMENTAL, EXTERNAL }

data class EnhanceOptions(
    /** Use the separated vocals as the aligner's input when they're there (cleaner than the mix). */
    val useVocals: Boolean = true,
    /** Re-run even when a valid result is cached (the manual action always re-runs; batch honors this). */
    val force: Boolean = true,
)

/**
 * Runs lyrics alignment and vocal separation off the main thread, one heavy job at a time, and keeps a queue that
 * survives a restart. Both engines are optional downloads; a job that finds one missing fails with
 * [EnhanceMissingModel] before decoding anything, and the UI offers the download. Nothing here touches the original
 * audio, the original lyrics, or an external instrumental.
 */
@UnstableApi
class EnhancementService(private val c: AppContainer, val store: EnhanceStore) {
    val models = EnhanceModelStore(c.app, c.http)

    private val json = Json { ignoreUnknownKeys = true }
    private val jobsFile = File(c.app.filesDir, "lyrics-enhance/jobs.json")
    /**
     * One background thread for the heavy work, at Android's background priority: the engines are hundreds of times
     * slower than the player, and a battery saver's processor should give the music the cores first.
     */
    private val heavy = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "PrismEnhance").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + heavy)
    /** Wakes the one worker: a burst of enqueues is a single wake, and nothing is lost between jobs. */
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    /** Writes the queue's file off the caller's thread (a big batch is a multi-megabyte write). */
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobsDirty = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _tasks = MutableStateFlow<List<EnhanceTask>>(emptyList())
    val tasks: StateFlow<List<EnhanceTask>> = _tasks

    /** What the job running is doing now ("decoding the song", "separating on the PC"…), for the PC's window; "" between. */
    private val _stage = MutableStateFlow("")
    val stage: StateFlow<String> = _stage

    private fun setStage(text: String) { _stage.value = text }

    /** What's being got ready before any job is queued (a batch's lyrics being looked at), or null. */
    val note = MutableStateFlow<String?>(null)

    /**
     * The two engines, kept between songs instead of rebuilt for each one: loading the aligner costs ~9 s and the
     * separator ~5 s on a phone, which for a batch of songs is most of the time it isn't inferring. The slots are
     * emptied when the queue has been idle for a while ([unloadEnginesWhenIdle]) and after a run whose session can't be
     * trusted to carry on ([EnhanceKind] tells which engine a job used).
     */
    private val aligners = EngineSlot {
        QwenAligner.load(
            OrtLoader.environment(runtimeDir()), alignerDir(),
            threads = minOf(3, Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1),
        )
    }
    private val separators = EngineSlot {
        // Every core but one, by the model's own default: the run's threads are logged beside its realtime figure.
        HtDemucs.load(OrtLoader.environment(runtimeDir()), separatorDir())
    }

    private val cancelled = java.util.concurrent.ConcurrentHashMap<String, AtomicBoolean>()

    init {
        scope.launch(Dispatchers.IO) {
            // Scratch audio from a run the process didn't finish is never read again; the results (and a model's .part
            // download, which is resumable) are elsewhere.
            c.app.cacheDir.listFiles { f -> f.name.startsWith("enhance_") }?.forEach { it.delete() }
            loadJobs()
        }
        // One worker for the whole queue: it waits here, takes a job at a time, and goes back to waiting. A job queued
        // while the last one is finishing can't be missed, as it could when each walk had its own short-lived worker.
        scope.launch {
            for (signal in wake) {
                try {
                    drainQueue()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Nothing here should throw (a job's own failures are its own), but a walk that dies mustn't take
                    // the worker with it: the next enqueue still has to be picked up.
                    Log.w("PrismEnhance", "the queue's walk stopped: $e")
                }
            }
        }
    }

    // ------------------------------------------------------------------ readiness and downloads

    fun runtimeReady(): Boolean = ModelStore.Model.singRuntime()?.let { c.models.ready(it) } == true

    /**
     * The PC's engine over the cable (docs/pc-bridge.md, "Lyrics enhancement on the PC"): while the bridge is on the
     * USB link and the PC offers it, it does the work instead of the phone's engines, which needn't be downloaded.
     */
    private fun pc(): com.prism.music.bridge.PcEnhance? = runCatching { c.pcBridge.enhance }.getOrNull()
    fun pcAligns(): Boolean = pc()?.canAlign() == true
    fun pcSeparates(): Boolean = pc()?.canSeparate() == true

    /** Whether the PC will do all of [kinds] (then nothing has to be downloaded on the phone for them). */
    fun pcCovers(kinds: Set<EnhanceKind>): Boolean = kinds.isNotEmpty() && kinds.all {
        when (it) {
            EnhanceKind.LYRICS -> pcAligns()
            EnhanceKind.VOCALS, EnhanceKind.INSTRUMENTAL -> pcSeparates()
            EnhanceKind.EXTERNAL -> true
        }
    }

    fun alignerReady(): Boolean = pcAligns() || (runtimeReady() && models.ready(EnhanceModel.ALIGNER))
    fun separatorReady(): Boolean = pcSeparates() || (runtimeReady() && models.ready(EnhanceModel.SEPARATOR))

    /** A result made with [version] is current: the phone's model as installed, or the PC's (kept whatever the phone has). */
    private fun current(version: String, model: EnhanceModel) = version == model.version || version.startsWith(PC_VERSION)

    private fun runtimeDir(): File {
        val runtime = ModelStore.Model.singRuntime()
        if (runtime == null || !c.models.ready(runtime)) throw EnhanceMissingModel(null, runtime = true)
        return c.models.dir(runtime)
    }

    private fun alignerDir(): File {
        if (!models.ready(EnhanceModel.ALIGNER)) throw EnhanceMissingModel(EnhanceModel.ALIGNER, runtime = false)
        return models.dir(EnhanceModel.ALIGNER)
    }

    private fun separatorDir(): File {
        if (!models.ready(EnhanceModel.SEPARATOR)) throw EnhanceMissingModel(EnhanceModel.SEPARATOR, runtime = false)
        return models.dir(EnhanceModel.SEPARATOR)
    }

    /** Downloads the ONNX engine too when it isn't here; returns true when both the engine and [model] are ready. */
    suspend fun download(model: EnhanceModel, onProgress: ((Float) -> Unit)? = null): Boolean {
        val runtime = ModelStore.Model.singRuntime()
        if (runtime != null && !c.models.ready(runtime)) c.models.download(runtime)
        return models.download(model, onProgress)
    }

    fun delete(model: EnhanceModel) {
        models.delete(model)
        // Generated lyrics and audio are deliberately untouched: removing a model frees the model, not the listener's work.
        // Its session goes too, after any job still running on it: a job in the next moments mustn't be served by a graph
        // whose files are gone (the record it writes would carry the new model's version).
        scope.launch {
            when (model) {
                EnhanceModel.ALIGNER -> aligners.drop()
                EnhanceModel.SEPARATOR -> separators.drop()
            }
        }
    }

    /**
     * The overlay the lyrics repository asks for on every load. Only a result made from these exact lyrics and this
     * recording, with the model version that is installed now (or with no model installed at all: removing a model never
     * deletes or hides what it made), is applied. A source's own words are never changed when the record doesn't fit.
     */
    fun overlay(song: Song, lyrics: Lyrics): Lyrics {
        val record = store.alignment(song.id) ?: return lyrics
        // The listener may have turned this song's generated words off: the source's own timings are shown instead.
        if (!store.lyricsEnabled(song.id)) return lyrics
        if (record.lyricsHash != EnhanceKeys.lyricsHash(lyrics)) return lyrics
        if (record.audioKey != EnhanceKeys.audioKey(song)) return lyrics
        // The fingerprint is checked when one has been measured for this song; before the first enhancement there is none.
        val known = store.currentFingerprint(song.id)
        if (known != null && record.audioFingerprint.isNotEmpty() && known != record.audioFingerprint) return lyrics
        val installed = models.versionOnPhone(EnhanceModel.ALIGNER)
        // The PC's words stay, whatever model the phone has: they weren't made by it.
        if (installed != null && installed != record.modelVersion && !record.modelVersion.startsWith(PC_VERSION)) return lyrics
        return store.apply(lyrics, record)
    }

    // ------------------------------------------------------------------ public operations

    /**
     * Generates word timings for [song]'s current lyrics. The source lyrics are read from the phone (or fetched from the
     * listener's lyric sources when none is saved), never modified; the result is an overlay keyed by their exact hash.
     */
    suspend fun syncLyrics(song: Song, options: EnhanceOptions = EnhanceOptions(), report: (Float) -> Unit = {}): AlignmentRecord = withContext(heavy) {
        val lyrics = c.lyrics.enhancementSource(song) ?: throw EnhanceNoLyrics()
        val nonGap = lyrics.lines.filter { !it.isGap && it.text.isNotBlank() }
        if (nonGap.isEmpty()) throw EnhanceNoLyrics()
        val language = dominantLanguage(nonGap) ?: throw EnhanceUnsupportedLanguage()
        val lyricsHash = EnhanceKeys.lyricsHash(lyrics)
        val audioKey = EnhanceKeys.audioKey(song)
        val settingsKey = EnhanceKeys.settingsKey(options.useVocals, language.name)
        if (!options.force) store.alignment(song.id)?.takeIf {
            val known = store.currentFingerprint(song.id)
            it.lyricsHash == lyricsHash && it.audioKey == audioKey && current(it.modelVersion, EnhanceModel.ALIGNER) &&
                it.settingsKey == settingsKey && (known == null || it.audioFingerprint.isEmpty() || it.audioFingerprint == known)
        }?.let { return@withContext it }
        // The PC's engine when it's there; otherwise missing models are told before the song is fetched or decoded.
        val onPc = pcAligns()
        if (onPc) pcRun = true else { runtimeDir(); alignerDir() }
        val cancel = cancellation(song.id, EnhanceKind.LYRICS)
        val scratch = File(c.app.cacheDir, "enhance_align_${safe(song.id)}.part")
        val alignScratch = File(c.app.cacheDir, "enhance_align_${safe(song.id)}.pcm")
        try {
            val uri = ensureAudio(song)
            val fingerprint = fingerprintOf(uri)
            if (fingerprint.isNotEmpty()) store.putCurrentFingerprint(song.id, fingerprint)
            val useVocals = options.useVocals && store.hasVocals(song.id)
            setStage(if (useVocals) "preparing the vocals" else "decoding the song")
            if (useVocals) AudioScratch.fromStem(store.vocals, song.id, 16_000, 1, alignScratch) { cancel.get() }
            else if (!adoptPrefetched(song.id, stereo44 = false, source = uri.toString(), target = alignScratch)) {
                AudioScratch.decode(uri, 16_000, 1, alignScratch, c) { cancel.get() }
            }
            if (cancel.get()) throw CancellationException("cancelled")
            val audio = AudioScratch.readMono16k(alignScratch)
            if (audio.isEmpty()) throw EnhanceNoAudio()
            // Japanese is sung as its readings: with the dictionary on the phone the aligner is given わだち for 轍,
            // which is what the voice actually says. The display keeps the kanji; the units keep their offsets.
            val ruby = if (language == AlignLanguage.JAPANESE && c.romanizer.furiganaReady) {
                runCatching { c.romanizer.furigana(lyrics.lines) }.getOrNull()
            } else null
            val record = withContext(heavy) {
                if (onPc) alignOnPc(lyrics, lyricsHash, audio, language, audioKey, fingerprint, useVocals, settingsKey, song, cancel, report, ruby)
                else alignLyrics(lyrics, lyricsHash, audio, language, audioKey, fingerprint, useVocals, settingsKey, song, cancel, report, ruby)
            }
            store.putAlignment(record)
            c.lyrics.overlayChanged()
            Log.i("PrismEnhance", "aligned ${song.id}: ${record.lines.sumOf { it.words.size }} words, score ${"%.2f".format(record.quality.score)}, reliable ${record.quality.reliable}")
            record
        } finally {
            alignScratch.delete()
            scratch.delete()
        }
    }

    /**
     * Separates [song]'s voice from its backing (HTDemucs, one 7.8 s piece at a time). The vocal stem and the
     * instrumental (the sum of drums, bass and other) are stored separately. The original audio is only read.
     */
    suspend fun separateVocals(song: Song, options: EnhanceOptions = EnhanceOptions(), report: (Float) -> Unit = {}): SeparationRecord = withContext(heavy) {
        if (!options.force) store.separation(song.id)?.takeIf {
            val known = store.currentFingerprint(song.id)
            store.hasVocals(song.id) && it.audioKey == EnhanceKeys.audioKey(song) && current(it.modelVersion, EnhanceModel.SEPARATOR) &&
                (known == null || it.audioFingerprint.isEmpty() || it.audioFingerprint == known)
        }?.let { return@withContext it }
        separateInternal(song, wantInstrumental = false, report)
    }

    /** The local instrumental on its own. It runs the separator when the song's stems aren't there yet; it never replaces
     *  an external instrumental, and it never changes which one Sing plays. */
    suspend fun makeInstrumental(song: Song, options: EnhanceOptions = EnhanceOptions(), report: (Float) -> Unit = {}): SeparationRecord = withContext(heavy) {
        if (!options.force) store.generatedInstrumental(song.id)?.takeIf {
            val known = store.currentFingerprint(song.id)
            store.hasGeneratedInstrumental(song.id) && it.audioKey == EnhanceKeys.audioKey(song) && current(it.modelVersion, EnhanceModel.SEPARATOR) &&
                (known == null || it.audioFingerprint.isEmpty() || it.audioFingerprint == known)
        }?.let { return@withContext it }
        separateInternal(song, wantInstrumental = true, report)
    }

    private suspend fun separateInternal(song: Song, wantInstrumental: Boolean, report: (Float) -> Unit = {}): SeparationRecord {
        val cancel = cancellation(song.id, if (wantInstrumental) EnhanceKind.INSTRUMENTAL else EnhanceKind.VOCALS)
        val src44 = File(c.app.cacheDir, "enhance_sep_${safe(song.id)}.src.pcm")
        val vTmp = File(c.app.cacheDir, "enhance_sep_${safe(song.id)}.voc.pcm")
        val iTmp = File(c.app.cacheDir, "enhance_sep_${safe(song.id)}.inst.pcm")
        // The PC's engine when it's there; otherwise both models are told missing before anything is decoded (the
        // engine is started by the slots themselves).
        val onPc = pcSeparates()
        if (onPc) pcRun = true else { separatorDir(); runtimeDir() }
        // Stopping the job must stop the decode too, so the gate is kept here where the finally can reach it.
        val gate = DecodeGate()
        return try {
            val uri = ensureAudio(song)
            val fingerprint = fingerprintOf(uri)
            if (fingerprint.isNotEmpty()) {
                // The recording changed (a new download, another master): the old stems would be out of step with it.
                val old = store.separation(song.id)?.audioFingerprint.orEmpty()
                if (old.isNotEmpty() && old != fingerprint) store.deleteGeneratedAudio(song.id)
                store.putCurrentFingerprint(song.id, fingerprint)
            }
            val songRate = probeRate(uri)
            // Decoding a whole song is a stretch of the job with nothing to count yet: said as its own small step, so the
            // bar leaves zero while it happens.
            report(0.02f)
            val expected = if (song.durationSec > 0) song.durationSec.toLong() * HtDemucs.RATE else 0L
            if (onPc) return separateOnPc(song, uri, fingerprint, songRate, src44, vTmp, iTmp, cancel, report)
            // The song is decoded on its own thread while the separator works: the first piece waits for its own bytes
            // rather than for the whole song. A prefetched decode is already whole, so it needs no gate.
            if (adoptPrefetched(song.id, stereo44 = true, source = uri.toString(), target = src44)) {
                gate.publish(src44.length() / 4)
                gate.done = true
            } else if (expected > 0) {
                startDecode(uri, src44, gate, cancel)
            } else {
                // No length to run ahead of: decode it whole, as before.
                gate.publish(AudioScratch.decode(uri, HtDemucs.RATE, 2, src44, c) { cancel.get() })
                gate.done = true
            }
            val total44 = if (expected > 0) expected else gate.frames
            if (total44 <= 0) throw EnhanceNoAudio()
            checkMemory()
            report(0.05f)
            val inferStart = android.os.SystemClock.elapsedRealtime()
            setStage("separating on the phone")
            val demucs = acquireSeparator()
            val vResample = Resampler(2, HtDemucs.RATE, songRate)
            val iResample = Resampler(2, HtDemucs.RATE, songRate)
            // Time spent turning the model's pieces into the stems (resampling to the song's rate and writing them), so
            // the logged rate says what the inference itself costs.
            var stemsNs = 0L
            java.io.BufferedOutputStream(java.io.FileOutputStream(vTmp), 1 shl 16).use { vOut ->
                java.io.BufferedOutputStream(java.io.FileOutputStream(iTmp), 1 shl 16).use { iOut ->
                    demucs.separate(src44, total44, { cancel.get() }, { f ->
                        report(0.05f + f * 0.9f)
                        // Between pieces, as Sing does: out of sight with nothing playing, the run waits rather
                        // than burning the cores of an idle phone (BackgroundBudget).
                        com.prism.music.playback.BackgroundBudget.pace { !cancel.get() }
                    }, waitFor = { need -> gate.await(need, cancel) }) { vocals, instrumental ->
                        val t = System.nanoTime()
                        writeSamples(vResample.push(vocals), 2, vOut)
                        writeSamples(iResample.push(instrumental), 2, iOut)
                        stemsNs += System.nanoTime() - t
                    }
                    val t = System.nanoTime()
                    writeSamples(vResample.finish(), 2, vOut)
                    writeSamples(iResample.finish(), 2, iOut)
                    stemsNs += System.nanoTime() - t
                }
            }
            // The decode's own count once it's finished: the piece loop may have run on the declared length.
            val real44 = gate.frames.takeIf { it > 0 } ?: total44
            val songFrames = if (songRate == HtDemucs.RATE) real44 else (real44.toDouble() * songRate / HtDemucs.RATE).roundToLong()
            AudioScratch.fit(vTmp, songFrames, 2)
            AudioScratch.fit(iTmp, songFrames, 2)
            store.vocals.delete(song.id); store.generated.delete(song.id)
            if (!vTmp.renameTo(store.vocals.pcm(song.id))) { vTmp.copyTo(store.vocals.pcm(song.id), overwrite = true); vTmp.delete() }
            if (!iTmp.renameTo(store.generated.pcm(song.id))) { iTmp.copyTo(store.generated.pcm(song.id), overwrite = true); iTmp.delete() }
            store.vocals.writeMeta(song.id, com.prism.music.playback.sing.StemStore.Meta(songRate, songFrames, complete = true, method = "HTDEMUCS"))
            store.generated.writeMeta(song.id, com.prism.music.playback.sing.StemStore.Meta(songRate, songFrames, complete = true, method = "HTDEMUCS"))
            val record = SeparationRecord(
                songId = song.id, audioKey = EnhanceKeys.audioKey(song), audioFingerprint = fingerprint,
                modelVersion = EnhanceModel.SEPARATOR.version, createdAt = System.currentTimeMillis(),
                rate = songRate, frames = songFrames, vocalsFrames = songFrames, instrumentalFrames = songFrames,
            )
            store.putSeparation(record)
            store.putGeneratedInstrumental(record)
            // Kept to the listener's room, and what's still to play, to generate or to align is never taken: an
            // instrumental Sing is playing or the queue is about to use must survive the trim (0 = no limit).
            val room = c.settings.current.enhanceAudioMb.toLong() * 1_048_576L
            store.trim(room, keepForTrim(song.id))
            report(1f)
            val inferMs = android.os.SystemClock.elapsedRealtime() - inferStart
            val stemsMs = stemsNs / 1_000_000
            val audioSec = total44 / HtDemucs.RATE.toDouble()
            Log.i(
                "PrismEnhance",
                "separated ${song.id}: ${"%.1f".format(audioSec)} s of audio in $inferMs ms " +
                    "(${"%.2f".format(audioSec / (inferMs / 1000.0))}× realtime, ${demucs.threads} threads, " +
                    "stem resample+write $stemsMs ms), (${songRate} Hz, ${songFrames} frames)",
            )
            record
        } finally {
            gate.abandoned = true
            src44.delete(); vTmp.delete(); iTmp.delete()
            File(c.app.cacheDir, "enhance_src_${safe(song.id)}.part").delete()
        }
    }

    /**
     * The separation done by the PC's engine (BS-PolarFormer on its GPU): the song goes up whole at 44.1 kHz, its two
     * stems come back and are kept exactly as the phone's own would be (at the song's rate, for Sing and the aligner).
     * The caller's finally removes the scratch files.
     */
    private suspend fun separateOnPc(
        song: Song,
        uri: Uri,
        fingerprint: String,
        songRate: Int,
        src44: File,
        vTmp: File,
        iTmp: File,
        cancel: AtomicBoolean,
        report: (Float) -> Unit,
    ): SeparationRecord {
        val engine = pc()?.engine ?: throw IOException(tr(R.string.enhance_failed))
        val started = android.os.SystemClock.elapsedRealtime()
        val frames44 = if (adoptPrefetched(song.id, stereo44 = true, source = uri.toString(), target = src44)) src44.length() / 4
        else {
            setStage("decoding the song")
            AudioScratch.decode(uri, HtDemucs.RATE, 2, src44, c) { cancel.get() }
        }
        if (cancel.get()) throw CancellationException("cancelled")
        if (frames44 <= 0) throw EnhanceNoAudio()
        report(0.05f)
        val vResample = Resampler(2, HtDemucs.RATE, songRate)
        val iResample = Resampler(2, HtDemucs.RATE, songRate)
        java.io.BufferedOutputStream(java.io.FileOutputStream(vTmp), 1 shl 16).use { vOut ->
            java.io.BufferedOutputStream(java.io.FileOutputStream(iTmp), 1 shl 16).use { iOut ->
                pc()!!.separate(src44, HtDemucs.RATE, 2, jobTitle(song), { cancel.get() }, { f -> report(0.05f + f * 0.9f) }, ::setStage) { stem, _, pcm ->
                    // The link's reader thread: each piece in order, vocals whole first.
                    val floats = FloatArray(pcm.remaining() / 2) { pcm.short / 32768f }
                    if (stem == com.prism.music.bridge.BridgeProtocol.STEM_VOCALS) writeSamples(vResample.push(floats), 2, vOut)
                    else writeSamples(iResample.push(floats), 2, iOut)
                }
                writeSamples(vResample.finish(), 2, vOut)
                writeSamples(iResample.finish(), 2, iOut)
            }
        }
        setStage("saving the stems")
        val songFrames = if (songRate == HtDemucs.RATE) frames44 else (frames44.toDouble() * songRate / HtDemucs.RATE).roundToLong()
        AudioScratch.fit(vTmp, songFrames, 2)
        AudioScratch.fit(iTmp, songFrames, 2)
        store.vocals.delete(song.id); store.generated.delete(song.id)
        if (!vTmp.renameTo(store.vocals.pcm(song.id))) { vTmp.copyTo(store.vocals.pcm(song.id), overwrite = true); vTmp.delete() }
        if (!iTmp.renameTo(store.generated.pcm(song.id))) { iTmp.copyTo(store.generated.pcm(song.id), overwrite = true); iTmp.delete() }
        store.vocals.writeMeta(song.id, com.prism.music.playback.sing.StemStore.Meta(songRate, songFrames, complete = true, method = PC_METHOD))
        store.generated.writeMeta(song.id, com.prism.music.playback.sing.StemStore.Meta(songRate, songFrames, complete = true, method = PC_METHOD))
        val record = SeparationRecord(
            songId = song.id, audioKey = EnhanceKeys.audioKey(song), audioFingerprint = fingerprint,
            modelVersion = PC_VERSION + engine.separator, createdAt = System.currentTimeMillis(),
            rate = songRate, frames = songFrames, vocalsFrames = songFrames, instrumentalFrames = songFrames, method = PC_METHOD,
        )
        store.putSeparation(record)
        store.putGeneratedInstrumental(record)
        val room = c.settings.current.enhanceAudioMb.toLong() * 1_048_576L
        store.trim(room, keepForTrim(song.id))
        report(1f)
        val ms = android.os.SystemClock.elapsedRealtime() - started
        Log.i("PrismEnhance", "separated ${song.id} on the PC (${engine.separator}, ${engine.detail}): ${"%.1f".format(frames44 / HtDemucs.RATE.toDouble())} s of audio in $ms ms, decode and transfer included")
        return record
    }

    /**
     * The words timed by the PC's engine (Qwen3-ForcedAligner at full precision on its GPU). The whole song is one
     * piece when it fits the model's five minutes: that placed lines better than pieces did. Its two repairs follow
     * ([AlignRepair]): characters left with another line are brought back, and with line-timed lyrics each line starts
     * at its own time. The rest is the phone's own: the quality check, the overlay, the record.
     */
    private suspend fun alignOnPc(
        lyrics: Lyrics,
        lyricsHash: String,
        audio: FloatArray,
        language: AlignLanguage,
        audioKey: String,
        fingerprint: String,
        usedVocals: Boolean,
        settingsKey: String,
        song: Song,
        cancel: AtomicBoolean,
        report: (Float) -> Unit,
        ruby: List<List<com.prism.music.data.lyrics.RubySpan>>?,
    ): AlignmentRecord {
        val pc = pc() ?: throw IOException(tr(R.string.enhance_failed))
        val engine = pc.engine ?: throw IOException(tr(R.string.enhance_failed))
        val durationMs = if (song.durationSec > 0) song.durationSec * 1000L else audio.size.toLong() * 1000 / 16_000
        val source = CreditLines.strip(lyrics.lines)
        val whole = durationMs <= PC_WHOLE_SONG_MS
        val plans = ChunkPlanner.plans(source, durationMs, language, if (whole) PC_WHOLE_SONG_MS else ChunkPlanner.MAX_CHUNK_MS, ruby, maxUnits = PC_MAX_UNITS)
        if (plans.isEmpty()) throw EnhanceNoLyrics()
        // A character at a time in Japanese and Chinese (what was measured, and what lets a long kana run follow the
        // voice). A unit with nothing to say (nothing left once cleaned) can't be timed: the phone's own aligner skips
        // them too.
        val sent = plans.map { p -> p to LyricsUnits.perCharacter(p.units, language).filter { it.spoken.isNotBlank() } }
            .filter { it.second.isNotEmpty() }
        val pieces = sent.map { (p, units) -> com.prism.music.bridge.BridgeProtocol.JobPiece(p.fromMs, p.toMs, units.map { it.spoken }) }
        val started = android.os.SystemClock.elapsedRealtime()
        // With readings (kanji given what the dictionary says they're read as), the kanji as written go too: a reading
        // that isn't what's sung leaves the model guessing, and line by line the version it was surer of is kept.
        val readings = sent.any { (_, units) -> units.any { it.spoken != it.clean } }
        val answer = pc.align(audio, pieces, jobTitle(song), { cancel.get() }, { f -> report(0.05f + f * (if (readings) 0.6f else 0.9f)) }, ::setStage)
        val written = if (!readings || answer.none { it.certainty != null }) null else runCatching {
            pc.align(audio, sent.map { (p, units) -> com.prism.music.bridge.BridgeProtocol.JobPiece(p.fromMs, p.toMs, units.map { it.clean }) },
                jobTitle(song), { cancel.get() }, { f -> report(0.65f + f * 0.3f) }) { setStage("$it, with the kanji as written") }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()

        /** The units with one answer's times, and its certainty per unit (a PC that doesn't say: every unit is sure). */
        fun timed(answer: List<com.prism.music.bridge.BridgeProtocol.AlignedPiece>): Pair<List<AlignedUnit>, FloatArray> {
            val units = ArrayList<AlignedUnit>()
            val certainty = ArrayList<Float>()
            for ((k, pair) in sent.withIndex()) {
                val piece = answer[k]
                for ((i, u) in pair.second.withIndex()) {
                    units += AlignedUnit(u.clean, u.start, u.end, u.group, piece.starts[i], max(piece.starts[i], piece.ends[i]), u.line)
                    certainty += piece.certainty?.getOrNull(i) ?: 1f
                }
            }
            return units to certainty.toFloatArray()
        }
        val (byReading, readingCertainty) = timed(answer)
        val (units, certainty) = written?.let { w ->
            val (asWritten, writtenCertainty) = timed(w)
            AlignRepair.pickByLine(byReading, readingCertainty, asWritten, writtenCertainty)
        } ?: (byReading to readingCertainty)
        val averageConfidence = when {
            units.isEmpty() -> 0f
            answer.any { it.certainty != null } -> certainty.average().toFloat()
            // A PC that doesn't say per unit: its pieces' own figures.
            else -> (answer.indices.sumOf { answer[it].confidence.toDouble() * sent[it].second.size } / units.size).toFloat()
        }
        val voiced = AlignRepair.voiced(audio)
        val loud = AlignRepair.voiced(audio, AlignRepair.ONSET_DB)
        // Lines brought back together, onto their own times, untangled where the model piled words up or guessed, then
        // every word given its length (AlignRepair, each found on a real song).
        val anchored = AlignRepair.anchor(AlignRepair.regroup(units, voiced), source)
        val repaired = AlignRepair.fill(AlignRepair.untangle(anchored, certainty, voiced), voiced, loud)
        val quality = AlignmentQualityCheck.evaluate(repaired, audio, averageConfidence, minConfidence = PC_MIN_CONFIDENCE)
        Log.i(
            "PrismEnhance",
            "aligned ${song.id} on the PC (${engine.aligner}, ${engine.detail}): ${units.size} units in ${pieces.size} piece(s), " +
                "${android.os.SystemClock.elapsedRealtime() - started} ms with the transfer, score ${"%.2f".format(quality.score)}, " +
                "confidence ${"%.2f".format(averageConfidence)}, reliable ${quality.reliable}${if (quality.reasons.isEmpty()) "" else " ${quality.reasons}"}",
        )
        report(1f)
        return AlignmentRecord(
            songId = song.id, lyricsHash = lyricsHash, audioKey = audioKey, audioFingerprint = fingerprint,
            modelVersion = PC_VERSION + engine.aligner, settingsKey = settingsKey, createdAt = System.currentTimeMillis(),
            language = language.name, usedVocals = usedVocals, quality = quality, lines = overlayLines(lyrics.lines, repaired, quality),
        )
    }

    /**
     * Copies a listener's instrumental into Prism's own 16-bit PCM (at the song's rate) and keeps the original file
     * exactly as it is. It is tracked as EXTERNAL, separately from the one the separator makes.
     */
    suspend fun addExternalInstrumental(song: Song, uri: Uri, name: String): ExternalInstrumentalRecord = withContext(heavy) {
        val cancel = cancellation(song.id, EnhanceKind.EXTERNAL)
        val tmp = File(c.app.cacheDir, "enhance_ext_${safe(song.id)}.part.pcm")
        try {
            val songUri = ensureAudio(song)
            val rate = probeRate(songUri)
            val frames = AudioScratch.decode(uri, rate, 2, tmp, c) { cancel.get() }
            if (frames <= 0) throw EnhanceNoAudio()
            // The song's own length is the right length for the copy; a shorter picked file is padded, a longer one cut.
            val want = if (song.durationSec > 0) song.durationSec.toLong() * rate else frames
            AudioScratch.fit(tmp, want, 2)
            store.external.delete(song.id)
            if (!tmp.renameTo(store.external.pcm(song.id))) { tmp.copyTo(store.external.pcm(song.id), overwrite = true); tmp.delete() }
            store.external.writeMeta(song.id, com.prism.music.playback.sing.StemStore.Meta(rate, want, complete = true, method = "EXTERNAL"))
            val record = ExternalInstrumentalRecord(
                songId = song.id, name = name, sourceKey = uri.toString(),
                sourceFingerprint = runCatching { uri.path?.let { File(it) }?.let(EnhanceKeys::fingerprint) }.getOrNull().orEmpty(),
                importedAt = System.currentTimeMillis(), rate = rate, frames = want,
            )
            store.putExternalInstrumental(record)
            record
        } finally {
            tmp.delete()
            File(c.app.cacheDir, "enhance_src_${safe(song.id)}.part").delete()
        }
    }

    // ------------------------------------------------------------------ the aligner

    private fun alignLyrics(
        lyrics: Lyrics,
        lyricsHash: String,
        audio: FloatArray,
        language: AlignLanguage,
        audioKey: String,
        fingerprint: String,
        usedVocals: Boolean,
        settingsKey: String,
        song: Song,
        cancel: AtomicBoolean,
        report: (Float) -> Unit = {},
        ruby: List<List<com.prism.music.data.lyrics.RubySpan>>? = null,
    ): AlignmentRecord {
        val durationMs = if (song.durationSec > 0) song.durationSec * 1000L else audio.size.toLong() * 1000 / 16_000
        // A file's credit lines ("词：…", "Lyrics by …") aren't sung: left in, the aligner is asked to find them in the
        // intro and their unplaceable words drag the whole result's score down. They stay in the lyrics; only the
        // aligner's input is cleaned.
        val source = CreditLines.strip(lyrics.lines)
        val credits = CreditLines.count(lyrics.lines)
        if (credits > 0) Log.i("PrismEnhance", "aligned ${song.id}: left out $credits credit line(s)")
        if (ruby != null) Log.i("PrismEnhance", "aligned ${song.id}: ${ruby.count { it.isNotEmpty() }} lines timed as read")
        val plans = ChunkPlanner.plans(source, durationMs, language, ruby = ruby)
        if (plans.isEmpty()) throw EnhanceNoLyrics()
        // Told missing before the session is built (its own factory checks too).
        runtimeDir(); alignerDir()
        checkMemory()
        setStage("timing on the phone")
        val aligner = acquireAligner()
        // Fine pieces first: on a doubtful song they placed words better than the default plan at every step (see
        // ChunkPlanner.fineSize), and a pass costs the same whatever the size, so starting here is not the expensive
        // choice — repeating it over a ladder was.
        val fine = ChunkPlanner.fineSize(durationMs, plans.size)
        val finePlans = if (fine < ChunkPlanner.MAX_CHUNK_MS) {
            ChunkPlanner.plans(source, durationMs, language, fine, ruby)
        } else plans
        var allAligned = alignPass(finePlans, audio, durationMs, aligner, cancel, report, 0.05f, 0.6f)
        var quality = AlignmentQualityCheck.evaluate(allAligned.units, audio, allAligned.confidence)
        logPass(song, "${fine} ms", finePlans.size, allAligned, quality)
        // The whole song's lines in bigger pieces is the one other thing worth trying: a piece that holds a verse gives
        // the model the context the fine ones lack, so it can still win where the words themselves are the problem. It
        // runs only when the fine pass isn't trusted, and the better of the two is what's kept.
        if (!quality.reliable && finePlans.size > plans.size) {
            val pass = alignPass(plans, audio, durationMs, aligner, cancel, report, 0.6f, 0.95f)
            val q = AlignmentQualityCheck.evaluate(pass.units, audio, pass.confidence)
            logPass(song, "default", plans.size, pass, q)
            if (q.score > quality.score) { allAligned = pass; quality = q }
        }
        val lines = overlayLines(lyrics.lines, allAligned.units, quality)
        return AlignmentRecord(
            songId = song.id, lyricsHash = lyricsHash, audioKey = audioKey, audioFingerprint = fingerprint,
            modelVersion = EnhanceModel.ALIGNER.version, settingsKey = settingsKey, createdAt = System.currentTimeMillis(),
            language = language.name, usedVocals = usedVocals, quality = quality, lines = lines,
        )
    }

    /** One pass over [plans]: the units it placed and their weighted confidence. [from]..[to] is its share of the bar. */
    private fun alignPass(
        plans: List<ChunkPlanner.Plan>,
        audio: FloatArray,
        durationMs: Long,
        aligner: QwenAligner,
        cancel: AtomicBoolean,
        report: (Float) -> Unit,
        from: Float,
        to: Float,
    ): Pass {
        val units = ArrayList<AlignedUnit>()
        var confidenceSum = 0f
        var weight = 0
        report(from)
        for ((i, plan) in plans.withIndex()) {
            if (cancel.get()) throw CancellationException("cancelled")
            if (plan.units.isEmpty()) continue
            report(from + (to - from) * i / plans.size)
            val start = plan.fromMs.coerceIn(0, durationMs)
            val end = plan.toMs.coerceIn(start, durationMs)
            val fromSample = (start * 16).toInt().coerceIn(0, audio.size)
            val toSample = (end * 16).toInt().coerceIn(fromSample, audio.size)
            val slice = if (toSample > fromSample) audio.copyOfRange(fromSample, toSample) else FloatArray(0)
            val result = aligner.alignChunk(slice, plan.units, start)
            units += result.units
            confidenceSum += result.confidence * result.units.size
            weight += result.units.size
            report(from + (to - from) * (i + 1f) / plans.size)
            com.prism.music.playback.BackgroundBudget.pace { !cancel.get() }
        }
        return Pass(units, if (weight > 0) confidenceSum / weight else 0f)
    }

    private class Pass(val units: List<AlignedUnit>, val confidence: Float)

    /** One line per pass: what the model did at this piece size, so a doubtful song can be compared pass by pass. */
    private fun logPass(song: Song, label: String, pieces: Int, pass: Pass, quality: AlignmentQuality) {
        val empty = pass.units.filter { it.endMs <= it.startMs }
        Log.i(
            "PrismEnhance",
            "aligned ${song.id} ($label, $pieces pieces): score ${"%.2f".format(quality.score)}, " +
                "confidence ${"%.2f".format(pass.confidence)}, zero-length ${empty.size}/${pass.units.size}, " +
                "reliable ${quality.reliable}${if (quality.reasons.isEmpty()) "" else " ${quality.reasons}"}",
        )
        // The words with no time are what a doubtful result is made of: their text and line say whether it's the model,
        // the lyric version, or how the text was split into words.
        if (empty.isNotEmpty()) Log.i(
            "PrismEnhance",
            "aligned ${song.id} ($label): no time for " +
                empty.take(12).joinToString(" ") { "${it.clean}[line ${it.line}@${it.startMs}]" },
        )
    }

    /** The generated lines, preserving every original line's text and (when it has one) its own stamps. */
    private fun overlayLines(source: List<LyricLine>, aligned: List<AlignedUnit>, quality: AlignmentQuality): List<AlignedLine> {
        val byLine = aligned.groupBy { it.line }
        val out = ArrayList<AlignedLine>(source.size)
        var previousEnd = 0L
        for ((i, line) in source.withIndex()) {
            val units = byLine[i].orEmpty()
            if (line.isGap || units.isEmpty()) {
                if (line.isGap) {
                    val start = if (line.timeMs >= 0) line.timeMs else previousEnd
                    val end = if (line.endMs > start) line.endMs else start
                    out += AlignedLine(i, line.text, start, end, isGap = true)
                    previousEnd = max(previousEnd, end)
                } else out += AlignedLine(i, line.text, line.timeMs, line.endMs)
                continue
            }
            val words = LyricsUnits.buildWords(units, line.text)
            if (words.isEmpty()) { out += AlignedLine(i, line.text, line.timeMs, line.endMs); continue }
            val start = if (line.timeMs >= 0) line.timeMs else words.first().startMs
            val end = if (line.endMs > line.timeMs) line.endMs else words.last().endMs
            out += AlignedLine(i, line.text, start, max(start + 1, end), words = words)
            previousEnd = max(previousEnd, end)
        }
        // A plain-text set has no stamps at all; the generated gaps keep the display's order sensible.
        if (source.all { it.timeMs < 0 }) {
            for (j in out.indices) {
                val l = out[j]
                if (!l.isGap || l.endMs > l.timeMs) continue
                val next = out.drop(j + 1).firstOrNull { !it.isGap && it.timeMs >= 0 }?.timeMs
                val start = out.take(j).lastOrNull { !it.isGap && it.endMs >= 0 }?.endMs ?: 0L
                out[j] = l.copy(timeMs = start, endMs = (next ?: start + 1_000).coerceAtLeast(start + 1))
            }
        }
        return out
    }

    // ------------------------------------------------------------------ queue and recovery

    fun enqueue(songs: Collection<Song>, kinds: Set<EnhanceKind>, force: Boolean = true) {
        if (songs.isEmpty() || kinds.isEmpty()) return
        _tasks.update { current -> EnhanceTasks.add(current, songs, kinds, force) }
        // The flags of a song queued again belong to the newer job.
        for (song in songs) for (kind in kinds) cancelled.remove(song.id + "|" + kind)
        saveJobs()
        startWorker()
    }

    /** Stops one job where it is; the others in the queue are not touched. */
    fun cancel(task: EnhanceTask) {
        cancelled[task.song.id + "|" + task.kind]?.set(true)
        _tasks.update { EnhanceTasks.cancelTask(it, task.id) }
        saveJobs()
    }

    fun cancel(songId: String, kind: EnhanceKind) {
        cancelled[songId + "|" + kind]?.set(true)
        _tasks.update { EnhanceTasks.cancel(it, songId, kind) }
        saveJobs()
    }

    fun cancelAll() {
        cancelled.values.forEach { it.set(true) }
        _tasks.update(EnhanceTasks::cancelAll)
        saveJobs()
        // Nothing's left to hold, or to wait for.
        _paused.value = false
        pcWait?.cancel()
        _waitingForPc.value = false
        pcRun = false
    }

    /** The jobs a restart cut short: shown, never run on their own. */
    fun resumeInterrupted() {
        _tasks.update(EnhanceTasks::resumed)
        _tasks.value.forEach { cancelled.remove(it.song.id + "|" + it.kind) }
        saveJobs()
        startWorker()
    }

    fun discardInterrupted() {
        _tasks.update(EnhanceTasks::discardInterrupted)
        saveJobs()
    }

    fun clearFinished() {
        _tasks.update(EnhanceTasks::clearFinished)
        saveJobs()
    }

    private fun startWorker() {
        // The queue runs under its own foreground service: a batch outlives the screen, and Android neither closes a
        // process with one over its background CPU line nor freezes it (EnhanceService).
        EnhanceService.start(c.app)
        wake.trySend(Unit)
    }

    private suspend fun drainQueue() {
        while (true) {
            // Paused: the job running finishes, nothing new starts (resume wakes the worker again).
            if (_paused.value || _waitingForPc.value) break
            val next = _tasks.value.firstOrNull { it.state == "queued" } ?: break
            // A run that has been on the PC waits for it when it's gone between two jobs, rather than carrying on
            // with the phone's own engines (minutes a song) or failing every job that has none.
            if (pcRun && !pcCovers(setOf(next.kind))) { waitForPc(); break }
            runTask(next)
        }
        if (_tasks.value.none { it.state == "queued" || it.state == "running" }) pcRun = false
        unloadEnginesWhenIdle()
    }

    private val _paused = MutableStateFlow(false)

    /** A job lost the PC mid-way: the queue waits for it to come back (its engine offered again over the cable). */
    private val _waitingForPc = MutableStateFlow(false)
    val waitingForPc: StateFlow<Boolean> = _waitingForPc
    private var pcWait: kotlinx.coroutines.Job? = null

    /** This run of the queue has had jobs done on the PC (until the queue empties or is cancelled). */
    @Volatile private var pcRun = false

    private fun waitForPc() {
        if (_waitingForPc.value) return
        _waitingForPc.value = true
        pcWait?.cancel()
        pcWait = io.launch {
            c.pcBridge.link.engine.first { it?.ready == true }
            Log.i("PrismEnhance", "the PC's engine is back: the queue carries on")
            _waitingForPc.value = false
            if (!_paused.value && _tasks.value.any { it.state == "queued" }) startWorker()
        }
    }

    /** The queue is paused: what's queued waits (the job running when it was paused finished). */
    val paused: StateFlow<Boolean> = _paused

    /** Holds the queue after the job running now: nothing new starts until [resume]. */
    fun pause() {
        _paused.value = true
    }

    fun resume() {
        if (!_paused.value) return
        _paused.value = false
        if (_tasks.value.any { it.state == "queued" }) startWorker()
    }

    private suspend fun runTask(task: EnhanceTask) {
        val key = task.song.id + "|" + task.kind
        // Every job runs at normal priority: its inference threads inherit it, and the budget still caps the cores.
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        setState(task, "running", 0f, null)
        setStage("")
        // The next song's audio is decoded while this one is thinking, on its own thread: decoding is MediaCodec and
        // I/O, and waiting for it after the inference would be a second of the phone doing one thing at a time.
        prefetchNext(task)
        val cancel = AtomicBoolean(false)
        cancelled[key] = cancel
        // One place records how far the job is: the queue is the sheet's and the notification's one source of truth.
        val report: (Float) -> Unit = { f -> setProgress(task, f) }
        val options = EnhanceOptions(force = task.force)
        var cancelledRun = false
        try {
            when (task.kind) {
                // The setting decides whether the words are timed against the isolated vocals (when they're there).
                EnhanceKind.LYRICS -> syncLyrics(task.song, options.copy(useVocals = c.settings.current.enhanceAlignWithVocals), report)
                EnhanceKind.VOCALS -> separateVocals(task.song, options, report)
                EnhanceKind.INSTRUMENTAL -> makeInstrumental(task.song, options, report)
                EnhanceKind.EXTERNAL -> Unit
            }
            if (cancel.get()) throw CancellationException("cancelled")
            setState(task, "done", 1f, null)
        } catch (e: CancellationException) {
            cancelledRun = true
            setState(task, "cancelled", 0f, null)
        } catch (e: SeparationCancelled) {
            // The separator's own way of stopping mid-song: the listener's Cancel, not a failure.
            cancelledRun = true
            setState(task, "cancelled", 0f, null)
        } catch (e: com.prism.music.bridge.PcEnhance.PcGone) {
            // The PC went away mid-job (the cable out, the bridge closed): not a failure. The job goes back to the
            // front of the queue and the queue waits for the PC (rather than trying the rest on the phone), carrying
            // on by itself once the PC's engine is back.
            Log.i("PrismEnhance", "${task.kind} for ${task.song.id}: the PC went away ($e); waiting for it")
            setState(task, "queued", 0f, null)
            waitForPc()
        } catch (e: Throwable) {
            cancelledRun = true
            Log.w("PrismEnhance", "${task.kind} for ${task.song.id} failed: $e")
            val why = if (e is OutOfMemoryError) tr(R.string.enhance_not_enough_memory) else e.message ?: tr(R.string.enhance_failed)
            setState(task, "failed", 0f, why)
        } finally {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            setStage("")
            // A run that stopped early or ran out of memory leaves a session that may not be sound: the next job builds
            // a fresh one rather than carrying on with it (the model itself isn't loaded again for a plain failure).
            if (cancelledRun) dropEngine(task.kind)
            cancelled.remove(key)
            saveJobs()
        }
    }

    private fun setState(task: EnhanceTask, state: String, progress: Float, message: String?) {
        _tasks.update { EnhanceTasks.withState(it, task.id, state, progress, message) }
    }

    /** How far the job is, for the sheet's bar and the queue's line; the state stays whatever it is. */
    private fun setProgress(task: EnhanceTask, progress: Float) {
        _tasks.update { EnhanceTasks.withProgress(it, task.id, progress) }
    }

    private fun stateOf(s: String) = when (s) {
        "running" -> EnhanceState.RUNNING
        "done" -> EnhanceState.DONE
        "failed" -> EnhanceState.FAILED
        "cancelled" -> EnhanceState.CANCELLED
        "interrupted" -> EnhanceState.INTERRUPTED
        else -> EnhanceState.QUEUED
    }

    fun views(): List<EnhanceTaskView> = _tasks.value.map { EnhanceTaskView(it, stateOf(it.state), it.progress, it.message) }

    private fun loadJobs() {
        val loaded = EnhanceTasks.interrupted(
            runCatching { json.decodeFromString<List<EnhanceTask>>(jobsFile.readText()) }.getOrDefault(emptyList())
        )
        // A job the listener queued while the file was being read is newer than the file: keep it.
        _tasks.update { current -> EnhanceTasks.merge(loaded, current) }
        saveJobs()
    }

    /**
     * Keeps the queue's file in step with the queue, coalesced and off the calling thread: enqueueing a whole library
     * and a job finishing both ask for a save, and neither should write a multi-megabyte file on the UI thread. Only
     * one write runs at a time, so the file is never half of two.
     */
    private fun saveJobs() {
        if (!jobsDirty.compareAndSet(false, true)) return
        io.launch {
            while (jobsDirty.compareAndSet(true, false)) {
                val text = runCatching { json.encodeToString(ListSerializer, _tasks.value) }.getOrNull() ?: continue
                runCatching {
                    jobsFile.parentFile?.mkdirs()
                    val tmp = File(jobsFile.parentFile, jobsFile.name + ".tmp")
                    tmp.writeText(text)
                    if (!tmp.renameTo(jobsFile)) { jobsFile.delete(); tmp.copyTo(jobsFile, overwrite = true); tmp.delete() }
                }
            }
        }
    }

    // ------------------------------------------------------------------ engines

    /**
     * One song's audio, decoded ahead of the job that will need it: the next one in the queue. Decoding is MediaCodec
     * and reading the file, which can go on while the current piece is inferring; the job that needs it then starts at
     * its model instead of after a decode. Only audio already on the phone is fetched, so nothing downloads on a guess.
     */
    private class Prefetched(val songId: String, val stereo44: Boolean, @Volatile var source: String, val file: File) {
        @Volatile var ready = false
        @Volatile var frames = 0L
        fun drop() { runCatching { file.delete() } }
    }

    private val prefetchThread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "PrismEnhancePrefetch").apply { isDaemon = true }
    }
    @Volatile private var prefetched: Prefetched? = null
    private val prefetching = java.util.concurrent.atomic.AtomicBoolean(false)

    private val decodeThread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "PrismEnhanceDecode").apply { isDaemon = true }
    }

    /** Decodes [uri] into [target] on its own thread, publishing its progress to [gate] as it goes. */
    private fun startDecode(uri: Uri, target: File, gate: DecodeGate, cancel: AtomicBoolean) {
        decodeThread.execute {
            val started = android.os.SystemClock.elapsedRealtime()
            try {
                val frames = AudioScratch.decode(uri, HtDemucs.RATE, 2, target, c, { cancel.get() || gate.abandoned }) { f -> gate.publish(f) }
                gate.publish(frames)
                val ms = android.os.SystemClock.elapsedRealtime() - started
                Log.i("PrismEnhance", "decoded ${target.name}: $frames frames in $ms ms (${"%.1f".format(frames / HtDemucs.RATE.toDouble() / (ms / 1000.0))}× realtime)")
            } catch (e: Throwable) {
                gate.error = e
            } finally {
                gate.done = true
            }
        }
    }

    /**
     * Whether a job will decode its song: a separation always does; word timings don't when they'll be timed against
     * vocals that are there by then (separated already, or by a job before it in the queue).
     */
    private fun decodes(task: EnhanceTask, queue: List<EnhanceTask>): Boolean {
        if (task.kind != EnhanceKind.LYRICS) return true
        if (!c.settings.current.enhanceAlignWithVocals) return true
        if (store.hasVocals(task.song.id)) return false
        val before = queue.takeWhile { it.id != task.id }
        return before.none { it.song.id == task.song.id && it.kind == EnhanceKind.VOCALS && (it.state == "queued" || it.state == "running") }
    }

    private fun prefetchNext(current: EnhanceTask) {
        // The next job that will decode its song (in a batch for the PC: the next song's separation, not this song's
        // word timings, which use the vocals coming back).
        val queue = _tasks.value
        val next = queue.firstOrNull { it.state == "queued" && it.song.id != current.song.id && decodes(it, queue) } ?: return
        val stereo = next.kind != EnhanceKind.LYRICS
        val existing = prefetched
        if (existing != null && existing.songId == next.song.id && existing.stereo44 == stereo) return
        existing?.drop()
        val scratch = File(c.app.cacheDir, "enhance_src_${safe(next.song.id)}.part")
        val onPhone = runCatching { c.audioOnPhone(next.song.id, next.song.id, scratch) }.getOrNull()
        // Not on the phone yet: fetched first, as the job itself would (it's queued, so it's wanted; not a guess).
        if (onPhone == null && (next.song.isLocal || !c.network.online.value)) return
        val item = Prefetched(
            next.song.id, stereo, onPhone?.toString().orEmpty(),
            File(c.app.cacheDir, "enhance_pre_${safe(next.song.id)}_${if (stereo) "st" else "mono"}.pcm"),
        )
        prefetched = item
        if (!prefetching.compareAndSet(false, true)) return
        prefetchThread.execute {
            try {
                val source = onPhone ?: run {
                    c.warmUp(next.song.id, whole = true, cellular = c.settings.current.singOnCellular)
                    c.audioOnPhone(next.song.id, next.song.id, scratch)
                } ?: run { item.drop(); prefetched = null; return@execute }
                if (prefetched !== item) { item.drop(); return@execute }
                item.source = source.toString()
                val frames = if (stereo) {
                    AudioScratch.decode(source, HtDemucs.RATE, 2, item.file, c) { prefetched !== item }
                } else {
                    AudioScratch.decode(source, 16_000, 1, item.file, c) { prefetched !== item }
                }
                if (prefetched !== item) { item.drop(); return@execute }
                item.frames = frames
                item.ready = true
            } catch (e: Throwable) {
                item.drop()
            } finally {
                prefetching.set(false)
            }
        }
    }

    /**
     * Takes the prefetched decode for this song, if it's the one waiting and it came from the same source file: the
     * caller then skips its own decode. [stereo44] picks the 44.1 kHz stereo piece (separation) or 16 kHz mono (words).
     */
    private fun adoptPrefetched(songId: String, stereo44: Boolean, source: String, target: File): Boolean {
        val item = prefetched ?: return false
        if (!item.ready || item.frames <= 0 || item.songId != songId || item.stereo44 != stereo44 || item.source != source) return false
        prefetched = null
        return runCatching {
            if (!item.file.renameTo(target)) { item.file.copyTo(target, overwrite = true); item.drop() }
            true
        }.getOrDefault(false)
    }

    /**
     * The aligner's session, built only when one isn't already here. Two sessions at once is about 1.8 GB; when the
     * phone is short of room the one this job doesn't need is let go first, rather than failing with no memory.
     */
    private fun acquireAligner(): QwenAligner {
        if (!aligners.cached() && separators.cached() && freeMemory() in 1..SEPARATOR_HEADROOM) separators.drop()
        return aligners.get()
    }

    private fun acquireSeparator(): HtDemucs {
        if (!separators.cached() && aligners.cached() && freeMemory() in 1..ALIGNER_HEADROOM) aligners.drop()
        return separators.get()
    }

    /** A job that stopped early may have left its session unsound: the next one builds a fresh one. */
    private fun dropEngine(kind: EnhanceKind) {
        when (kind) {
            EnhanceKind.LYRICS -> aligners.drop()
            EnhanceKind.VOCALS, EnhanceKind.INSTRUMENTAL -> separators.drop()
            EnhanceKind.EXTERNAL -> Unit
        }
    }

    /**
     * The queue is empty: the sessions go after a moment, so a phone left alone isn't holding a gigabyte of model. Every
     * job runs on this one heavy thread, so nothing can start between the check and the drop.
     */
    private fun unloadEnginesWhenIdle() {
        prefetched?.drop()
        prefetched = null
        scope.launch {
            kotlinx.coroutines.delay(ENGINE_IDLE_MS)
            if (_tasks.value.none { it.state == "queued" || it.state == "running" }) {
                aligners.drop()
                separators.drop()
            }
        }
    }

    private fun freeMemory(): Long {
        val am = c.app.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return Long.MAX_VALUE
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem
    }

    /** What a trim must never take: the song just made, what's playing, and what the queue is about to work on. */
    private fun keepForTrim(songId: String): Set<String> = buildSet {
        add(songId)
        c.player.currentSong.value?.id?.let { add(it) }
        _tasks.value.forEach { if (it.state == "queued" || it.state == "running") add(it.song.id) }
    }

    // ------------------------------------------------------------------ audio helpers

    private fun cancellation(songId: String, kind: EnhanceKind): AtomicBoolean =
        cancelled.getOrPut(songId + "|" + kind) { AtomicBoolean(false) }

    private fun ensureAudio(song: Song): Uri {
        val scratch = File(c.app.cacheDir, "enhance_src_${safe(song.id)}.part")
        var uri = c.audioOnPhone(song.id, song.id, scratch)
        if (uri == null && !song.isLocal) {
            setStage("downloading the song")
            c.warmUp(song.id, whole = true, cellular = c.settings.current.singOnCellular)
            uri = c.audioOnPhone(song.id, song.id, scratch)
        }
        if (uri == null) { scratch.delete(); throw EnhanceNoAudio() }
        return uri
    }

    private fun fingerprintOf(uri: Uri): String {
        if (uri.scheme != "file") return ""
        return uri.path?.let { EnhanceKeys.fingerprint(File(it)) }.orEmpty()
    }

    private fun probeRate(uri: Uri): Int = com.prism.music.playback.sing.PcmDecoder(c.app, uri).use { it.sampleRate }

    private fun checkMemory() {
        val am = c.app.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        // The separator's graph is ~1 GB while it runs. Below this the phone would kill Prism or the engine; fail with a
        // message the listener can act on (close some apps / restart) rather than an OutOfMemoryError.
        if (info.availMem in 1..MIN_FREE_BYTES) throw IOException(tr(R.string.enhance_not_enough_memory))
    }

    private fun writeSamples(samples: FloatArray, channels: Int, out: java.io.OutputStream) {
        if (samples.isEmpty()) return
        val bytes = ByteArray(16 * 1024)
        var i = 0
        val need = if (channels == 2) 4 else 2
        while (i < samples.size) {
            var n = 0
            while (i + 1 < samples.size && n + need <= bytes.size) {
                val l = samples[i]; val r = samples[i + 1]; i += 2
                val v = if (channels == 1) (l + r) * 0.5f else l
                val s = (v.coerceIn(-1f, 1f) * 32767f).toInt()
                bytes[n++] = s.toByte(); bytes[n++] = (s shr 8).toByte()
                if (channels == 2) { val q = (r.coerceIn(-1f, 1f) * 32767f).toInt(); bytes[n++] = q.toByte(); bytes[n++] = (q shr 8).toByte() }
            }
            out.write(bytes, 0, n)
        }
    }

    private fun dominantLanguage(lines: List<LyricLine>): AlignLanguage? {
        val counts = LinkedHashMap<AlignLanguage, Int>()
        for (l in lines) AlignLanguage.of(l.text)?.let { counts[it] = (counts[it] ?: 0) + l.text.length }
        return counts.maxByOrNull { it.value }?.key
    }

    /** The song as the PC's window names it. */
    private fun jobTitle(song: Song) = if (song.artists.isEmpty()) song.title else "${song.title} — ${song.artistText}"

    private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private companion object {
        /** A record made by the PC's engine: its model version starts with this (then the PC's own version name). */
        const val PC_VERSION = PC_MODEL_PREFIX
        const val PC_METHOD = "PC"
        /** Up to this long the song is aligned in one piece on the PC (the model's limit is five minutes). */
        const val PC_WHOLE_SONG_MS = 290_000L
        /** A piece on the PC holds the whole song's units (the PC takes up to 8000 a job). */
        const val PC_MAX_UNITS = 4000
        /**
         * The PC's model at full precision spreads its timestamp probabilities wider than the phone's 4-bit one: a song
         * it timed well (median 65 ms off Apple Music's line times) averaged 0.28 as one piece, and 0.40–0.44 in the
         * phone's piece sizes, against the phone's 0.55 bar. Measured on one song so far.
         */
        const val PC_MIN_CONFIDENCE = 0.2f
        const val MIN_FREE_BYTES = 900L * 1_048_576L
        /** Room the aligner's session needs on top of what's in use (its Q4 model is ~1.05 GB). */
        const val ALIGNER_HEADROOM = 1_700L * 1_048_576L
        /** Room the separator's session needs on top of what's in use (~166 MB of weights, ~700 MB while it runs). */
        const val SEPARATOR_HEADROOM = 1_000L * 1_048_576L
        /** An empty queue keeps the sessions this long: a pause within a batch costs nothing, an idle phone holds nothing. */
        const val ENGINE_IDLE_MS = 300_000L
        val ListSerializer = kotlinx.serialization.builtins.ListSerializer(EnhanceTask.serializer())
    }
}
