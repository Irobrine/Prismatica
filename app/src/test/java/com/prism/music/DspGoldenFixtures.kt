package com.prism.music

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import com.prism.music.bridge.BridgeEffectsProcessor
import com.prism.music.data.prefs.EqSettings
import com.prism.music.playback.EdgeSilenceProcessor
import com.prism.music.playback.EqFilter
import com.prism.music.playback.EqProfile
import com.prism.music.playback.NormalizerProcessor
import com.prism.music.playback.ParametricEqProcessor
import com.prism.music.playback.SpatialAudioProcessor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Golden fixtures for the PC's C# port of the phone's audio processors (docs/pc-library-sync.md, "Render streams"):
 * deterministic stereo 16-bit inputs, what the phone's processors make of them, and a manifest with every parameter and
 * when it changes. They live in `pc-bridge/tests/fixtures/dsp/` (see its README.md).
 *
 * Every run generates them twice (they must come out byte for byte the same) and compares them with the files on disk,
 * so they never drift from the processors: a change to a processor fails here until the fixtures are written again
 * with `PRISM_WRITE_DSP_FIXTURES=1` (environment variable or `-DPRISM_WRITE_DSP_FIXTURES=1`), or with an empty file
 * named `WRITE` in the fixtures folder (removed after writing).
 */
class DspGoldenFixtures {

    // ------------------------------------------------------------------ Entry point

    @Test
    fun fixturesMatchTheProcessors() {
        val first = generate()
        val second = generate()
        assertEquals("the same files both times", first.keys, second.keys)
        for ((name, bytes) in first) assertArrayEquals("$name is deterministic", bytes, second.getValue(name))
        val total = first.values.sumOf { it.size.toLong() }
        if (total > 25L * 1024 * 1024) fail("fixtures are ${total / 1024} KB, over the 25 MB budget")

        val dir = fixtureDir()
        val flagFile = File(dir, "WRITE")
        val write = System.getenv(WRITE_FLAG) == "1" || System.getProperty(WRITE_FLAG) == "1" || flagFile.exists()
        if (write) {
            dir.mkdirs()
            dir.listFiles()?.filter { it.isFile && (it.name.endsWith(".pcm") || it.name == MANIFEST) && it.name !in first }
                ?.forEach { it.delete() }
            for ((name, bytes) in first) File(dir, name).writeBytes(bytes)
            flagFile.delete()
            println("DspGoldenFixtures: wrote ${first.size} files (${total / 1024} KB) to $dir")
            return
        }
        val problems = ArrayList<String>()
        for ((name, bytes) in first) {
            val f = File(dir, name)
            when {
                !f.exists() -> problems += "$name is missing"
                !f.readBytes().contentEquals(bytes) -> problems += "$name differs from what the processors make now"
            }
        }
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(".pcm") && it.name !in first }?.forEach {
            problems += "${it.name} is on disk but no case makes it"
        }
        if (problems.isNotEmpty()) {
            fail("DSP golden fixtures in $dir are out of date (regenerate with $WRITE_FLAG=1):\n  " + problems.joinToString("\n  "))
        }
    }

    // ------------------------------------------------------------------ Where they go

    /** `pc-bridge/tests/fixtures/dsp` under the repository root (the app module's tests run in `app/`). */
    private fun fixtureDir(): File {
        var d: File? = File("").absoluteFile
        while (d != null) {
            if (File(d, "settings.gradle.kts").exists() && File(d, "pc-bridge").isDirectory) return File(d, "pc-bridge/tests/fixtures/dsp")
            d = d.parentFile
        }
        error("repository root not found from ${File("").absolutePath}")
    }

    // ------------------------------------------------------------------ Signals

    /** An input: stereo 16-bit interleaved, at [rate]. */
    private class Signal(val name: String, val rate: Int, val pcm: ShortArray, val description: String) {
        val frames get() = pcm.size / 2
        val file get() = "${name}_${rateTag(rate)}.in.pcm"
    }

    private fun quantize(x: Double): Short = (x * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()

    private fun stereo(rate: Int, seconds: Double, f: (t: Double, i: Int) -> Pair<Double, Double>): ShortArray {
        val n = (seconds * rate).roundToInt()
        val out = ShortArray(n * 2)
        for (i in 0 until n) {
            val (l, r) = f(i.toDouble() / rate, i)
            out[2 * i] = quantize(l); out[2 * i + 1] = quantize(r)
        }
        return out
    }

    /** xorshift64* from a fixed seed, as uniform doubles in [-1, 1): the same on every JVM. */
    private class Noise(seed: Long) {
        private var s = seed
        fun next(): Double {
            s = s xor (s ushr 12); s = s xor (s shl 25); s = s xor (s ushr 27)
            val v = (s * 0x2545F4914F6CDD1DL) ushr 11
            return v.toDouble() / (1L shl 53) * 2.0 - 1.0
        }
    }

    private val signalCache = HashMap<String, Signal>()

    private fun signal(name: String, rate: Int): Signal = signalCache.getOrPut("$name@$rate") { makeSignal(name, rate) }

    private fun makeSignal(name: String, rate: Int): Signal = when (name) {
        "sweep" -> {
            val t1 = 2.0; val f0 = 20.0; val f1 = 20_000.0; val k = ln(f1 / f0)
            Signal(name, rate, stereo(rate, t1) { t, _ ->
                val x = 0.5 * sin(2 * PI * f0 * t1 / k * (exp(t / t1 * k) - 1)); x to x
            }, "2 s exponential sine sweep 20 Hz to 20 kHz, amplitude 0.5, L = R (mono-ish)")
        }
        "noise" -> {
            val n = Noise(0x5052495353L + rate)
            Signal(name, rate, stereo(rate, 2.0) { _, _ -> 0.3 * n.next() to 0.3 * n.next() },
                "2 s white noise, uniform amplitude 0.3, independent channels (wide); xorshift64* seed 0x5052495353 + rate")
        }
        "pair" -> Signal(name, rate, stereo(rate, 2.0) { t, _ ->
            (0.45 * sin(2 * PI * 220 * t) + 0.15 * sin(2 * PI * 3300 * t)) to
                (0.4 * sin(2 * PI * 330 * t + 0.5) + 0.2 * sin(2 * PI * 5100 * t))
        }, "2 s stereo-different pair: L = 0.45 sin 220 Hz + 0.15 sin 3.3 kHz, R = 0.4 sin(330 Hz + 0.5) + 0.2 sin 5.1 kHz")
        "hot" -> Signal(name, rate, stereo(rate, 2.0) { t, _ ->
            0.97 * (0.7 * sin(2 * PI * 60 * t) + 0.3 * sin(2 * PI * 2500 * t)) to
                0.97 * (0.6 * sin(2 * PI * 90 * t) + 0.4 * sin(2 * PI * 1700 * t))
        }, "2 s near-full-scale: L = 0.97 (0.7 sin 60 Hz + 0.3 sin 2.5 kHz), R = 0.97 (0.6 sin 90 Hz + 0.4 sin 1.7 kHz)")
        "edges", "edges_hiss" -> {
            val hiss = name == "edges_hiss"
            val n = Noise(0x45444745L + rate)
            // 0.4 s silence, 0.5 s tone, 0.3 s pause, 0.5 s tone, 0.3 s silence = 2.0 s.
            Signal(name, rate, stereo(rate, 2.0) { t, _ ->
                val sound = (t >= 0.4 && t < 0.9) || (t >= 1.2 && t < 1.7)
                if (sound) 0.3 * sin(2 * PI * 440 * t + 1.0) to 0.3 * sin(2 * PI * 550 * t + 1.0)
                else if (hiss) 0.0015 * n.next() to 0.0015 * n.next()
                else 0.0 to 0.0
            }, "2 s: 0.4 s silence, 0.5 s tone (L 440 Hz, R 550 Hz, 0.3, phase 1.0), 0.3 s pause, 0.5 s tone, 0.3 s silence" +
                if (hiss) "; the silent parts are uniform noise of amplitude 0.0015 (below the 0.002 silence threshold)" else "")
        }
        "edges_two" -> Signal(name, rate, stereo(rate, 2.0) { t, _ ->
            // Song 0 (0..1 s): 0.2 s silence, 0.6 s tone, 0.2 s silence. Song 1 (1..2 s): 0.25 s silence, 0.5 s tone, 0.25 s silence.
            val sound = (t >= 0.2 && t < 0.8) || (t >= 1.25 && t < 1.75)
            if (sound) 0.3 * sin(2 * PI * 440 * t + 1.0) to 0.3 * sin(2 * PI * 550 * t + 1.0) else 0.0 to 0.0
        }, "two 1 s songs back to back: song 0 = 0.2 s silence, 0.6 s tone, 0.2 s silence; song 1 = 0.25 s silence, 0.5 s tone, 0.25 s silence")
        "sing_vocals" -> Signal(name, rate, stereo(rate, 2.0) { t, _ ->
            val ph = 2 * PI * 523.25 * t + 0.3 * sin(2 * PI * 5 * t)
            0.25 * sin(ph) to 0.22 * sin(ph + 0.1)
        }, "2 s vocal stem stand-in: 523.25 Hz with 5 Hz vibrato, L 0.25, R 0.22 (phase +0.1)")
        "sing_music" -> {
            val sw = signal("sweep", rate).pcm
            val v = signal("sing_vocals", rate).pcm
            Signal(name, rate, ShortArray(sw.size) { (0.35 * sw[it] + v[it]).roundToInt().coerceIn(-32768, 32767).toShort() },
                "2 s music = round(0.35 × sweep + sing_vocals) per 16-bit sample (the vocals are part of the music)")
        }
        else -> error(name)
    }

    // ------------------------------------------------------------------ Running a processor as Media3 does

    /** Something done before the buffer that starts at input frame [frame] is queued (frame 0: after the first flush). */
    private class Event(val frame: Int, val json: Map<String, Any?>, val action: () -> Unit)

    private class Result(val out: ShortArray, val perBuffer: List<Int>, val eosFrames: Int)

    /**
     * configure → flush([meta]) → queueInput of [bufferFrames]-frame buffers, each one's output taken after it (as
     * Media3's AudioProcessingPipeline does) → queueEndOfStream and the rest of the output → reset.
     */
    private fun run(p: AudioProcessor, input: Signal, bufferFrames: Int, meta: AudioProcessor.StreamMetadata, events: List<Event>,
                    beforeReset: () -> Unit = {}): Result {
        p.configure(AudioProcessor.AudioFormat(input.rate, 2, C.ENCODING_PCM_16BIT))
        p.flush(meta)
        val out = ShortCollector()
        val per = ArrayList<Int>()
        val evs = events.sortedBy { it.frame }
        evs.forEach { require(it.frame % bufferFrames == 0 && it.frame < input.frames) { "event at ${it.frame} isn't a buffer start" } }
        var ei = 0
        var f = 0
        while (f < input.frames) {
            while (ei < evs.size && evs[ei].frame == f) evs[ei++].action()
            val n = minOf(bufferFrames, input.frames - f)
            val b = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
            for (i in 2 * f until 2 * (f + n)) b.putShort(input.pcm[i])
            b.flip()
            p.queueInput(b)
            check(!b.hasRemaining()) { "${p.javaClass.simpleName} left input unconsumed" }
            per += out.drain(p) / 2
            f += n
        }
        p.queueEndOfStream()
        var eos = 0
        var guard = 0
        while (!p.isEnded && guard++ < 1000) eos += out.drain(p) / 2
        eos += out.drain(p) / 2
        beforeReset()
        p.reset()
        return Result(out.toArray(), per, eos)
    }

    private class ShortCollector {
        private var a = ShortArray(1 shl 16)
        private var n = 0
        /** Takes [p]'s pending output; the samples taken. */
        fun drain(p: AudioProcessor): Int {
            val o = p.output.order(ByteOrder.nativeOrder())
            var k = 0
            while (o.remaining() >= 2) {
                if (n == a.size) a = a.copyOf(a.size * 2)
                a[n++] = o.short; k++
            }
            return k
        }
        fun toArray() = a.copyOf(n)
    }

    private fun defaultMeta() = AudioProcessor.StreamMetadata.Builder().build()

    // ------------------------------------------------------------------ Cases

    private class Case(
        val name: String,
        val processor: String,
        val harness: String,
        val rate: Int,
        val bufferFrames: Int,
        val inputs: Map<String, Signal>,
        val setup: Map<String, Any?>,
        val flush: Map<String, Any?>,
        val events: List<Map<String, Any?>>,
        val result: Result,
        val extra: Map<String, Any?>,
        val notes: String,
    )

    private val cases = ArrayList<Case>()

    private fun add(
        name: String, processor: String, input: Signal, bufferFrames: Int, setup: Map<String, Any?>, events: List<Event>,
        result: Result, notes: String, flush: Map<String, Any?> = mapOf("default" to true), extra: Map<String, Any?> = emptyMap(),
        harness: String = "real processor", inputs: Map<String, Signal> = mapOf("input" to input),
    ) {
        cases += Case(name, processor, harness, input.rate, bufferFrames, inputs, setup, flush, events.map { mapOf("frame" to it.frame) + it.json },
            result, extra, notes)
    }

    private fun generate(): Map<String, ByteArray> {
        cases.clear()
        normalizerCases()
        spatialCases()
        parametricEqCases()
        bridgeEffectsCases()
        sonicCases()
        edgeSilenceCases()
        singCases()
        return files()
    }

    // ---- NormalizerProcessor

    private fun withVolumes(block: () -> Unit) {
        try { block() } finally {
            NormalizerProcessor.appVolume = 1f; NormalizerProcessor.fadeVolume = 1f; NormalizerProcessor.sleepVolume = 1f
        }
    }

    /** A normalizer event: what it is (for the manifest) and what it does to the processor. */
    private class NormEvent(val frame: Int, val json: Map<String, Any?>, val action: (NormalizerProcessor) -> Unit)

    private fun normalizer(name: String, input: Signal, buffer: Int, initialDb: Float?, events: List<NormEvent>, notes: String,
                           volumes: Triple<Float, Float, Float> = Triple(1f, 1f, 1f)) = withVolumes {
        val p = NormalizerProcessor()
        NormalizerProcessor.appVolume = volumes.first
        NormalizerProcessor.fadeVolume = volumes.second
        NormalizerProcessor.sleepVolume = volumes.third
        if (initialDb != null) p.setGainDb(initialDb, 0.1f)
        val evs = events.map { e -> Event(e.frame, e.json) { e.action(p) } }
        val r = run(p, input, buffer, defaultMeta(), evs)
        add(name, "NormalizerProcessor", input, buffer, linkedMapOf(
            "setGainDb" to initialDb?.let {
                linkedMapOf("db" to it, "glideSec" to 0.1f, "note" to "asked before the first flush: the flush takes it and the gain is there at once")
            },
            "appVolume" to volumes.first, "fadeVolume" to volumes.second, "sleepVolume" to volumes.third,
            "songGainDb" to null,
        ), evs, r,
            "Single-precision float throughout. x = short/32768f; gain and vol glide once per frame (before the frame's first " +
                "sample): gain += (target − gain)·(1 − exp(−1/(glideSec × rate))), vol += (volTarget − vol)·(1 − exp(−1/(0.03 × rate))); " +
                "x·gain·vol; limiter env per sample, shared by both channels: env = |x| if |x| > env else env + (|x| − env)·" +
                "(1 − exp(−1/(0.15 × rate))); y = x·(0.89/env) when env > 0.89; clamp ±0.99; out = round(y × 32767) (round half up). $notes")
    }

    private fun gainEvent(frame: Int, db: Float, glide: Float) = NormEvent(frame,
        linkedMapOf("action" to "setGainDb", "db" to db, "glideSec" to glide, "effectiveGlideSec" to glide.coerceAtLeast(0.01f))) {
        it.setGainDb(db, glide)
    }

    private fun volumeEvent(frame: Int, which: String, v: Float) = NormEvent(frame, linkedMapOf("action" to which, "value" to v)) {
        when (which) {
            "appVolume" -> NormalizerProcessor.appVolume = v
            "fadeVolume" -> NormalizerProcessor.fadeVolume = v
            "sleepVolume" -> NormalizerProcessor.sleepVolume = v
        }
    }

    private fun normalizerCases() {
        normalizer("normalizer_gain_minus6_sweep_44k1", signal("sweep", 44_100), 1024, -6f, emptyList(),
            "Constant -6 dB from the first sample (the flush snaps the gain to the target).")
        normalizer("normalizer_gain_plus6_limiter_hot_48k", signal("hot", 48_000), 4096, 6f,
            listOf(NormEvent(49_152, linkedMapOf("action" to "flush", "streamMetadata" to "default")) { it.flush(defaultMeta()) }),
            "+6 dB on near-full-scale content: the limiter is engaged throughout; a flush (seek) at frame 49152 resets the " +
                "envelope to 0 and snaps the gain to its target.")
        normalizer("normalizer_glide_noise_48k", signal("noise", 48_000), 1024, 3f,
            listOf(gainEvent(24_576, -9f, 1.5f), gainEvent(73_728, 2f, 0.001f)),
            "Starts at +3 dB; at frame 24576 asked for -9 dB over 1.5 s (one-pole glide, time constant glideSec); at 73728 " +
                "asked for +2 dB with glideSec 0.001, clamped to 0.01. The processor takes an ask only at the start of queueInput, " +
                "so a change asked for mid-buffer lands on the next buffer's first frame; the glide itself runs across buffers.")
        normalizer("normalizer_back_to_unity_sweep_48k", signal("sweep", 48_000), 1024, -3f,
            listOf(gainEvent(16_384, 0f, 0.1f)),
            "-3 dB, then at frame 16384 back to 0 dB over 0.1 s. A buffer passes straight through untouched (bit-exact copy, " +
                "gain and vol set to exactly 1) when, at its start, target == 1, volTarget == 1, |gain − 1| < 1e-4, " +
                "|vol − 1| < 1e-4 and env < 0.89. Here it never does: in float32 the glide stalls once (1 − gain)·glide is " +
                "under half an ulp (at 48 kHz, 0.1 s: gain 0.99985695, 1.43e-4 short), so every later buffer is processed. " +
                "The port must reproduce the stall (single-precision arithmetic, same operation order).")
        normalizer("normalizer_volumes_pair_44k1", signal("pair", 44_100), 1024, null,
            listOf(volumeEvent(30_720, "fadeVolume", 0.25f), volumeEvent(61_440, "sleepVolume", NormalizerProcessor.volumeFor(0.8f))),
            "No song gain (target 1). appVolume 0.5 from the start (vol starts at 1 and glides to 0.5 with a 30 ms time constant: " +
                "a flush doesn't snap vol), fadeVolume 0.25 at frame 30720, sleepVolume volumeFor(0.8) = 0.64 at 61440. " +
                "The volume target is appVolume × fadeVolume × sleepVolume (float products in that order), read at the start of each queueInput.",
            volumes = Triple(0.5f, 1f, 1f))
    }

    // ---- SpatialAudioProcessor

    private fun spatial(name: String, input: Signal, buffer: Int, amount: Float, events: List<Pair<Int, Any>>, notes: String) {
        val p = SpatialAudioProcessor()
        p.configure(true, amount)
        val evs = events.map { (frame, what) ->
            when (what) {
                is Float -> Event(frame, linkedMapOf("action" to "configure", "enabled" to true, "amount" to what)) { p.configure(true, what) }
                else -> Event(frame, mapOf("action" to "flush")) { p.flush(defaultMeta()) }
            }
        }
        val r = run(p, input, buffer, defaultMeta(), evs)
        add(name, "SpatialAudioProcessor", input, buffer, linkedMapOf("enabled" to true, "amount" to amount), evs, r,
            "wet starts at 0 on a new processor and glides to the amount per frame (time constant 50 ms), so even a constant " +
                "amount fades in over the first ~150 ms. $notes")
    }

    private fun spatialCases() {
        spatial("spatial_amount1_sweep_48k", signal("sweep", 48_000), 4096, 1f, emptyList(), "Mono-ish input at full amount.")
        spatial("spatial_amount1_noise_44k1", signal("noise", 44_100), 4096, 1f, emptyList(), "Wide input at full amount.")
        spatial("spatial_amount05_pair_48k", signal("pair", 48_000), 1024, 0.5f, listOf(49_152 to "flush"),
            "Half amount; a flush at frame 49152 clears the delay lines, filters and reverb but keeps wet.")
        spatial("spatial_amount1_hot_44k1", signal("hot", 44_100), 4096, 1f, emptyList(),
            "Near-full-scale: the soft clip above 0.9 (0.9 + over / (1 + 10 over)) and the 16-bit clamp.")
        spatial("spatial_on_then_off_pair_44k1", signal("pair", 44_100), 1024, 1f, listOf(45_056 to 0f),
            "Amount 1, then 0 at frame 45056: wet glides out; once a buffer starts with target 0 and wet < 1e-4 the buffer " +
                "passes straight through (bit-exact) and wet is set to 0. Amount 0 from the start is a plain copy (not a case).")
    }

    // ---- ParametricEqProcessor

    private val profileA = EqProfile("golden A", -6.0, listOf(
        EqFilter(EqFilter.Type.PEAK, 105.0, 4.5, 0.7),
        EqFilter(EqFilter.Type.LOW_SHELF, 80.0, 6.0, 0.707),
        EqFilter(EqFilter.Type.HIGH_SHELF, 9000.0, -4.0, 0.9),
        EqFilter(EqFilter.Type.PEAK, 3100.0, -3.2, 2.5),
        EqFilter(EqFilter.Type.LOW_PASS, 18000.0, 0.0, 0.707),
        EqFilter(EqFilter.Type.HIGH_PASS, 25.0, 0.0, 0.5),
        // At or past 0.49 × the rate a band is left out: dropped at 44.1 kHz (21609 Hz), kept at 48 kHz (23520 Hz).
        EqFilter(EqFilter.Type.PEAK, 22000.0, 3.0, 1.0),
    ))
    private val profileB = EqProfile("golden B", -2.0, listOf(
        EqFilter(EqFilter.Type.PEAK, 1000.0, 6.0, 1.41),
        EqFilter(EqFilter.Type.HIGH_SHELF, 5000.0, 3.0, 0.707),
    ))

    private fun profileJson(p: EqProfile?): Any? = p?.let {
        linkedMapOf("name" to it.name, "preampDb" to it.preampDb, "filters" to it.filters.map { f ->
            linkedMapOf("type" to f.type.name, "hz" to f.hz, "gainDb" to f.gainDb, "q" to f.q)
        })
    }

    private fun peq(name: String, input: Signal, buffer: Int, profile: EqProfile?, strength: Float,
                    events: List<Triple<Int, EqProfile?, Float>>, notes: String) {
        val p = ParametricEqProcessor()
        p.configure(profile, strength)
        val evs = events.map { (frame, prof, s) ->
            Event(frame, linkedMapOf("action" to "configure", "profile" to profileJson(prof), "strength" to s)) { p.configure(prof, s) }
        }
        val r = run(p, input, buffer, defaultMeta(), evs)
        add(name, "ParametricEqProcessor", input, buffer, linkedMapOf("profile" to profileJson(profile), "strength" to strength), evs, r,
            "Double precision, transposed direct form II, filters in the profile's order after the preamp (10^(preampDb × strength / 20)); " +
                "gains scaled by strength, LOW_PASS/HIGH_PASS unscaled (dropped at strength 0), bands at hz >= 0.49 × rate dropped. " +
                "The first buffer after a flush crossfades from 'no EQ' to the profile over 20 ms (round(rate × 0.02) frames, " +
                "linear: y = new × (1 − k/len) + old × k/len with k counting down from len). $notes")
    }

    private fun parametricEqCases() {
        peq("peq_A_s1_sweep_48k", signal("sweep", 48_000), 4096, profileA, 1f, emptyList(), "All five filter types; the 22 kHz peak is kept at 48 kHz.")
        peq("peq_A_s1_noise_44k1", signal("noise", 44_100), 4096, profileA, 1f, emptyList(), "The 22 kHz peak is dropped at 44.1 kHz.")
        peq("peq_A_s05_pair_48k", signal("pair", 48_000), 1024, profileA, 0.5f, emptyList(), "Strength 0.5.")
        peq("peq_A_s05_sweep_44k1", signal("sweep", 44_100), 1024, profileA, 0.5f, emptyList(), "Strength 0.5.")
        peq("peq_B_s1_hot_48k", signal("hot", 48_000), 4096, profileB, 1f, emptyList(), "Boost on near-full-scale input: the 16-bit clamp.")
        peq("peq_change_noise_48k", signal("noise", 48_000), 1024, profileA, 1f,
            listOf(Triple(49_152, profileB, 1f), Triple(73_728, null, 1f)),
            "At frame 49152 profile B: a new chain with fresh state crossfades in over 20 ms against the old chain (its state " +
                "carried on). At 73728 no profile: crossfade to an empty chain (gain 1), then straight copy once the fade ends " +
                "at a buffer start.")
    }

    // ---- BridgeEffectsProcessor

    private val bands1 = listOf(3f, 2f, 0f, -1f, -2f, 0f, 1f, 2f, 3f, 4f)

    private fun eqJson(s: EqSettings) = linkedMapOf(
        "enabled" to s.enabled, "bands" to s.bands, "bassBoost" to s.bassBoost, "loudnessGainMb" to s.loudnessGainMb, "preampDb" to s.preampDb,
    )

    private fun bridgeFx(name: String, input: Signal, buffer: Int, start: EqSettings, events: List<Pair<Int, EqSettings>>, notes: String) {
        var now = start
        val p = BridgeEffectsProcessor({ true }, { now })
        val evs = events.map { (frame, s) -> Event(frame, linkedMapOf("action" to "settings") + eqJson(s)) { now = s } }
        val r = run(p, input, buffer, defaultMeta(), evs)
        add(name, "BridgeEffectsProcessor", input, buffer, linkedMapOf("routing" to true) + eqJson(start), evs, r,
            "Bands: peaking filters at 31, 62, 125, 250, 500, 1k, 2k, 4k, 8k, 16k Hz, Q 1.41, only the non-zero ones, in band " +
                "order; then bass boost as a low shelf at 100 Hz, Q 0.7, bassBoost/1000 × 12 dB. Gain 10^((preampDb + " +
                "max(loudnessGainMb, 0)/100) / 20) before the filters. Limiter per frame on the max |y| of the channels: above " +
                "0.891, 10:1; attack at once, release exp(−1/(0.06 × rate)). Output scaled by 32768 (not 32767), rounded, clamped. $notes")
    }

    private fun bridgeEffectsCases() {
        val s1 = EqSettings(enabled = true, bands = bands1, preampDb = -3f)
        bridgeFx("bfx_bands_sweep_48k", signal("sweep", 48_000), 4096, s1, emptyList(), "Bands and preamp.")
        bridgeFx("bfx_bass_noise_44k1", signal("noise", 44_100), 4096, EqSettings(enabled = true, bassBoost = 600), emptyList(), "Bass boost 600.")
        bridgeFx("bfx_loudness_hot_48k", signal("hot", 48_000), 4096, EqSettings(enabled = true, loudnessGainMb = 600), emptyList(),
            "Loudness +6 dB on near-full-scale content: the limiter works throughout.")
        bridgeFx("bfx_all_pair_44k1", signal("pair", 44_100), 1024,
            EqSettings(enabled = true, bands = bands1, bassBoost = 400, loudnessGainMb = 300, preampDb = -1f), emptyList(), "Everything at once.")
        val s1b = s1.copy(bands = listOf(6f) + bands1.drop(1))
        val s4 = EqSettings(enabled = true, bands = bands1, bassBoost = 400, loudnessGainMb = 300, preampDb = -1f)
        bridgeFx("bfx_change_noise_48k", signal("noise", 48_000), 1024, s1, listOf(32_768 to s1b, 65_536 to s4),
            "At 32768 band 0 goes 3 → 6 dB: the same number of filters, so their state carries on with the new coefficients. " +
                "At 65536 bass boost is added (one more filter): every filter's state starts at 0. Settings are read at the start " +
                "of each queueInput.")
    }

    // ---- Sonic (Media3's SonicAudioProcessor)

    private fun sonic(name: String, input: Signal, buffer: Int, speed: Float, pitch: Float) {
        val p = SonicAudioProcessor()
        p.setSpeed(speed)
        p.setPitch(pitch)
        val r = run(p, input, buffer, defaultMeta(), emptyList())
        add(name, "SonicAudioProcessor", input, buffer, linkedMapOf("speed" to speed, "pitch" to pitch, "outputSampleRate" to "unchanged"),
            emptyList(), r,
            "androidx.media3.common.audio.SonicAudioProcessor (media3 1.11.1), as DefaultAudioSink's chain uses it: setSpeed/setPitch " +
                "before configure, then flush. The output frame count is exact and must match; outputFramesPerBuffer shows Sonic's " +
                "internal buffering (what each queueInput released), eosOutputFrames what queueEndOfStream flushed out.",
            extra = linkedMapOf("outputFramesPerBuffer" to r.perBuffer, "eosOutputFrames" to r.eosFrames))
    }

    private fun sonicCases() {
        sonic("sonic_speed075_sweep_44k1", signal("sweep", 44_100), 4096, 0.75f, 1f)
        sonic("sonic_speed125_noise_48k", signal("noise", 48_000), 4096, 1.25f, 1f)
        sonic("sonic_speed125_pair_44k1", signal("pair", 44_100), 1024, 1.25f, 1f)
        sonic("sonic_speed15_pair_48k", signal("pair", 48_000), 4096, 1.5f, 1f)
        sonic("sonic_pitch09_sweep_48k", signal("sweep", 48_000), 4096, 1f, 0.9f)
        sonic("sonic_pitch112_pair_44k1", signal("pair", 44_100), 4096, 1f, 1.12f)
    }

    // ---- EdgeSilenceProcessor

    /** Songs one after another, as the player's timeline has them (as EdgeSilenceTest builds it). */
    private class Songs(private val songs: List<Pair<String, Long>>) : Timeline() {
        override fun getWindowCount() = songs.size
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window = window.set(
            songs[windowIndex].first, MediaItem.Builder().setMediaId(songs[windowIndex].first).build(), null, 0, 0, 0, true, false,
            null, 0, songs[windowIndex].second, windowIndex, windowIndex, 0,
        )
        override fun getPeriodCount() = songs.size
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set(songs[periodIndex].first, songs[periodIndex].first, periodIndex, songs[periodIndex].second, 0)
        override fun getIndexOfPeriod(uid: Any) = songs.indexOfFirst { it.first == uid }.takeIf { it >= 0 } ?: C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = songs[periodIndex].first
    }

    private fun edge(name: String, input: Signal, buffer: Int, songsUs: List<Long>, positionUs: Long, notes: String) {
        val p = EdgeSilenceProcessor().apply { enabled = true }
        val tl = Songs(songsUs.mapIndexed { i, us -> "song$i" to us })
        val meta = AudioProcessor.StreamMetadata.Builder().setTimeline(tl).setPeriodUid(tl.getUidOfPeriod(0)).setPositionOffsetUs(positionUs).build()
        var skipped = -1L
        val r = run(p, input, buffer, meta, emptyList()) { skipped = p.skippedFrames }
        val dropped = input.frames - r.out.size / 2
        add(name, "EdgeSilenceProcessor", input, buffer, linkedMapOf("enabled" to true, "repeatMode" to "OFF", "shuffle" to false), emptyList(), r,
            "Silence: every channel's |sample/32768| <= 0.002. Leading silence (from a flush at position 0 or a gapless move to the next " +
                "song) is held and dropped when sound comes within 10 s; in a song's last 10 s silence is held, released when sound " +
                "comes back, dropped when the song ends in it (at the gapless move or queueEndOfStream). Song frames = " +
                "durationUs × rate / 1e6 (integer division); a buffer is split at a song's end. The C# port needs only the decision " +
                "(which frames go out); droppedFrames = input frames − output frames = the skipped count after end of stream. $notes",
            flush = linkedMapOf("timeline" to songsUs.mapIndexed { i, us -> linkedMapOf("periodUid" to "song$i", "durationUs" to us) },
                "periodUid" to "song0", "positionOffsetUs" to positionUs),
            extra = linkedMapOf("droppedFrames" to dropped.also { check(it.toLong() == skipped) { "$name: dropped $it, skipped $skipped" } }, "skippedFrames" to skipped, "outputFramesPerBuffer" to r.perBuffer,
                "eosOutputFrames" to r.eosFrames))
    }

    private fun edgeSilenceCases() {
        edge("edge_lead_trail_44k1", signal("edges", 44_100), 1024, listOf(2_000_000L), 0,
            "0.4 s lead dropped, the 0.3 s pause kept (held, then released when the tone comes back), the 0.3 s tail dropped.")
        edge("edge_lead_trail_48k", signal("edges", 48_000), 4096, listOf(2_000_000L), 0, "As the 44.1 kHz case.")
        edge("edge_hiss_48k", signal("edges_hiss", 48_000), 1024, listOf(2_000_000L), 0,
            "Low-level noise below the threshold counts as silence: trimmed as in edge_lead_trail.")
        edge("edge_seek_48k", signal("edges", 48_000), 4096, listOf(2_200_000L), 200_000,
            "A flush at 0.2 s into a 2.2 s song (a seek): no leading trim, so the input's first 0.4 s of silence passes " +
                "(held as tail-zone silence, then released); the tail is still dropped.")
        edge("edge_gapless_44k1", signal("edges_two", 44_100), 4096, listOf(1_000_000L, 1_000_000L), 0,
            "Two 1 s songs, one flush: the processor moves to song 1 itself at frame 44100 (mid-buffer): song 0's tail is " +
                "dropped there, song 1's lead and tail too.")
    }

    // ---- VocalStemProcessor (its subtraction, reproduced)

    /**
     * VocalStemProcessor.processRun's sample loop for the case the subtraction is on: Sing on, the song's vocals lined up
     * ([lag] 0) and present for every frame (ownHere), no quick-way stand-ins, no chosen instrumental. The processor itself
     * can't be run deterministically: whether it subtracts depends on its alignment thread (cross-correlation every 250 ms
     * of wall-clock time) and it reads the stems from [com.prism.music.playback.sing.StemStore] files.
     */
    private fun singMath(music: Signal, vocals: Signal, buffer: Int, levelAt: (Int) -> Float): ShortArray {
        val rate = music.rate
        val out = ShortArray(music.pcm.size)
        var fade = 0f; var gain = 0f; var blend = 1f; var instGain = 0f
        val glide = 1f - exp(-1f / (0.03f * rate))
        var f0 = 0
        while (f0 < music.frames) {
            val n = minOf(buffer, music.frames - f0)
            val level = levelAt(f0)
            for (f in f0 until f0 + n) {
                fade += (1f - fade) * glide
                gain += ((1f - level) * fade - gain) * glide
                blend += (1f - blend) * glide
                instGain += (0f - instGain) * glide
                for (ch in 0 until 2) {
                    val x = music.pcm[2 * f + ch] / 32768f
                    val vf = vocals.pcm[2 * f + ch] / 32768f
                    val v = if (gain < 1e-5f) 0f else blend * vf + (1 - blend) * 0f
                    val backing = x - gain * v
                    val whole = 0f
                    val y = backing * (1f - instGain) + whole * instGain
                    out[2 * f + ch] = (y * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                }
            }
            f0 += n
        }
        return out
    }

    private fun sing(name: String, rate: Int, buffer: Int, level: Float, change: Pair<Int, Float>?, notes: String) {
        val music = signal("sing_music", rate)
        val vocals = signal("sing_vocals", rate)
        val out = singMath(music, vocals, buffer) { f -> if (change != null && f >= change.first) change.second else level }
        val evs = listOfNotNull(change?.let { (frame, l) -> Event(frame, linkedMapOf("action" to "level", "value" to l)) { } })
        add(name, "VocalStemProcessor", music, buffer, linkedMapOf("level" to level, "lagFrames" to 0, "quickStems" to false, "instrumental" to null),
            evs, Result(out, emptyList(), 0),
            "Math reproduced from VocalStemProcessor.processRun (the processor's alignment thread makes it time-dependent and it " +
                "reads stems from StemStore files): per frame fade += (1 − fade)·g; gain += ((1 − level)·fade − gain)·g with " +
                "g = 1 − exp(−1/(0.03 × rate)), from fade = gain = 0 (a fresh processor whose vocals just lined up); per sample " +
                "y = music − gain × vocals (vocals 0 while gain < 1e-5), music and vocals as short/32768f, output round(y × 32767) " +
                "clamped. Level is read per buffer (per run). Float (single precision) arithmetic throughout. $notes",
            harness = "math reproduction (VocalStemProcessor.processRun's loop)",
            inputs = linkedMapOf("input" to music, "vocals" to vocals))
    }

    private fun singCases() {
        sing("sing_level0_48k", 48_000, 4096, 0f, null, "Level 0: all of the vocals out once the 30 ms glides settle.")
        sing("sing_level03_to07_44k1", 44_100, 1024, 0.3f, 45_056 to 0.7f, "Level 0.3, then 0.7 from frame 45056.")
    }

    // ------------------------------------------------------------------ Files and manifest

    private fun pcmBytes(s: ShortArray): ByteArray {
        val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in s) b.putShort(v)
        return b.array()
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun files(): Map<String, ByteArray> {
        val files = linkedMapOf<String, ByteArray>()
        val signals = linkedMapOf<String, Signal>()
        val list = ArrayList<Any?>()
        for (c in cases) {
            c.inputs.values.forEach { s -> if (files[s.file] == null) { files[s.file] = pcmBytes(s.pcm); signals[s.file] = s } }
            val outName = "${c.name}.out.pcm"
            val outBytes = pcmBytes(c.result.out)
            files[outName] = outBytes
            list += linkedMapOf(
                "name" to c.name,
                "processor" to c.processor,
                "harness" to c.harness,
                "sampleRate" to c.rate,
                "channels" to 2,
                "encoding" to "pcm16le",
                "bufferFrames" to c.bufferFrames,
                "inputs" to c.inputs.mapValues { (_, s) -> linkedMapOf("file" to s.file, "frames" to s.frames) },
                "output" to linkedMapOf("file" to outName, "frames" to c.result.out.size / 2, "sha256" to sha256(outBytes)),
                "setup" to c.setup,
                "flush" to c.flush,
                "events" to c.events,
                "results" to c.extra,
                "notes" to c.notes,
            )
        }
        val manifest = linkedMapOf(
            "schema" to 1,
            "generator" to "app/src/test/java/com/prism/music/DspGoldenFixtures.kt",
            "media3" to "1.11.1",
            "format" to "raw 16-bit signed little-endian, stereo interleaved (L, R); no header. All processors here run on 16-bit PCM.",
            "lifecycle" to "configure(rate, 2 ch, PCM_16BIT) → flush(streamMetadata) → for each buffer of bufferFrames (the last one " +
                "shorter): apply the events whose frame is this buffer's first input frame, queueInput, take the output → " +
                "queueEndOfStream, take the rest of the output. Settings set in 'setup' are applied before configure. " +
                "'frame' is always an input frame index.",
            "signals" to signals.map { (file, s) -> linkedMapOf("file" to file, "signal" to s.name, "sampleRate" to s.rate, "frames" to s.frames,
                "sha256" to sha256(files.getValue(file)), "description" to s.description) },
            "cases" to list,
        )
        files[MANIFEST] = (Json.write(manifest) + "\n").toByteArray(Charsets.UTF_8)
        return files
    }

    /** A small JSON writer (org.json is Android's stub in unit tests), in insertion order, 2-space indent. */
    private object Json {
        fun write(v: Any?, indent: String = ""): String = when (v) {
            null -> "null"
            is String -> quote(v)
            is Boolean -> v.toString()
            is Float -> { require(v.isFinite()); v.toString() }
            is Double -> { require(v.isFinite()); v.toString() }
            is Number -> v.toString()
            is Map<*, *> -> if (v.isEmpty()) "{}" else v.entries.joinToString(",\n", "{\n", "\n$indent}") { (k, x) ->
                "$indent  ${quote(k.toString())}: ${write(x, "$indent  ")}"
            }
            is List<*> -> when {
                v.isEmpty() -> "[]"
                v.all { it is Number } -> v.joinToString(", ", "[", "]") { write(it) }
                else -> v.joinToString(",\n", "[\n", "\n$indent]") { "$indent  ${write(it, "$indent  ")}" }
            }
            else -> error("can't write ${v.javaClass}")
        }

        private fun quote(s: String) = buildString {
            append('"')
            for (ch in s) when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n")
                ch < ' ' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
            append('"')
        }
    }

    companion object {
        private const val WRITE_FLAG = "PRISM_WRITE_DSP_FIXTURES"
        private const val MANIFEST = "manifest.json"

        private fun rateTag(rate: Int) = when (rate) { 44_100 -> "44k1"; 48_000 -> "48k"; else -> "${rate}hz" }
    }
}
