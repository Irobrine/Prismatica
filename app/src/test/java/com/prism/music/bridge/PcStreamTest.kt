package com.prism.music.bridge

import androidx.media3.common.C
import com.prism.music.sync.link.PcStreamWire
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcStreamTest {
    @Test
    fun wireFramesRoundTripWithTail() {
        val req = PcStreamWire.Request(
            op = PcStreamWire.OP_AUDIO, streamId = 7, firstFrame = 123, frames = 4,
        )
        val tail = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val (got, gotTail) = PcStreamWire.decodeRequest(PcStreamWire.encodeRequest(req, tail))
        assertEquals(req, got)
        assertArrayEquals(tail, gotTail)

        val reply = PcStreamWire.Reply(ok = true, played = 10, received = 20, state = PcStreamWire.STATE_PLAYING, underruns = 1)
        val (gotReply, empty) = PcStreamWire.decodeReply(PcStreamWire.encodeReply(reply))
        assertEquals(reply, gotReply)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun encodesMono16BitAsStereo16Bit() {
        val mono = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        mono.putShort(0, 1000)
        mono.putShort(2, -1000)
        val out = ByteArray(2 * 4)
        PcAudioOutput.encodeStereo16(mono, C.ENCODING_PCM_16BIT, channels = 1, frames = 2, dst = out)
        val shorts = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(1000.toShort(), shorts.get(0))
        assertEquals(1000.toShort(), shorts.get(1))
        assertEquals((-1000).toShort(), shorts.get(2))
        assertEquals((-1000).toShort(), shorts.get(3))
        // The source buffer was only read, not advanced.
        assertEquals(0, mono.position())
    }

    @Test
    fun encodesFloatStereoAndClips() {
        val src = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        src.putFloat(0, 0.5f)
        src.putFloat(4, 2f)
        val out = ByteArray(4)
        PcAudioOutput.encodeStereo16(src, C.ENCODING_PCM_FLOAT, channels = 2, frames = 1, dst = out)
        val shorts = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        assertEquals(16384.toShort(), shorts.get(0))
        assertEquals(32767.toShort(), shorts.get(1))
    }
    @Test
    fun framedTransportRoundTripsAcrossStreams() {
        val frame = PcStreamWire.encodeRequest(PcStreamWire.Request(op = PcStreamWire.OP_NOW_PLAYING, title = "A"))
        val bytes = java.io.ByteArrayOutputStream()
        PcStreamWire.writeFrame(bytes, frame)
        PcStreamWire.writeFrame(bytes, frame)
        val input = java.io.ByteArrayInputStream(bytes.toByteArray())
        assertArrayEquals(frame, PcStreamWire.readFrame(input))
        assertArrayEquals(frame, PcStreamWire.readFrame(input))
        assertEquals(null, PcStreamWire.readFrame(input))
    }
    @Test
    fun opusPayloadRoundTripsAndCountsFrames() {
        val packets = listOf(byteArrayOf(0x08, 1, 2), byteArrayOf(0x48, 3, 4, 5))
        val encoded = PcStreamWire.encodeOpusPackets(packets)
        val decoded = PcStreamWire.decodeOpusPackets(encoded)
        assertEquals(packets.size, decoded.size)
        assertArrayEquals(packets[0], decoded[0])
        assertArrayEquals(packets[1], decoded[1])
        assertEquals(960, PcStreamWire.opusPacketFrames(packets[0]))
        assertEquals(960, PcStreamWire.opusPacketFrames(packets[1]))
    }

    @Test
    fun resamplerProducesExactFrameCount() {
        val r = SincResampler(44_100, 48_000, 2)
        val frames = 44_100
        val pcm = ShortArray(frames * 2) { i -> (6000 * sin(2 * PI * 440.0 * (i / 2) / 44_100.0)).toInt().toShort() }
        r.push(pcm, frames)
        r.finish()
        val out = FloatArray(48_000 * 2)
        val n = r.available()
        assertEquals(48_000, n)
        r.pull(out, n)
        assertTrue(out[1000] != 0f || out[1002] != 0f)
    }

    @Test
    fun opusEncoderCountsOnlyRealContentFrames() {
        val enc = PcOpusEncoder(48_000, 2, 192, ConcentusOpus(2, 192))
        val frames = 2_400
        val pcm = ByteArray(frames * 4)
        for (i in 0 until frames * 2) {
            val v = (5000 * sin(2 * PI * 440.0 * (i / 2) / 48_000.0)).toInt().toShort().toInt()
            pcm[2 * i] = (v and 0xFF).toByte()
            pcm[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val msgs = ArrayList<PcOpusEncoder.Message>()
        enc.encode(pcm, frames)?.let { msgs += it }
        enc.encodeSamples(ShortArray(0), 0, last = true)?.let { msgs += it }
        assertTrue(msgs.isNotEmpty())
        var next = 0L
        var total = 0
        for (m in msgs) {
            assertEquals(next, m.firstFrame)
            assertTrue(m.packets.isNotEmpty())
            next += m.frames
            total += m.frames
        }
        assertEquals(frames, total)
    }
}
