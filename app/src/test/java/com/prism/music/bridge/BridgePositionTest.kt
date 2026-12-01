package com.prism.music.bridge

import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioOutputProvider
import com.prism.music.data.prefs.EqSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bridge output's position (the PC's), and the effects' pass-through when they're not wanted. */
class BridgePositionTest {
    private val rate = 48_000
    private val link = BridgeLink("Test phone", "test")
    private val config = AudioOutputProvider.OutputConfig.Builder()
        .setEncoding(C.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()

    private fun stream() = LinkStream(link, 1, rate, 2, 16, rate * 8, 1f) {}
    private fun output(s: LinkStream) = BridgeAudioOutput(s, config, 4)

    private fun pcm(frames: Int): ByteBuffer =
        ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder()).also { b -> repeat(frames * 2) { b.putShort(it.toShort()) }; b.flip() }

    private fun LinkStream.report(played: Long, received: Long, state: Int, at: Long = System.nanoTime()) =
        lock.withLock { status(BridgeProtocol.StreamStatus(id, played, received, state, 0), at) }

    /** Before the PC reports anything the position is 0, however much was written. */
    @Test fun nothingPlayedUntilThePcSaysSo() {
        val s = stream()
        val o = output(s)
        assertTrue(o.write(pcm(4_800), 1, 0))
        o.play()
        assertEquals(0, o.positionUs)
    }

    /** What the PC reports, in microseconds, and a little more between reports while it plays. */
    @Test fun followsThePcAndMovesOnBetweenReports() {
        val s = stream()
        val o = output(s)
        o.write(pcm(48_000), 1, 0)
        o.play()
        s.report(played = 24_000, received = 48_000, state = BridgeProtocol.STATE_PLAYING, at = System.nanoTime() - 100_000_000)
        val p = o.positionUs
        // 0.5 s played, reported 100 ms ago: about 0.6 s now.
        assertTrue("$p", p in 590_000L..650_000L)
    }

    /** Never past what the PC has received (nor written), even with a report going stale-but-fresh. */
    @Test fun neverPastWhatThePcHas() {
        val s = stream()
        val o = output(s)
        o.write(pcm(48_000), 1, 0)
        o.play()
        s.report(played = 47_000, received = 47_500, state = BridgeProtocol.STATE_PLAYING, at = System.nanoTime() - 400_000_000)
        assertEquals(47_500L * 1_000_000 / rate, o.positionUs)
    }

    /** Once reports stop coming (a link going down), the position stays at the last confirmed place. */
    @Test fun freezesWhenReportsStop() {
        val s = stream()
        val o = output(s)
        o.write(pcm(48_000), 1, 0)
        o.play()
        s.report(played = 12_000, received = 48_000, state = BridgeProtocol.STATE_PLAYING, at = System.nanoTime() - 2_000_000_000)
        assertEquals(250_000L, o.positionUs)
    }

    /** Paused, or the PC rebuffering: no moving on. A lower report later doesn't take the position back. */
    @Test fun noExtrapolationWhenNotPlayingAndNeverBackwards() {
        val s = stream()
        val o = output(s)
        o.write(pcm(48_000), 1, 0)
        o.play()
        s.report(played = 24_000, received = 48_000, state = BridgeProtocol.STATE_PLAYING, at = System.nanoTime() - 200_000_000)
        val ahead = o.positionUs
        assertTrue(ahead > 500_000)
        s.report(played = 24_100, received = 48_000, state = BridgeProtocol.STATE_STARVED)
        assertEquals("held, not back", ahead, o.positionUs)
        o.pause()
        s.report(played = 40_000, received = 48_000, state = BridgeProtocol.STATE_PLAYING)
        assertEquals(40_000L * 1_000_000 / rate, o.positionUs)
    }

    /** Only as much as the PC may have ahead is taken; the rest waits (write returns false, keeping its place). */
    @Test fun writeTakesOnlyWhatFits() {
        val s = LinkStream(link, 1, rate, 2, 16, 1_000, 1f) {}
        val o = output(s)
        val b = pcm(1_500)
        assertFalse(o.write(b, 1, 0))
        assertEquals(500 * 4, b.remaining())
        s.report(played = 600, received = 1_000, state = BridgeProtocol.STATE_PLAYING)
        assertTrue(o.write(b, 1, 0))
    }

    /** A parked output (the link just gone) takes nothing and stays at 0. */
    @Test fun aParkedOutputWaits() {
        val o = BridgeAudioOutput.parked(link, config, BridgeAudioOutput.Format.of(config)!!)
        o.play()
        assertFalse(o.write(pcm(100), 1, 0))
        assertEquals(0, o.positionUs)
    }

    private fun effects(routing: Boolean, eq: EqSettings): BridgeEffectsProcessor =
        BridgeEffectsProcessor({ routing }, { eq }).apply {
            configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
            flush()
        }

    private fun run(p: BridgeEffectsProcessor, input: ShortArray): ShortArray {
        val b = ByteBuffer.allocateDirect(input.size * 2).order(ByteOrder.nativeOrder())
        input.forEach { b.putShort(it) }
        b.flip()
        p.queueInput(b)
        val out = p.output
        return ShortArray(out.remaining() / 2) { out.short }
    }

    private val loudEq = EqSettings(enabled = true, bands = List(10) { if (it == 0) 6f else 0f }, preampDb = 3f, bassBoost = 500)
    private val music = ShortArray(2_000) { (8_000 * Math.sin(it * 0.05)).toInt().toShort() }

    /** Playing on the phone, the bridge's effects leave the sound exactly as it is (Android's effects do the work). */
    @Test fun effectsPassThroughWhenNotRouting() {
        assertTrue(music.contentEquals(run(effects(routing = false, eq = loudEq), music)))
    }

    /** Routing to the PC with a flat or off equalizer: untouched too. */
    @Test fun effectsPassThroughWhenNothingIsAsked() {
        assertTrue(music.contentEquals(run(effects(routing = true, eq = EqSettings(enabled = true)), music)))
        assertTrue(music.contentEquals(run(effects(routing = true, eq = loudEq.copy(enabled = false)), music)))
    }

    /** Routing with an equalizer: changed, and the limiter (−1 dBFS, 10:1) keeps a boosted loud signal from clipping. */
    @Test fun effectsApplyAndLimitWhenRouting() {
        val out = run(effects(routing = true, eq = loudEq), music)
        assertFalse(music.contentEquals(out))
        val loud = ShortArray(4_800) { (20_000 * Math.sin(it * 0.01)).toInt().toShort() }
        val limited = run(effects(routing = true, eq = loudEq), loud)
        val peak = limited.drop(480).maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("peak $peak", peak < 32_767)
    }
}
