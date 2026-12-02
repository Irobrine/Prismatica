package com.prism.music.bridge

import io.github.jaredmdobson.concentus.OpusDecoder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The low bitrate mode (docs/pc-bridge.md, "Opus streams"): what the phone sends decodes, as the PC does it, to exactly
 * the frames handed over, in step with them; and the resampler a 44.1 kHz song goes through first.
 */
class OpusStreamTest {
    /** One message as the PC reads it. */
    private class Audio(val first: Long, val count: Int, val packets: List<ByteArray>)

    private fun parse(m: MessageWriter): Audio {
        val b = ByteBuffer.wrap(m.bytes, 5, m.size - 5).order(ByteOrder.LITTLE_ENDIAN)
        b.int
        val first = b.long
        val count = b.int
        val n = b.short.toInt() and 0xFFFF
        val packets = List(n) { ByteArray(b.short.toInt() and 0xFFFF).also { p -> b.get(p) } }
        assertEquals("the payload is exactly its packets", 0, b.remaining())
        return Audio(first, count, packets)
    }

    /** Encodes [source] (interleaved 16-bit at [rate]) in blocks of [block], as the link's writer does; decodes as the PC. */
    private fun roundTrip(source: IntArray, rate: Int, channels: Int, block: Int, kbps: Int = 256): ShortArray {
        val e = OpusStreamEncoder(rate, channels, 16, kbps)
        val extra = MessageWriter().begin(0).also { e.openExtra(it) }
        val preSkip = ByteBuffer.wrap(extra.bytes, 5, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val frames = source.size / channels
        val decoder = OpusDecoder(48_000, channels)
        val out = ArrayList<Short>()
        var held = ShortArray(0)
        var dropped = 0
        var allowed = 0L
        var at = 0
        val msg = MessageWriter()
        val pcm = ShortArray(5760 * channels)
        while (true) {
            val n = minOf(block, frames - at)
            val last = at + n == frames
            val chunk = source.copyOfRange(at * channels, (at + n) * channels)
            at += n
            if (e.encode(1, chunk, n, last, msg)) {
                val a = parse(msg)
                assertEquals("continuous", allowed, a.first)
                allowed += a.count
                for (p in a.packets) {
                    val got = decoder.decode(p, 0, p.size, pcm, 0, 5760, false)
                    var start = 0
                    if (dropped < preSkip) { start = minOf(got, preSkip - dropped); dropped += start }
                    held += pcm.copyOfRange(start * channels, got * channels)
                }
                // Never past first + count; the rest waits for the next message.
                val take = minOf(held.size / channels.toLong(), allowed - out.size / channels).toInt()
                for (i in 0 until take * channels) out += held[i]
                held = held.copyOfRange(take * channels, held.size)
            }
            if (last) break
        }
        assertEquals("the PC's count is what's expected at 48 kHz", (frames.toLong() * 48_000 + rate / 2) / rate, allowed)
        return out.toShortArray()
    }

    private fun sine(rate: Int, channels: Int, seconds: Double, hz: Double = 1000.0, amp: Double = 12_000.0) =
        IntArray((rate * seconds).toInt() * channels) { i -> (amp * sin(2 * PI * hz * (i / channels) / rate + (i % channels))).toInt() }

    /** SNR of [got] against a sine of [hz] at 48 kHz (phase fitted per channel), in dB. */
    private fun snr(got: ShortArray, channels: Int, hz: Double, skip: Int = 2000): Double {
        var best = 0.0
        for (c in 0 until channels) {
            val n = got.size / channels - 2 * skip
            // Least squares for a·sin + b·cos at hz.
            var ss = 0.0; var cc = 0.0; var sc = 0.0; var ys = 0.0; var yc = 0.0
            for (k in skip until skip + n) {
                val t = 2 * PI * hz * k / 48_000
                val s = sin(t); val co = kotlin.math.cos(t); val y = got[k * channels + c].toDouble()
                ss += s * s; cc += co * co; sc += s * co; ys += y * s; yc += y * co
            }
            val det = ss * cc - sc * sc
            val a = (ys * cc - yc * sc) / det
            val b = (yc * ss - ys * sc) / det
            var sig = 0.0; var noise = 0.0
            for (k in skip until skip + n) {
                val t = 2 * PI * hz * k / 48_000
                val fit = a * sin(t) + b * kotlin.math.cos(t)
                val y = got[k * channels + c].toDouble()
                sig += fit * fit; noise += (y - fit) * (y - fit)
            }
            best = if (c == 0) 10 * log10(sig / noise) else minOf(best, 10 * log10(sig / noise))
        }
        return best
    }

    /** 48 kHz stereo (as YouTube Music's Opus plays): the exact number of frames, clean, and not shifted in time. */
    @Test fun fortyEightKhzStereoComesBackExactAndInStep() {
        val src = sine(48_000, 2, 2.0)
        val got = roundTrip(src, 48_000, 2, block = 4096)
        assertEquals(src.size, got.size)
        assertTrue("SNR ${snr(got, 2, 1000.0)}", snr(got, 2, 1000.0) > 30)
        // In step: the decoded sine lines up with the source (no pre-skip left in, none taken twice).
        var dot = 0.0; var dotLate = 0.0; var dotEarly = 0.0
        for (k in 4000 until 90_000) {
            dot += src[k * 2] * got[k * 2].toDouble()
            dotLate += src[k * 2] * got[(k + 3) * 2].toDouble()
            dotEarly += src[k * 2] * got[(k - 3) * 2].toDouble()
        }
        assertTrue("aligned at lag 0", dot > dotLate && dot > dotEarly)
    }

    /** A 44.1 kHz song is resampled to 48 kHz: the right count, and still a clean 1 kHz sine. */
    @Test fun fortyFourOneIsResampledCleanly() {
        val src = sine(44_100, 2, 2.0)
        val got = roundTrip(src, 44_100, 2, block = 4096)
        assertEquals(((src.size / 2).toLong() * 48_000 + 22_050) / 44_100, (got.size / 2).toLong())
        assertTrue("SNR ${snr(got, 2, 1000.0)}", snr(got, 2, 1000.0) > 30)
    }

    /** Odd block sizes, a short stream, mono: the counts still add up exactly, the last packet's padding never played. */
    @Test fun oddBlocksShortStreamsAndMono() {
        for ((rate, ch, seconds, block) in listOf(Quad(48_000, 1, 0.05, 333), Quad(44_100, 1, 0.5, 1000), Quad(48_000, 2, 0.013, 7), Quad(44_100, 2, 1.0, 4097))) {
            val src = sine(rate, ch, seconds)
            val got = roundTrip(src, rate, ch, block)
            assertEquals("$rate Hz, $ch ch, $seconds s", ((src.size / ch).toLong() * 48_000 + rate / 2) / rate, (got.size / ch).toLong())
        }
    }

    private data class Quad(val a: Int, val b: Int, val c: Double, val d: Int)

    /** About the rate asked for (constrained VBR): 256 kbit/s stays near 256, far under lossless. */
    @Test fun theBitRateIsAboutWhatWasAsked() {
        val rnd = java.util.Random(3)
        val src = IntArray(48_000 * 2 * 4) { i -> (8000 * sin(i * 0.013) + rnd.nextGaussian() * 3000).toInt() }
        val e = OpusStreamEncoder(48_000, 2, 16, 256)
        val msg = MessageWriter()
        var bytes = 0L
        var at = 0
        while (at < src.size / 2) {
            val n = minOf(4096, src.size / 2 - at)
            if (e.encode(1, src.copyOfRange(at * 2, (at + n) * 2), n, at + n == src.size / 2, msg)) bytes += msg.size
            at += n
        }
        val kbps = bytes * 8 / 4.0 / 1000
        assertTrue("$kbps kbit/s", kbps in 200.0..300.0)
    }

    /** The resampler alone: exact output count, and a sine in band comes through at full level with little error. */
    @Test fun theResamplerKeepsASineAndTheCount() {
        val r = SincResampler(44_100, 48_000, 1)
        val n = 44_100
        val src = IntArray(n) { (16_000 * sin(2 * PI * 5000.0 * it / 44_100)).toInt() }
        r.push(src, n, 1f / 32768)
        r.finish()
        val out = FloatArray(r.available())
        r.pull(out, out.size)
        assertEquals(48_000, out.size)
        var err = 0.0; var sig = 0.0
        for (k in 1000 until 47_000) {
            val want = 16_000.0 / 32768 * sin(2 * PI * 5000.0 * k / 48_000)
            err += (out[k] - want) * (out[k] - want); sig += want * want
        }
        assertTrue("SNR ${10 * log10(sig / err)}", 10 * log10(sig / err) > 60)
        assertTrue(sqrt(err / 46_000) < 1e-3)
    }

    /**
     * A long Opus stream in irregular pieces (as a player hands audio over: 1 to 6000 frames at a time, music-like and
     * noisy): every message parses exactly, packet lengths stay within Opus' 1275 bytes, and the counts add up. Also
     * written as a capture for the PC's replay test (build/bridge-capture-opus-long).
     */
    @Test fun aLongIrregularStreamStaysWellFormed() {
        val rnd = java.util.Random(11)
        val frames = 48_000 * 30
        val src = IntArray(frames * 2) { i ->
            val f = i / 2
            val v = 9000 * sin(2 * PI * 220 * f / 48_000.0) + 5000 * sin(2 * PI * (300 + f % 2000) * f / 48_000.0) + rnd.nextGaussian() * 2500
            v.toInt().coerceIn(-32768, 32767)
        }
        val e = OpusStreamEncoder(48_000, 2, 16, 256)
        val session = java.io.ByteArrayOutputStream()
        val hello = BridgeProtocol.hello("Test phone", "test").finish()
        session.write(hello.bytes, 0, hello.size)
        val open = MessageWriter().begin(BridgeProtocol.STREAM_OPEN).u32(1).u8(e.codec).u32(e.wireRate).u8(2).u8(16).u32(3).u32(1000).f32(1f)
            .also { e.openExtra(it) }.finish()
        session.write(open.bytes, 0, open.size)
        val msg = MessageWriter()
        var at = 0
        var announced = 0L
        while (at < frames) {
            val n = minOf(1 + rnd.nextInt(6000), frames - at)
            val last = at + n == frames
            if (e.encode(1, src.copyOfRange(at * 2, (at + n) * 2), n, last, msg)) {
                val a = parse(msg)
                assertEquals(announced, a.first)
                announced += a.count
                for (p in a.packets) assertTrue("packet of ${p.size} bytes", p.size in 1..1275)
                session.write(msg.bytes, 0, msg.size)
            }
            at += n
        }
        assertEquals(frames.toLong(), announced)
        val drain = MessageWriter().begin(BridgeProtocol.STREAM_DRAIN).u32(1).finish()
        session.write(drain.bytes, 0, drain.size)
        val dir = File("build/bridge-capture-opus-long").apply { mkdirs() }
        File(dir, "session.bin").writeBytes(session.toByteArray())
        val pcm = ByteBuffer.allocate(src.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        src.forEach { pcm.putShort(it.toShort()) }
        File(dir, "expected-1.pcm").writeBytes(pcm.array())
    }

    /** A capture of an Opus session for the PC app's replay test (decoded there with Concentus's C# port). */
    @Test fun writesAnOpusCapture() {
        val src = sine(48_000, 2, 1.5, hz = 440.0)
        val e = OpusStreamEncoder(48_000, 2, 16, 256)
        val session = java.io.ByteArrayOutputStream()
        val open = MessageWriter().begin(BridgeProtocol.STREAM_OPEN).u32(1).u8(e.codec).u32(e.wireRate).u8(2).u8(16).u32(3).u32(1000).f32(1f)
            .also { e.openExtra(it) }.finish()
        session.write(open.bytes, 0, open.size)
        val msg = MessageWriter()
        var at = 0
        val frames = src.size / 2
        while (at < frames) {
            val n = minOf(4096, frames - at)
            if (e.encode(1, src.copyOfRange(at * 2, (at + n) * 2), n, at + n == frames, msg)) session.write(msg.bytes, 0, msg.size)
            at += n
        }
        val drain = MessageWriter().begin(BridgeProtocol.STREAM_DRAIN).u32(1).finish()
        session.write(drain.bytes, 0, drain.size)
        val dir = File("build/bridge-capture-opus").apply { mkdirs() }
        val hello = BridgeProtocol.hello("Test phone", "test").finish()
        File(dir, "session.bin").writeBytes(hello.bytes.copyOf(hello.size) + session.toByteArray())
        val pcm = ByteBuffer.allocate(src.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        src.forEach { pcm.putShort(it.toShort()) }
        File(dir, "expected-1.pcm").writeBytes(pcm.array())
    }
}
