package com.prism.music.playback

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class HiResNormalizerTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Before fun quiet() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(400))
    }

    private class RecordingSink(inner: AudioSink) : ForwardingAudioSink(inner) {
        val configs = mutableListOf<AudioSink.AudioSinkConfig>()
        val received = mutableListOf<Float>()
        val received16 = mutableListOf<Short>()
        var maxBytesPerCall: Int = Int.MAX_VALUE
        var endedCalls = 0

        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
            configs += audioSinkConfig
            super.configure(audioSinkConfig)
        }

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            val enc = configs.lastOrNull()?.format?.pcmEncoding ?: C.ENCODING_PCM_16BIT
            val take = minOf(buffer.remaining(), maxBytesPerCall)
            val slice = buffer.slice().order(buffer.order())
            slice.limit(take)
            when (enc) {
                C.ENCODING_PCM_FLOAT -> while (slice.remaining() >= 4) received += slice.float
                C.ENCODING_PCM_16BIT -> while (slice.remaining() >= 2) received16 += slice.short
            }
            buffer.position(buffer.position() + take)
            return !buffer.hasRemaining()
        }

        override fun playToEndOfStream() {
            endedCalls++
            super.playToEndOfStream()
        }
    }

    private fun pcm(encoding: Int, rate: Int = 48_000): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(encoding)
        .setChannelCount(2)
        .setSampleRate(rate)
        .build()

    private fun toneFloat(frames: Int, amplitude: Float = 0.8f, rate: Int = 48_000): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 8).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val v = (sin(2 * PI * 440.0 * i / rate) * amplitude).toFloat()
            b.putFloat(v)
            b.putFloat(v)
        }
        b.flip()
        return b
    }

    private fun tone24(frames: Int, amplitude: Double = 0.8, rate: Int = 48_000): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 6).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = (sin(2 * PI * 440.0 * i / rate) * amplitude * 8_388_607).roundToInt()
            repeat(2) {
                b.put(v.toByte())
                b.put((v shr 8).toByte())
                b.put((v shr 16).toByte())
            }
        }
        b.flip()
        return b
    }

    private fun tone16(frames: Int, amplitude: Double = 0.8, rate: Int = 48_000): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val v = (sin(2 * PI * 440.0 * i / rate) * amplitude * Short.MAX_VALUE).roundToInt().toShort()
            b.putShort(v)
            b.putShort(v)
        }
        b.flip()
        return b
    }

    private fun playAll(sink: AudioSink, buffer: ByteBuffer, startUs: Long = 0) {
        sink.play()
        var tries = 0
        while (!sink.handleBuffer(buffer, startUs, 1)) {
            check(++tries < 500) { "sink did not drain buffer" }
        }
    }

    @Test fun floatPcmWithLosslessOnIsNormalized() {
        val inner = DefaultAudioSink.Builder(context).setEnableFloatOutput(true).build()
        val recorder = RecordingSink(inner)
        val normalizer = NormalizerProcessor()
        normalizer.setGainDb(-6.0206f, glideSec = 0.01f)
        val sink = VisualizerSink(recorder, floatOutput = true, normalizer = normalizer)

        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_FLOAT)).build())
        playAll(sink, toneFloat(2400, amplitude = 0.8f))

        assertEquals(C.ENCODING_PCM_FLOAT, recorder.configs.last().format.pcmEncoding)
        val peak = recorder.received.maxOf { abs(it) }
        assertEquals(0.8f * 10f.pow(-6.0206f / 20f), peak, 0.03f)
        sink.reset()
    }

    @Test fun songGainDbAppliesFromSampleZeroOnConfigure() {
        val inner = DefaultAudioSink.Builder(context).setEnableFloatOutput(true).build()
        val recorder = RecordingSink(inner)
        val normalizer = NormalizerProcessor().apply {
            songGainDb = { item, _ -> if (item.mediaId == "local:flac1") -12.0412f else 0f }
        }
        val sink = VisualizerSink(recorder, floatOutput = true, normalizer = normalizer)

        val item = MediaItem.Builder().setMediaId("local:flac1").build()
        val timeline = object : Timeline() {
            override fun getWindowCount() = 1
            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long) =
                window.set(0, item, null, 0, 0, 0, true, false, null, 0, 1_000_000, 0, 0, 0)
            override fun getPeriodCount() = 1
            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean) =
                period.set("id", "uid1", 0, 1_000_000, 0)
            override fun getIndexOfPeriod(uid: Any) = if (uid == "uid1") 0 else C.INDEX_UNSET
            override fun getUidOfPeriod(periodIndex: Int) = "uid1"
        }
        val config = AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_FLOAT))
            .setTimeline(timeline)
            .setMediaPeriodId(MediaSource.MediaPeriodId("uid1"))
            .build()

        sink.configure(config)
        playAll(sink, toneFloat(1000, amplitude = 0.8f))

        val peak = recorder.received.maxOf { abs(it) }
        assertEquals(0.2f, peak, 0.02f)
        sink.reset()
    }

    @Test fun twentyFourBitPcmConvertsNormalizesAndFeedsVisualizer() {
        val inner = DefaultAudioSink.Builder(context).setEnableFloatOutput(true).build()
        val recorder = RecordingSink(inner)
        val normalizer = NormalizerProcessor()
        normalizer.setGainDb(-6.0206f, glideSec = 0.01f)
        val sink = VisualizerSink(recorder, floatOutput = true, normalizer = normalizer)

        VisualizerTap.listen()
        try {
            sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_24BIT)).build())
            val before = VisualizerTap.framesHeard
            playAll(sink, tone24(2400, amplitude = 0.8))

            assertEquals(C.ENCODING_PCM_FLOAT, recorder.configs.last().format.pcmEncoding)
            assertEquals(4800, recorder.received.size)
            val peak = recorder.received.maxOf { abs(it) }
            assertEquals(0.4f, peak, 0.03f)
            assertEquals(2400L, VisualizerTap.framesHeard - before)
            assertEquals(48_000, VisualizerTap.sampleRate)
        } finally {
            VisualizerTap.stop()
            sink.reset()
        }
    }

    @Test fun partialWritesDoNotDoubleProcessOrDoubleCountVisualizerFrames() {
        val inner = DefaultAudioSink.Builder(context).setEnableFloatOutput(true).build()
        val recorder = RecordingSink(inner).apply { maxBytesPerCall = 128 }
        val normalizer = NormalizerProcessor()
        normalizer.setGainDb(-6.0206f, glideSec = 0.01f)
        val sink = VisualizerSink(recorder, floatOutput = true, normalizer = normalizer)

        VisualizerTap.listen()
        try {
            sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_FLOAT)).build())
            val before = VisualizerTap.framesHeard
            playAll(sink, toneFloat(1000, amplitude = 0.8f))

            assertEquals(2000, recorder.received.size)
            val peak = recorder.received.maxOf { abs(it) }
            assertEquals(0.4f, peak, 0.02f)
            assertEquals(1000L, VisualizerTap.framesHeard - before)
        } finally {
            VisualizerTap.stop()
            sink.reset()
        }
    }

    @Test fun switchingBetweenFloatAnd16BitResetsHiResNormalizerCleanly() {
        val inner = DefaultAudioSink.Builder(context).setEnableFloatOutput(true).build()
        val recorder = RecordingSink(inner)
        val normalizer = NormalizerProcessor()
        normalizer.setGainDb(-6.0206f, glideSec = 0.01f)
        val sink = VisualizerSink(recorder, floatOutput = true, normalizer = normalizer)

        // 1. Float hi-res track -> normalized by VisualizerSink
        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_FLOAT)).build())
        playAll(sink, toneFloat(500, amplitude = 0.8f))
        assertEquals(0.4f, recorder.received.maxOf { abs(it) }, 0.02f)

        // 2. 16-bit track -> forwarded untouched by VisualizerSink
        recorder.received16.clear()
        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_16BIT)).build())
        playAll(sink, tone16(500, amplitude = 0.8))
        val peak16 = recorder.received16.maxOf { abs(it.toInt()) } / 32768f
        assertEquals(0.8f, peak16, 0.02f)

        // 3. Back to float hi-res -> normalized again
        recorder.received.clear()
        normalizer.setGainDb(-6.0206f, glideSec = 0.01f)
        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_FLOAT)).build())
        playAll(sink, toneFloat(500, amplitude = 0.8f))
        assertEquals(0.4f, recorder.received.maxOf { abs(it) }, 0.02f)
        sink.reset()
    }

    @Test fun flushClearsPendingAndPlayToEndOfStreamDrainsPendingFirst() {
        val inner = DefaultAudioSink.Builder(context).setEnableFloatOutput(true).build()
        val recorder = RecordingSink(inner).apply { maxBytesPerCall = 64 }
        val normalizer = NormalizerProcessor()
        normalizer.setGainDb(-6.0206f, glideSec = 0.01f)
        val sink = VisualizerSink(recorder, floatOutput = true, normalizer = normalizer)

        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_FLOAT)).build())
        sink.play()
        assertFalse(sink.handleBuffer(toneFloat(200, amplitude = 0.8f), 0, 1))
        assertTrue(sink.hasPendingData())

        sink.playToEndOfStream()
        assertEquals(0, recorder.endedCalls)
        assertTrue(sink.hasPendingData())

        while (!sink.isEnded) {
            // drains pending
        }
        assertEquals(1, recorder.endedCalls)
        assertEquals(400, recorder.received.size)

        // Now verify flush drops unconsumed pending buffer
        assertFalse(sink.handleBuffer(toneFloat(200, amplitude = 0.8f), 0, 1))
        assertTrue(sink.hasPendingData())
        sink.flush()
        assertFalse(sink.hasPendingData())
        sink.reset()
    }
}
