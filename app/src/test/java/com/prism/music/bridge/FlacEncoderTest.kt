package com.prism.music.bridge

import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The PC bridge's FLAC frames (docs/pc-bridge.md, "Streams"): every frame decodes on its own, bit-exact, with its CRCs
 * and the header fields a receiver relies on (first sample number, block size, rate, sample size), for every channel
 * count, block size and rate the stream can carry.
 */
class FlacEncoderTest {
    private class Result(val bytes: Long, val frames: List<FlacTestDecoder.Frame>)

    /** Encodes [samples] in blocks of [blocks] (cycled), decodes each frame and checks it matches exactly. */
    private fun roundTrip(
        samples: IntArray,
        channels: Int,
        bps: Int,
        rate: Int = 48000,
        blocks: IntArray = intArrayOf(FlacEncoder.DEFAULT_BLOCK),
        firstFrame: Long = 0,
    ): Result {
        val encoder = FlacEncoder(rate, channels, bps)
        val sink = FlacSink()
        val total = samples.size / channels
        var done = 0
        var b = 0
        var bytes = 0L
        val frames = ArrayList<FlacTestDecoder.Frame>()
        while (done < total) {
            val n = minOf(blocks[b++ % blocks.size], total - done)
            sink.reset()
            val written = encoder.encodeFrame(samples, done * channels, n, firstFrame + done, sink)
            assertEquals(written, sink.size)
            val f = FlacTestDecoder.decode(sink.bytes, 0, sink.size)
            assertEquals("frame length", written, f.length)
            assertEquals("first sample", firstFrame + done, f.firstSample)
            assertEquals("block size", n, f.blockSize)
            assertEquals("sample rate", rate, f.sampleRate)
            assertEquals("bits per sample", bps, f.bitsPerSample)
            assertEquals("channels", channels, f.channels)
            if (channels != 2) assertEquals("independent channels", channels - 1, f.channelAssignment)
            assertArrayEquals("samples of the frame at $done", samples.copyOfRange(done * channels, (done + n) * channels), f.samples)
            frames += f
            bytes += written
            done += n
        }
        return Result(bytes, frames)
    }

    private fun noise(frames: Int, channels: Int, bps: Int, seed: Long = 1): IntArray {
        val r = Random(seed)
        val lim = 1 shl (bps - 1)
        return IntArray(frames * channels) { r.nextInt(2 * lim) - lim }
    }

    /** A sine per channel (slightly detuned), [amplitude] of full scale, sweeping up when [sweep]. */
    private fun sine(frames: Int, channels: Int, bps: Int, rate: Int = 48000, freq: Double = 1000.0, amplitude: Double = 0.5, sweep: Boolean = false): IntArray {
        val full = ((1 shl (bps - 1)) - 1).toDouble()
        val out = IntArray(frames * channels)
        var phase = DoubleArray(channels)
        for (i in 0 until frames) {
            val f = if (sweep) 20.0 + (rate / 2.5 - 20.0) * i / frames else freq
            for (c in 0 until channels) {
                phase[c] += 2 * PI * f * (1 + 0.01 * c) / rate
                out[i * channels + c] = Math.round(full * amplitude * sin(phase[c])).toInt()
            }
        }
        return out
    }

    private fun pcmBytes(frames: Int, channels: Int, bps: Int) = frames.toLong() * channels * bps / 8

    /** Silence is a CONSTANT subframe per channel: a few bytes per frame. */
    @Test fun silenceIsConstantSubframes() {
        val res = roundTrip(IntArray(4096 * 2 * 3), 2, 16)
        res.frames.forEach { f -> assertTrue(f.subframeTypes.all { it == 0 }) }
        assertTrue("${res.bytes} bytes", res.bytes < 3 * 20)
    }

    /** DC offset (and different DC per channel), 16- and 24-bit. */
    @Test fun dcRoundTrips() {
        for (bps in intArrayOf(16, 24)) {
            val s = IntArray(5000 * 2) { if (it % 2 == 0) 1234 else -(1 shl (bps - 1)) }
            val res = roundTrip(s, 2, bps)
            assertTrue(res.bytes < 60)
        }
    }

    /** A full-scale square wave, min and max of the range alternating every 50 samples. */
    @Test fun fullScaleSquareRoundTrips() {
        for (bps in intArrayOf(16, 24)) {
            val max = (1 shl (bps - 1)) - 1
            val min = -(1 shl (bps - 1))
            val s = IntArray(9000 * 2) { i -> if ((i / 2 / 50) % 2 == 0) max else min }
            roundTrip(s, 2, bps)
            roundTrip(s.copyOf(9000), 1, bps)
        }
    }

    /** White noise doesn't compress: VERBATIM subframes, and the frame stays within a few bytes of the PCM. */
    @Test fun whiteNoiseIsVerbatimAndBarelyLarger() {
        for (bps in intArrayOf(16, 24)) {
            val frames = 4096 * 4
            val res = roundTrip(noise(frames, 2, bps), 2, bps)
            res.frames.forEach { f -> assertTrue(f.subframeTypes.contentToString(), f.subframeTypes.all { it == 1 }) }
            assertTrue("${res.bytes} vs PCM", res.bytes <= pcmBytes(frames, 2, bps) + 4 * 20)
        }
    }

    /** A sweep across the band, 16 and 24-bit, mono and stereo, in several block sizes. */
    @Test fun sineSweepRoundTrips() {
        for (bps in intArrayOf(16, 24)) for (ch in intArrayOf(1, 2)) {
            val res = roundTrip(sine(48000, ch, bps, sweep = true), ch, bps, blocks = intArrayOf(4096, 1152, 4608, 1000, 333))
            assertTrue(res.bytes < pcmBytes(48000, ch, bps))
        }
    }

    /** 1, 2, 6 and 8 channels, music-like content and noise, 16 and 24-bit. */
    @Test fun everyChannelCountRoundTrips() {
        for (bps in intArrayOf(16, 24)) for (ch in intArrayOf(1, 2, 3, 6, 8)) {
            roundTrip(sine(10000, ch, bps, amplitude = 0.3), ch, bps)
            roundTrip(noise(5000, ch, bps, seed = ch.toLong()), ch, bps, blocks = intArrayOf(1234))
        }
    }

    /** Odd frame counts: 1 (only CONSTANT is possible), tiny blocks below the fixed orders, and around 4096 and 65535. */
    @Test fun oddFrameCountsRoundTrip() {
        for (bps in intArrayOf(16, 24)) for (n in intArrayOf(1, 2, 3, 4, 5, 6, 7, 17, 63, 64, 65, 4095, 4097, 65535)) {
            roundTrip(sine(n, 2, bps, amplitude = 0.7), 2, bps, blocks = intArrayOf(n))
            roundTrip(noise(n, 2, bps, seed = n.toLong()), 2, bps, blocks = intArrayOf(n))
            roundTrip(sine(n, 6, bps, amplitude = 0.7, sweep = true), 6, bps, blocks = intArrayOf(n))
        }
    }

    /**
     * The extremes of the range: L at max with R at min gives the widest side channel (2^bps - 1, one bit more than a
     * sample), alternating each sample, with noise between, and stereo that forces left/side, side/right and mid/side.
     */
    @Test fun extremeValuesAndSideChannelOverflow() {
        for (bps in intArrayOf(16, 24)) {
            val max = (1 shl (bps - 1)) - 1
            val min = -(1 shl (bps - 1))
            val n = 4096
            val opposite = IntArray(n * 2) { i -> if ((i / 2) % 2 == (i % 2)) max else min }
            roundTrip(opposite, 2, bps, blocks = intArrayOf(n, 7, 1, 2))
            roundTrip(IntArray(n * 2) { if (it % 2 == 0) max else min }, 2, bps)
            val r = Random(9)
            roundTrip(IntArray(n * 2) { if (r.nextBoolean()) max else min }, 2, bps)
            // Same signal in both channels: side is zero, so the frame must use a side assignment.
            val mono = sine(n, 1, bps, amplitude = 1.0, sweep = true)
            val same = IntArray(n * 2) { mono[it / 2] }
            val res = roundTrip(same, 2, bps)
            assertTrue(res.frames[0].channelAssignment in 8..10)
            // Inverted copy, full scale: side = 2·L reaches the edge of bps + 1 bits.
            val inv = IntArray(n * 2) { i -> if (i % 2 == 0) maxOf(mono[i / 2], min + 1) else -maxOf(mono[i / 2], min + 1) }
            roundTrip(inv, 2, bps)
            // Left near silent, right loud: left/side or side/right.
            val lr = IntArray(n * 2) { i -> if (i % 2 == 0) mono[i / 2] / 64 else mono[i / 2] }
            roundTrip(lr, 2, bps)
        }
    }

    /** Samples sharing trailing zero bits (16-bit content in 24 bits) code those bits once and decode exactly. */
    @Test fun wastedBitsRoundTripAndShrinkTheFrame() {
        val s16 = noise(4096, 2, 16, seed = 3)
        val s24 = IntArray(s16.size) { s16[it] shl 8 }
        val a = roundTrip(s16, 2, 16).bytes
        val b = roundTrip(s24, 2, 24).bytes
        assertTrue("$b vs $a", b <= a + 16)
    }

    /** Every fixed rate code, the 8-bit kHz, 16-bit Hz and 16-bit tens-of-Hz codes, and rates no header can carry. */
    @Test fun everySampleRateCodePath() {
        val rates = intArrayOf(
            88200, 176400, 192000, 8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000, // fixed codes
            37800, 11025, 65535, 1, // 16-bit Hz
            50000, 200000, 255000, 1000, // 8-bit kHz
            100010, 352800, 384000, 655350, // 16-bit tens of Hz
        )
        val s = sine(300, 2, 16)
        for (rate in rates) roundTrip(s, 2, 16, rate = rate, blocks = intArrayOf(256, 44))
        for (rate in intArrayOf(0, -1, 655360, 100001, 705600)) {
            assertThrows("rate $rate") { FlacEncoder(rate, 2, 16) }
        }
    }

    /** Fixed block-size codes (192, 576·2^n, 256·2^n) and the 8-bit and 16-bit end-of-header ones. */
    @Test fun everyBlockSizeCodePath() {
        val sizes = intArrayOf(192, 576, 1152, 2304, 4608, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 200, 255, 257, 1000, 65535)
        val s = sine(sizes.sum(), 2, 24, sweep = true)
        roundTrip(s, 2, 24, blocks = sizes)
    }

    /** The first sample number in every UTF-8 length, up to 2^36 - 1; beyond is refused. */
    @Test fun largeSampleNumbers() {
        val s = sine(64, 2, 16)
        val numbers = longArrayOf(0, 127, 128, 2047, 2048, 65535, 65536, 0x1FFFFF, 0x200000, 0x3FFFFFF, 0x4000000,
            0x7FFFFFFFL, 0x80000000L, (1L shl 32) + 5, (1L shl 36) - 64)
        for (first in numbers) roundTrip(s, 2, 16, blocks = intArrayOf(64), firstFrame = first)
        val enc = FlacEncoder(48000, 2, 16)
        assertThrows("2^36") { enc.encodeFrame(s, 0, 64, 1L shl 36, FlacSink()) }
        assertThrows("negative") { enc.encodeFrame(s, 0, 64, -1, FlacSink()) }
    }

    /** Arguments outside the contract are refused, before anything is written. */
    @Test fun badArgumentsAreRefused() {
        val enc = FlacEncoder(48000, 2, 16)
        val sink = FlacSink()
        assertThrows("sample out of range") { enc.encodeFrame(intArrayOf(0, 32768), 0, 1, 0, sink) }
        assertThrows("sample out of range") { enc.encodeFrame(intArrayOf(-32769, 0), 0, 1, 0, sink) }
        assertThrows("too few samples") { enc.encodeFrame(IntArray(10), 2, 5, 0, sink) }
        assertThrows("zero frames") { enc.encodeFrame(IntArray(10), 0, 0, 0, sink) }
        assertThrows("65536 frames") { enc.encodeFrame(IntArray(65536 * 2), 0, 65536, 0, sink) }
        assertEquals(0, sink.size)
        assertThrows("channels") { FlacEncoder(48000, 9, 16) }
        assertThrows("bits") { FlacEncoder(48000, 2, 20) }
    }

    /** A frame is appended after what the sink holds, and samples are read from [offset]. */
    @Test fun appendsToTheSinkAndReadsFromTheOffset() {
        val s = sine(3000, 2, 16)
        val enc = FlacEncoder(44100, 2, 16)
        val sink = FlacSink(16)
        val a = enc.encodeFrame(s, 0, 1000, 0, sink)
        val b = enc.encodeFrame(s, 2000, 2000, 1000, sink)
        assertEquals(a + b, sink.size)
        val second = FlacTestDecoder.decode(sink.bytes, a, sink.size)
        assertEquals(1000L, second.firstSample)
        assertArrayEquals(s.copyOfRange(2000, 6000), second.samples)
    }

    /** Smooth content uses LPC (and fixed) subframes in both 16 and 24 bits, so those paths are exercised. */
    @Test fun smoothContentUsesPredictors() {
        for (bps in intArrayOf(16, 24)) {
            val types = roundTrip(sine(4096 * 4, 2, bps, freq = 440.0), 2, bps).frames.flatMap { it.subframeTypes.toList() }
            assertTrue("$bps: $types", types.any { it >= 32 })
        }
    }

    /** The test decoder itself notices a flipped bit: CRCs are actually checked. */
    @Test fun aCorruptFrameFailsItsCrc() {
        val sink = FlacSink()
        FlacEncoder(48000, 2, 16).encodeFrame(sine(4096, 2, 16), 0, 4096, 0, sink)
        for (at in intArrayOf(3, 6, sink.size / 2, sink.size - 1)) {
            val bad = sink.toByteArray()
            bad[at] = (bad[at].toInt() xor 0x10).toByte()
            assertThrows("flip at $at") { FlacTestDecoder.decode(bad) }
        }
    }

    /** A 1 kHz sine at -6 dBFS compresses well; noise stays at PCM size plus a little framing. */
    @Test fun compressionSanity() {
        val frames = 48000 * 2
        val sine16 = roundTrip(sine(frames, 2, 16), 2, 16).bytes.toDouble() / pcmBytes(frames, 2, 16)
        val sine24 = roundTrip(sine(frames, 2, 24), 2, 24).bytes.toDouble() / pcmBytes(frames, 2, 24)
        val music = roundTrip(musicLike(frames, 16), 2, 16).bytes.toDouble() / pcmBytes(frames, 2, 16)
        val noise16 = roundTrip(noise(frames, 2, 16), 2, 16).bytes.toDouble() / pcmBytes(frames, 2, 16)
        println("FLAC ratio: sine16 %.3f, sine24 %.3f, music-like16 %.3f, noise16 %.4f".format(sine16, sine24, music, noise16))
        assertTrue("sine 16-bit $sine16", sine16 < 0.6)
        assertTrue("sine 24-bit $sine24", sine24 < 0.8)
        assertTrue("noise $noise16", noise16 <= 1.002)
    }

    /** 60 s of 48 kHz stereo must encode far faster than real time; loose bound, the time is printed. */
    @Test fun encodeSpeedSanity() {
        val frames = 48000 * 60
        val s = musicLike(frames, 16)
        val enc = FlacEncoder(48000, 2, 16)
        val sink = FlacSink()
        // A short warm-up so the JIT has compiled the hot loops; the timed pass is the full minute.
        var i = 0
        while (i + 4096 <= 48000 * 5) { sink.reset(); enc.encodeFrame(s, i * 2, 4096, i.toLong(), sink); i += 4096 }
        var bytes = 0L
        val t0 = System.nanoTime()
        i = 0
        while (i < frames) {
            val n = minOf(4096, frames - i)
            sink.reset()
            bytes += enc.encodeFrame(s, i * 2, n, i.toLong(), sink)
            i += n
        }
        val ms = (System.nanoTime() - t0) / 1e6
        println("FLAC speed: 60 s of 48 kHz stereo in %.0f ms (%.2f%% of real time), ratio %.3f"
            .format(ms, ms / 600.0, bytes.toDouble() / pcmBytes(frames, 2, 16)))
        assertTrue("$ms ms", ms < 20_000)
    }

    /**
     * External check, skipped without ffmpeg on PATH: a .flac file of variable-size frames (streamHeader + frames)
     * decodes in ffmpeg to exactly the source PCM, 16-bit stereo 44.1 kHz and 24-bit 6-channel 96 kHz.
     */
    @Test fun ffmpegDecodesTheFramesExactly() {
        assumeTrue("ffmpeg on PATH", ffmpegAvailable())
        val dir = File("build/tmp/flacEncoderTest").apply { mkdirs() }
        checkWithFfmpeg(dir, "s16_2ch_44k", 44100, 2, 16, musicLike(44100 * 3, 16), "s16le")
        val six = sine(96000 * 2, 6, 24, rate = 96000, sweep = true)
        for (i in six.indices step 7) six[i] = six[i] xor 1 // some low-bit detail
        checkWithFfmpeg(dir, "s24_6ch_96k", 96000, 6, 24, six, "s24le")
    }

    private fun checkWithFfmpeg(dir: File, name: String, rate: Int, ch: Int, bps: Int, s: IntArray, fmt: String) {
        val blocks = intArrayOf(4096, 1152, 4608, 192, 1000, 37, 4097, 65535, 576, 2048)
        val total = s.size / ch
        val enc = FlacEncoder(rate, ch, bps)
        val sink = FlacSink()
        var done = 0
        var b = 0
        var minB = Int.MAX_VALUE
        var maxB = 0
        while (done < total) {
            val n = minOf(blocks[b++ % blocks.size], total - done)
            enc.encodeFrame(s, done * ch, n, done.toLong(), sink)
            minB = minOf(minB, n); maxB = maxOf(maxB, n)
            done += n
        }
        val flac = File(dir, "$name.flac")
        val raw = File(dir, "$name.raw")
        flac.writeBytes(FlacEncoder.streamHeader(rate, ch, bps, minB, maxB, total.toLong()) + sink.toByteArray())
        raw.delete()
        val codec = if (bps == 16) "pcm_s16le" else "pcm_s24le"
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-i", flac.path, "-c:a", codec, "-f", fmt, "-y", raw.path)
            .redirectErrorStream(true).start()
        val log = p.inputStream.bufferedReader().readText()
        assertTrue("ffmpeg timed out", p.waitFor(60, TimeUnit.SECONDS))
        println("ffmpeg $name: exit ${p.exitValue()}, ${flac.length()} bytes, log: '${log.trim()}'")
        assertEquals("ffmpeg exit: $log", 0, p.exitValue())
        assertEquals("ffmpeg reported: $log", "", log.trim())
        val bytesPer = bps / 8
        val expected = ByteArray(s.size * bytesPer)
        for (i in s.indices) for (k in 0 until bytesPer) expected[i * bytesPer + k] = (s[i] shr (8 * k)).toByte()
        assertArrayEquals("$name decoded by ffmpeg", expected, raw.readBytes())
    }

    private fun ffmpegAvailable(): Boolean = try {
        val p = ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start()
        p.inputStream.readBytes()
        p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0
    } catch (_: Exception) {
        false
    }

    /** Stereo "music": a few detuned partials with slow amplitude movement, a bass line and a little noise. */
    private fun musicLike(frames: Int, bps: Int): IntArray {
        val full = ((1 shl (bps - 1)) - 1).toDouble()
        val r = Random(7)
        val out = IntArray(frames * 2)
        for (i in 0 until frames) {
            val t = i / 48000.0
            val env = 0.6 + 0.4 * sin(2 * PI * 0.3 * t)
            val base = 0.25 * sin(2 * PI * 110 * t) + 0.12 * sin(2 * PI * 220.5 * t) * env +
                0.06 * sin(2 * PI * 659.3 * t) + 0.03 * sin(2 * PI * 1318.5 * t + 1)
            val l = base + 0.05 * sin(2 * PI * 440 * t) + 0.002 * r.nextGaussian()
            val rr = base + 0.05 * sin(2 * PI * 554.4 * t) + 0.002 * r.nextGaussian()
            out[2 * i] = Math.round(full * l * 0.9).toInt()
            out[2 * i + 1] = Math.round(full * rr * 0.9).toInt()
        }
        return out
    }

    private fun assertThrows(what: String, block: () -> Unit) {
        val thrown = try { block(); false } catch (_: IllegalArgumentException) { true } catch (_: IllegalStateException) { true }
        assertTrue("expected a refusal: $what", thrown)
    }
}
