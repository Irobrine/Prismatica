package com.prism.music.bridge

import android.media.AudioFormat
import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BridgeAudioOutputTest {
    private fun buf(size: Int, fill: (ByteBuffer) -> Unit): ByteBuffer =
        ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also { fill(it); it.flip() }

    /** 16-bit goes as it is, sample for sample, and the buffer is consumed. */
    @Test fun sixteenBitIsExact() {
        val values = shortArrayOf(0, 1, -1, 32767, -32768, 1234)
        val b = buf(values.size * 2) { bb -> values.forEach { bb.putShort(it) } }
        val out = IntArray(values.size)
        BridgeAudioOutput.toSamples(b, C.ENCODING_PCM_16BIT, values.size, out)
        assertArrayEquals(values.map { it.toInt() }.toIntArray(), out)
        assertEquals(0, b.remaining())
    }

    /** Packed 24-bit is exact, sign included. */
    @Test fun twentyFourBitIsExact() {
        val values = intArrayOf(0, 1, -1, 8_388_607, -8_388_608, 123_456, -654_321)
        val b = buf(values.size * 3) { bb -> values.forEach { v -> bb.put(v.toByte()); bb.put((v shr 8).toByte()); bb.put((v shr 16).toByte()) } }
        val out = IntArray(values.size)
        BridgeAudioOutput.toSamples(b, C.ENCODING_PCM_24BIT, values.size, out)
        assertArrayEquals(values, out)
    }

    /** Float becomes 24-bit (FLAC has no float): full scale clamps, 16-bit-exact values stay exact. */
    @Test fun floatBecomesTwentyFourBit() {
        val values = floatArrayOf(0f, 1f, -1f, 0.5f, 2f, 1f / 32768f)
        val b = buf(values.size * 4) { bb -> values.forEach { bb.putFloat(it) } }
        val out = IntArray(values.size)
        BridgeAudioOutput.toSamples(b, C.ENCODING_PCM_FLOAT, values.size, out)
        assertArrayEquals(intArrayOf(0, 8_388_607, -8_388_608, 4_194_304, 8_388_607, 256), out)
        assertEquals(24, BridgeAudioOutput.bitsFor(C.ENCODING_PCM_FLOAT))
    }

    /** Unsigned 8-bit is placed exactly in 16 bits. */
    @Test fun eightBitIsExactInSixteen() {
        val b = buf(3) { it.put(0.toByte()); it.put(128.toByte()); it.put(255.toByte()) }
        val out = IntArray(3)
        BridgeAudioOutput.toSamples(b, C.ENCODING_PCM_8BIT, 3, out)
        assertArrayEquals(intArrayOf(-32768, 0, 127 shl 8), out)
        assertEquals(16, BridgeAudioOutput.bitsFor(C.ENCODING_PCM_8BIT))
    }

    /** Encoded audio (passthrough) isn't bridged. */
    @Test fun nonPcmIsntBridged() {
        assertNull(BridgeAudioOutput.bitsFor(C.ENCODING_AC3))
    }

    /** Android's channel positions are WAVE's two bits up: stereo, 5.1 and 7.1 map to WAVE's own masks. */
    @Test fun channelMasksMapToWave() {
        assertEquals(0x3, BridgeAudioOutput.waveMask(AudioFormat.CHANNEL_OUT_STEREO))
        assertEquals(0x4, BridgeAudioOutput.waveMask(AudioFormat.CHANNEL_OUT_MONO))
        assertEquals(0x3F, BridgeAudioOutput.waveMask(AudioFormat.CHANNEL_OUT_5POINT1))
        // 7.1: front L/R, centre, LFE, back L/R, side L/R.
        assertEquals(0x63F, BridgeAudioOutput.waveMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND))
    }
}
