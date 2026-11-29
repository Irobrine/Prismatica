package com.prism.music

import com.prism.music.playback.CodecLoop
import com.prism.music.playback.MixTempo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scans' decode pump ([CodecLoop]) against a made-up codec, beside the one-frame-at-a-time loop it replaced: the
 * same outputs in the same order, the same stops (end of stream, a cut-off, nothing coming after the end), in less
 * time. And the rules an eager walk goes by: its priority, its width, and the heap an extra place needs.
 */
class MixTempoSpeedTest {
    /**
     * A codec in another process, on a clock of ticks (a tick is a millisecond): [inSlots] input buffers, [outSlots]
     * output buffers, [cost] ticks to decode a frame, working only while time passes (a wait, or the caller's own work
     * on an output: [work]). A packet of [FORMAT] has its output preceded by a format change, as the first output is.
     */
    private class FakeCodec(
        val inSlots: Int = 4, val outSlots: Int = 4, val cost: Int = 3, val dropEos: Boolean = false,
    ) {
        var now = 0L
        var waits = 0
        /** Whether the last output dequeue was one that waited (what an idle stop must follow). */
        var lastOutputWaited = false
        private val freeIn = ArrayDeque((0 until inSlots).toList())
        private val pending = ArrayDeque<Pair<Int, Int?>>() // input index, packet (null: end of stream)
        private val ready = ArrayDeque<Int>() // output codes in order: indices, or FORMAT_CHANGED
        private val payload = HashMap<Int, Int?>()
        private val freeOut = ArrayDeque((0 until outSlots).toList())
        private var progress = 0
        private var formatSent = false
        var eosIndex = -1

        fun dequeueInput(timeoutUs: Long): Int {
            var left = timeoutUs / 1000
            while (freeIn.isEmpty() && left-- > 0) { tick(); waits++ }
            return freeIn.removeFirstOrNull() ?: TRY_AGAIN
        }

        fun queue(index: Int, packet: Int?) { pending.addLast(index to packet) }

        fun dequeueOutput(timeoutUs: Long): Int {
            lastOutputWaited = timeoutUs > 0
            var left = timeoutUs / 1000
            if (timeoutUs > 0) waits++
            while (ready.isEmpty() && left-- > 0) tick()
            return ready.removeFirstOrNull() ?: TRY_AGAIN
        }

        fun payloadOf(index: Int) = payload[index]
        fun release(index: Int) { payload.remove(index); freeOut.addLast(index) }

        /** The caller's own work on an output, while the codec goes on. */
        fun work(ticks: Int) = repeat(ticks) { tick() }

        private fun tick() {
            now++
            if (pending.isEmpty() || freeOut.isEmpty()) return
            if (++progress < cost) return
            progress = 0
            val (inIndex, packet) = pending.removeFirst()
            freeIn.addLast(inIndex)
            if (packet == null && dropEos) return
            if (!formatSent || packet == FORMAT) { ready.addLast(FORMAT_CHANGED); formatSent = true }
            val out = freeOut.removeFirst()
            payload[out] = packet
            if (packet == null) eosIndex = out
            ready.addLast(out)
        }
    }

    private fun packets(n: Int) = (1..n).map { if (it == n / 2) FORMAT else it }

    /** The new pump, as [MixTempo]'s decode drives it; what it heard, in order. */
    private fun pumped(codec: FakeCodec, source: List<Int>, work: Int = 3, stopAfter: Int = Int.MAX_VALUE, onIdle: () -> Unit = {}): List<String> {
        val heard = ArrayList<String>()
        val input = source.iterator()
        var count = 0
        CodecLoop.run(
            dequeueInput = codec::dequeueInput,
            feed = { i -> if (input.hasNext()) { codec.queue(i, input.next()); false } else { codec.queue(i, null); true } },
            dequeueOutput = codec::dequeueOutput,
            idle = { onIdle(); count > 0 },
            ease = {},
        ) { o ->
            when {
                o == FORMAT_CHANGED -> { heard += "format"; false }
                o >= 0 -> {
                    val p = codec.payloadOf(o)
                    if (p != null) { heard += "p$p"; count++; codec.work(work) }
                    val eos = o == codec.eosIndex
                    codec.release(o)
                    eos || count >= stopAfter
                }
                else -> false
            }
        }
        return heard
    }

    /** The loop before 1.9 (one input, then a wait for one output), on the same codec. */
    private fun lockstep(codec: FakeCodec, source: List<Int>, work: Int = 3, stopAfter: Int = Int.MAX_VALUE): List<String> {
        val heard = ArrayList<String>()
        val input = source.iterator()
        var count = 0
        var inputDone = false
        while (true) {
            if (!inputDone) {
                val i = codec.dequeueInput(5_000)
                if (i >= 0) {
                    if (input.hasNext()) codec.queue(i, input.next()) else { codec.queue(i, null); inputDone = true }
                }
            }
            val o = codec.dequeueOutput(5_000)
            if (o == FORMAT_CHANGED) heard += "format"
            else if (o >= 0) {
                val p = codec.payloadOf(o)
                if (p != null) { heard += "p$p"; count++; codec.work(work) }
                val eos = o == codec.eosIndex
                codec.release(o)
                if (eos) break
                if (count >= stopAfter) break
            } else if (inputDone && o == TRY_AGAIN && count > 0) break
        }
        return heard
    }

    @Test fun theOutputsAreTheSameAndInTheSameOrderAsTheOldLoops() {
        val source = packets(200)
        val old = FakeCodec()
        val new = FakeCodec()
        val before = lockstep(old, source)
        val after = pumped(new, source)
        val expected = listOf("format") + source.flatMap { if (it == FORMAT) listOf("format", "p$it") else listOf("p$it") }
        assertEquals(expected, before)
        assertEquals(before, after)
        // The same calls in the same order: the same time on the same codec.
        assertEquals(old.now, new.now)
    }

    @Test fun theSameOutputsWhateverTheCodecsBuffersAndPace() {
        // Frames that decode within a wait (5 ticks), as a real decoder's do: a slower one could see both loops' "nothing
        // came after the end" stop early, each at its own moment, as the old loop already could.
        for (inSlots in listOf(1, 2, 8)) for (outSlots in listOf(1, 3)) for (cost in listOf(1, 2, 4)) for (work in listOf(0, 2, 7)) {
            val source = packets(60)
            val before = lockstep(FakeCodec(inSlots, outSlots, cost), source, work)
            val after = pumped(FakeCodec(inSlots, outSlots, cost), source, work)
            assertEquals("in $inSlots out $outSlots cost $cost work $work", before, after)
        }
    }

    @Test fun aCutOffStopsAtTheSameOutput() {
        val source = packets(100)
        val before = lockstep(FakeCodec(), source, stopAfter = 37)
        val after = pumped(FakeCodec(), source, stopAfter = 37)
        assertEquals(before, after)
        assertEquals(37, after.count { it.startsWith("p") })
    }

    @Test fun nothingComingAfterTheEndStopsOnlyAfterAWaitThatBroughtNothing() {
        // A codec that never says the stream ended: the decode ends on a wait that times out, with every frame heard.
        val codec = FakeCodec(dropEos = true)
        var idleAfterNonWaiting = 0
        val after = pumped(codec, packets(50), onIdle = { if (!codec.lastOutputWaited) idleAfterNonWaiting++ })
        assertEquals(lockstep(FakeCodec(dropEos = true), packets(50)), after)
        assertEquals(0, idleAfterNonWaiting)
    }

    @Test fun anEagerWalkRunsAtDefaultPriorityOnlyWithNothingPlayingAndThePhoneNotTooHot() {
        val default = android.os.Process.THREAD_PRIORITY_DEFAULT
        val background = android.os.Process.THREAD_PRIORITY_BACKGROUND
        assertEquals(default, MixTempo.scanThreadPriorityOf(eager = true, busy = false, thermalStatus = null))
        assertEquals(default, MixTempo.scanThreadPriorityOf(eager = true, busy = false, thermalStatus = 2)) // moderate
        assertEquals(background, MixTempo.scanThreadPriorityOf(eager = true, busy = false, thermalStatus = MixTempo.THERMAL_SEVERE))
        assertEquals(background, MixTempo.scanThreadPriorityOf(eager = true, busy = true, thermalStatus = 0))
        assertEquals(background, MixTempo.scanThreadPriorityOf(eager = false, busy = false, thermalStatus = 0))
    }

    @Test fun aWalksWidthFollowsTheHeapTheCoresAndTheHeat() {
        val mb = MixTempo.MB
        // Every core but two with the room (six on eight cores, measured best there), between two and eight; four at most
        // once the phone is moderately hot.
        assertEquals(6, MixTempo.walkWidthOf(512 * mb, 380 * mb, cores = 8, thermalStatus = 0))
        assertEquals(6, MixTempo.walkWidthOf(512 * mb, 300 * mb, cores = 8, thermalStatus = 1))
        assertEquals(4, MixTempo.walkWidthOf(512 * mb, 380 * mb, cores = 6, thermalStatus = 0))
        assertEquals(8, MixTempo.walkWidthOf(512 * mb, 380 * mb, cores = 10, thermalStatus = 0))
        assertEquals("never past eight", 8, MixTempo.walkWidthOf(1024 * mb, 800 * mb, cores = 16, thermalStatus = 0))
        assertEquals(4, MixTempo.walkWidthOf(512 * mb, 380 * mb, cores = 8, thermalStatus = MixTempo.THERMAL_MODERATE))
        assertEquals(4, MixTempo.walkWidthOf(512 * mb, 380 * mb, cores = 6, thermalStatus = MixTempo.THERMAL_MODERATE))
        assertEquals(3, MixTempo.walkWidthOf(512 * mb, 200 * mb, cores = 8, thermalStatus = null))
        assertEquals(3, MixTempo.walkWidthOf(384 * mb, 300 * mb, cores = 6, thermalStatus = 2))
        assertEquals(2, MixTempo.walkWidthOf(256 * mb, 200 * mb, cores = 8, thermalStatus = 0))
        assertEquals(2, MixTempo.walkWidthOf(512 * mb, 150 * mb, cores = 8, thermalStatus = 0))
        assertEquals(1, MixTempo.walkWidthOf(512 * mb, 300 * mb, cores = 8, thermalStatus = MixTempo.THERMAL_SEVERE))
    }

    @Test fun anExtraPlaceNeedsRoomForOneMoreSongBesideThoseRunning() {
        val mb = MixTempo.MB
        assertTrue(MixTempo.extraFits(144 * mb, running = 2))
        assertFalse(MixTempo.extraFits(143 * mb, running = 2))
        assertTrue(MixTempo.extraFits(184 * mb, running = 3))
        assertFalse(MixTempo.extraFits(150 * mb, running = 3))
    }

    private companion object {
        const val TRY_AGAIN = -1
        const val FORMAT_CHANGED = -2
        /** A packet whose output comes after a format change. */
        const val FORMAT = 1_000
    }
}
