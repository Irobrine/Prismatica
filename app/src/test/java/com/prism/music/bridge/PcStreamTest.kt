package com.prism.music.bridge

import androidx.media3.common.C
import com.prism.music.sync.link.PcStreamWire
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
}
