package com.prism.music

import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioOutputProvider
import com.prism.music.bridge.BridgeAudioOutput
import com.prism.music.bridge.BridgeLibraryProtocol
import com.prism.music.bridge.BridgeLibraryProtocol.Fx
import com.prism.music.bridge.BridgeLink
import com.prism.music.bridge.BridgeProtocol
import com.prism.music.bridge.BridgeRenderTap
import com.prism.music.bridge.FlacTestDecoder
import com.prism.music.bridge.LinkStream
import com.prism.music.bridge.MessageReader
import com.prism.music.bridge.MessageWriter
import com.prism.music.bridge.PcInventory
import com.prism.music.bridge.RenderTrace
import com.prism.music.bridge.TcpConnector
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Render mode on the phone (docs/pc-library-sync.md, "Render streams", 2–3): the tap's pieces (copy, silence, inline),
 * the output's grants and position, and a loopback against a stand-in PC over a played sequence.
 */
class BridgeRenderTapTest {
    private val rate = 44_100
    private val noMetadata = AudioProcessor.StreamMetadata.Builder().build()

    // ---- Messages

    private class Msg(val type: Int, val p: ByteBuffer)

    private fun msg(m: ByteArray) = Msg(m[0].toInt() and 0xFF, ByteBuffer.wrap(m, 5, m.size - 5).slice().order(ByteOrder.LITTLE_ENDIAN))

    private fun ByteBuffer.str(): String = String(ByteArray(short.toInt() and 0xFFFF).also { get(it) }, Charsets.UTF_8)

    /** RSTREAM_PIECE as "kind@at" plus, for a copy, "form/song@source". */
    private fun piece(m: Msg): String {
        val p = m.p.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        p.int
        val at = p.long
        return when (val kind = p.get().toInt()) {
            BridgeLibraryProtocol.PIECE_COPY -> "copy@$at ${p.str()}/${p.str()}@${p.long}"
            BridgeLibraryProtocol.PIECE_SILENCE -> "silence@$at"
            BridgeLibraryProtocol.PIECE_INLINE -> "inline@$at"
            else -> "?$kind@$at"
        }
    }

    private fun streamOf(m: Msg) = m.p.getInt(0)

    // ---- The tap against a recording port

    private class Port(var room: Int = Int.MAX_VALUE, val channels: Int = 2) : RenderTrace.Port {
        override val streamId = 5
        val messages = ArrayList<ByteArray>()
        /** Inline audio: (at, samples). */
        val inline = ArrayList<Pair<Long, ShortArray>>()
        override fun send(message: ByteArray) { messages += message }
        override fun inlineRoom() = room
        override fun inline(at: Long, pcm: ByteBuffer, encoding: Int, frames: Int) {
            val b = pcm.duplicate().order(ByteOrder.nativeOrder())
            inline += at to ShortArray(frames * channels) { b.short }
            if (room != Int.MAX_VALUE) room -= frames
        }
    }

    private fun tap(t: RenderTrace, copyable: (String, String) -> Boolean) = BridgeRenderTap(t, copyable).apply {
        configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
        flush(noMetadata)
    }

    /** [frames] stereo frames, each sample its frame's index from [first] (low 15 bits), so they can be told apart. */
    private fun pcm(frames: Int, first: Int = 0): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) { val v = ((first + i) and 0x3FFF).toShort(); b.putShort(v); b.putShort((-v).toShort()) }
        b.flip()
        return b
    }

    /** The tap passes the sound through untouched and counts it, with or without a stream. */
    @Test fun passesThroughAndCounts() {
        val t = RenderTrace()
        val tap = tap(t) { _, _ -> true }
        val inBuf = pcm(3_000)
        val copy = ByteArray(inBuf.remaining()).also { inBuf.duplicate().get(it) }
        tap.queueInput(inBuf)
        val out = tap.output
        assertArrayEquals(copy, ByteArray(out.remaining()).also { out.get(it) })
        assertEquals(0, inBuf.remaining())
        assertEquals(3_000L, t.tapped)
        val port = Port()
        t.attach(port)
        t.onRun("a", "fa", 0, 1_000)
        tap.queueInput(pcm(1_000)); tap.output
        assertEquals(1_000L, t.streamFrames)
        assertEquals(4_000L, t.tapped)
    }

    /** Copy where the PC holds the form, inline where it doesn't, silence for the shift's, a new copy where the source jumps. */
    @Test fun copyOrInlinePerRun() {
        val t = RenderTrace()
        val port = Port()
        val tap = tap(t) { _, form -> form == "fa" }
        t.attach(port)
        t.onRun("a", "fa", 0, 1_000)
        t.onRun("b", "fb", 0, 1_000)
        t.onSilence(500)
        t.onRun("a", "fa", 5_000, 700)
        t.onRun("a", "fa", 5_700, 300)
        t.onRun("live", "", 0, 200)
        // In buffers that don't line up with the runs.
        tap.queueInput(pcm(1_800)); tap.output
        tap.queueInput(pcm(1_900, 1_800)); tap.output
        assertEquals(
            listOf("copy@0 fa/a@0", "inline@1000", "silence@2000", "copy@2500 fa/a@5000", "inline@3500"),
            port.messages.map { piece(msg(it)) },
        )
        // Inline audio: b's 1000 frames from stream frame 1000 (split where the buffer was), and the live run's 200.
        assertEquals(listOf(1_000L, 1_800L, 3_500L), port.inline.map { it.first })
        assertEquals(1_000, port.inline.take(2).sumOf { it.second.size / 2 })
        assertEquals(1_000.toShort(), port.inline[0].second[0])
        assertEquals(3_500.toShort(), port.inline[2].second[0])
    }

    /** A piece's bytes are exactly BridgeLibraryProtocol's. */
    @Test fun pieceBytes() {
        val t = RenderTrace()
        val port = Port()
        val tap = tap(t) { _, _ -> true }
        t.attach(port)
        tap.queueInput(pcm(100)); tap.output
        t.onRun("song", "form", 4_410, 100)
        tap.queueInput(pcm(100)); tap.output
        assertArrayEquals(BridgeLibraryProtocol.rstreamPieceInline(5, 0), port.messages[0])
        assertArrayEquals(BridgeLibraryProtocol.rstreamPieceCopy(5, 100, "form", "song", 4_410), port.messages[1])
    }

    /** A new stream starts its pieces afresh (a seek): the first frame always says what it is. */
    @Test fun aNewStreamSaysItsFirstPiece() {
        val t = RenderTrace()
        val tap = tap(t) { _, _ -> true }
        val first = Port()
        t.attach(first)
        t.onRun("a", "fa", 0, 1_000)
        tap.queueInput(pcm(1_000)); tap.output
        t.detach(first)
        t.onReset(); tap.flush(noMetadata)
        val second = Port()
        t.attach(second)
        t.onRun("a", "fa", 1_000, 500)
        tap.queueInput(pcm(500)); tap.output
        assertEquals(listOf("copy@0 fa/a@1000"), second.messages.map { piece(msg(it)) })
    }

    /** Inline audio the stream has no room for stays in the input: nothing is passed on that wasn't sent. */
    @Test fun inlineWaitsForRoom() {
        val t = RenderTrace()
        val port = Port(room = 300)
        val tap = tap(t) { _, _ -> false }
        t.attach(port)
        t.onRun("b", "fb", 0, 1_000)
        val inBuf = pcm(1_000)
        tap.queueInput(inBuf)
        assertEquals(300 * 4, tap.output.remaining())
        assertEquals(700 * 4, inBuf.remaining())
        assertEquals(300L, t.streamFrames)
        port.room = Int.MAX_VALUE
        tap.queueInput(inBuf)
        assertEquals(700 * 4, tap.output.remaining())
        assertEquals(listOf(0L, 300L), port.inline.map { it.first })
        assertEquals(listOf("inline@0"), port.messages.map { piece(msg(it)) })
    }

    private class Inner : androidx.media3.common.audio.AudioProcessorChain {
        override fun getAudioProcessors(): Array<AudioProcessor> = emptyArray()
        override fun applyPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) = playbackParameters
        override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = skipSilenceEnabled
        override fun getMediaDuration(playoutDuration: Long) = playoutDuration
        override fun getSkippedOutputFrameCount() = 0L
    }

    /**
     * Media3's silence skipper (episodes) runs after the tap: with it on, a new output takes today's path; coming on
     * while a render stream is attached asks once for the outputs to be made again; without a stream it asks nothing.
     */
    @Test fun episodesUnderTheSkipperTakeTodaysPath() {
        val t = RenderTrace()
        var asked = 0
        t.onSkipper = { asked++ }
        val chain = BridgeRenderTap.Chain(Inner(), t)
        assertTrue(BridgeAudioOutput.renders(t, renderNow = true))
        assertTrue(!BridgeAudioOutput.renders(t, renderNow = false))
        assertTrue(!BridgeAudioOutput.renders(null, renderNow = true))
        // On at open (the episode was current): today's path, nothing to reopen.
        chain.applySkipSilenceEnabled(true)
        assertTrue(!BridgeAudioOutput.renders(t, renderNow = true))
        assertEquals(0, asked)
        // Off again (a song): render streams again.
        chain.applySkipSilenceEnabled(false)
        assertTrue(BridgeAudioOutput.renders(t, renderNow = true))
        // An episode becomes current in a render stream's output: asked once, however often Media3 applies it.
        val port = Port()
        t.attach(port)
        chain.applySkipSilenceEnabled(true)
        chain.applySkipSilenceEnabled(true)
        assertEquals(1, asked)
        assertTrue(!BridgeAudioOutput.renders(t, renderNow = true))
        // Its output gone and made again on today's path: nothing more asked.
        t.detach(port)
        chain.applySkipSilenceEnabled(true)
        assertEquals(1, asked)
    }

    // ---- The output in render mode

    private val config = AudioOutputProvider.OutputConfig.Builder()
        .setEncoding(C.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()

    private fun renderStream(link: BridgeLink = BridgeLink("Test phone", "test"), ahead: Int = rate * 8) =
        LinkStream(link, 1, rate, 2, 16, ahead, 1f, 0, render = true) {}

    /** Everything the stream has for the PC now (its controls in order). */
    private fun LinkStream.controls(): List<Msg> = lock.withLock { generateSequence { takeControl() }.map { msg(it) }.toList() }

    private fun grants(ms: List<Msg>) = ms.filter { it.type == BridgeLibraryProtocol.RSTREAM_GRANT }.map { it.p.getLong(4) }

    /** The PCM is taken as always but only counted: the grant is what the output took, never more, coalesced, and at once at the end. */
    @Test fun grantsFollowWhatWasTaken() {
        val s = renderStream()
        val o = BridgeAudioOutput(s, config, 4, RenderTrace())
        assertTrue(o.write(pcm(4_410), 1, 0))
        assertEquals(listOf(4_410L), grants(s.controls()))
        // Taken again at once: held back (at most every 20 ms) ...
        o.write(pcm(4_410), 1, 0)
        assertTrue(grants(s.controls()).isEmpty())
        // ... and there well within 100 ms.
        Thread.sleep(25)
        assertEquals(listOf(8_820L), grants(s.controls()))
        // Nothing past the room the PC's playing leaves.
        val big = pcm(rate * 9)
        assertTrue(!o.write(big, 1, 0))
        assertEquals(rate * 8L, s.lock.withLock { s.acceptedFrames })
        Thread.sleep(25)
        assertEquals(listOf(rate * 8L), grants(s.controls()))
    }

    /** At the end the last grant goes at once (not held back), then DRAIN once the writer has flushed. */
    @Test fun theLastGrantGoesBeforeTheDrain() {
        val s = renderStream()
        val o = BridgeAudioOutput(s, config, 4, RenderTrace())
        o.write(pcm(100), 1, 0)
        assertEquals(listOf(100L), grants(s.controls()))
        o.write(pcm(100), 1, 0)
        o.stop()
        val end = s.lock.withLock {
            // No DRAIN before the writer has had its last (empty: no inline audio) block.
            assertEquals(listOf(BridgeLibraryProtocol.RSTREAM_GRANT), generateSequence { s.takeControl() }.map { msg(it).type }.toList())
            assertTrue(s.hasAudioToSend(System.nanoTime()))
            assertEquals(0, s.takeBlock(IntArray(8_192), 4_096))
            s.flushed = true
            generateSequence { s.takeControl() }.map { msg(it) }.toList()
        }
        assertEquals(listOf(BridgeProtocol.STREAM_DRAIN), end.map { it.type })
        assertEquals(200L, s.lock.withLock { s.acceptedFrames })
    }

    /** The position is the PC's played frames, as for any stream, never past what was granted. */
    @Test fun positionFromThePcsPlayedFrames() {
        val s = renderStream()
        val o = BridgeAudioOutput(s, config, 4, RenderTrace())
        o.write(pcm(rate), 1, 0)
        o.play()
        assertEquals(0L, o.positionUs)
        s.lock.withLock { s.status(BridgeProtocol.StreamStatus(s.id, rate / 2L, rate.toLong(), BridgeProtocol.STATE_PLAYING, 0), System.nanoTime() - 2_000_000_000L) }
        assertEquals(500_000L, o.positionUs)
        s.lock.withLock { s.status(BridgeProtocol.StreamStatus(s.id, rate.toLong(), rate.toLong(), BridgeProtocol.STATE_ENDED, 0), System.nanoTime()) }
        assertEquals(1_000_000L, o.positionUs)
    }

    /** The live effects that changed go as RSTREAM_FX now (looked at every 100 ms); unchanged ones don't. */
    @Test fun liveEffectsGoNow() {
        val s = renderStream()
        var spatial = 0.5f
        val live = { listOf(Fx.Spatial(spatial), Fx.ChainVolume(1f)) }
        val o = BridgeAudioOutput(s, config, 4, RenderTrace(), live, live())
        o.write(pcm(100), 1, 0)
        assertTrue(s.controls().none { it.type == BridgeLibraryProtocol.RSTREAM_FX })
        spatial = 0f
        Thread.sleep(110)
        o.write(pcm(100), 1, 0)
        val fx = s.controls().filter { it.type == BridgeLibraryProtocol.RSTREAM_FX }.single().p
        fx.int
        assertEquals(BridgeLibraryProtocol.AT_NOW, fx.long)
        assertEquals(1, fx.get().toInt())
        assertEquals(BridgeLibraryProtocol.FX_SPATIAL, fx.get().toInt())
        assertEquals(0f, fx.float)
    }

    /** Inline audio goes as FLAC frames numbered from its pre-Sonic frame, a gap (a copy between) never inside one. */
    @Test fun inlineFramesAreNumberedWhereTheyAre() {
        val s = renderStream()
        val samples = IntArray(4 * 2) { it }
        s.lock.withLock {
            s.pushInline(100, samples, 4)
            s.pushInline(104, samples, 4)
            s.pushInline(500, samples, 4)
        }
        val out = IntArray(4_096 * 2)
        val w = MessageWriter(4_096)
        val firsts = ArrayList<Long>()
        while (true) {
            val n = s.lock.withLock { s.takeBlock(out, 4_096) }
            if (n == 0) break
            assertTrue(s.encodeInline(out, n, w))
            val m = msg(w.bytes.copyOf(w.size))
            assertEquals(BridgeProtocol.STREAM_AUDIO, m.type)
            val first = m.p.getLong(4)
            val f = FlacTestDecoder.decode(w.bytes, 5 + 16, w.size)
            assertEquals(first, f.firstSample)
            assertEquals(n, f.blockSize)
            firsts += first
        }
        assertEquals(listOf(100L, 500L), firsts)
    }

    // ---- Loopback: a stand-in PC over TCP

    private class FakePc : AutoCloseable {
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val port get() = server.localPort
        val got: MutableList<Msg> = Collections.synchronizedList(ArrayList())
        @Volatile var out: OutputStream? = null
        @Volatile var socket: Socket? = null
        private val acceptor = thread(isDaemon = true) {
            try {
                while (true) {
                    val s = server.accept()
                    socket = s
                    out = s.getOutputStream()
                    thread(isDaemon = true) { serve(s) }
                }
            } catch (_: Exception) {
            }
        }

        private fun serve(s: Socket) {
            val reader = MessageReader(s.getInputStream())
            try {
                while (true) {
                    val type = reader.next()
                    val p = reader.last
                    val copy = ByteBuffer.allocate(p.remaining()).order(ByteOrder.LITTLE_ENDIAN)
                    copy.put(p.duplicate()).flip()
                    got += Msg(type, copy)
                    when (type) {
                        // Flags bit 0: it speaks the library messages and render streams.
                        BridgeProtocol.HELLO -> send(
                            MessageWriter().begin(BridgeProtocol.WELCOME).bytes("PRSM".toByteArray()).u16(BridgeProtocol.VERSION).u16(1)
                                .u32(20_000).str("Test PC").str("1.0").finish(),
                        )
                        BridgeProtocol.PING -> send(MessageWriter().begin(BridgeProtocol.PONG).u64(copy.getLong(0)).finish())
                    }
                }
            } catch (_: Exception) {
            }
        }

        fun send(m: MessageWriter) = synchronized(this) { out?.write(m.bytes, 0, m.size); out?.flush() }

        fun of(type: Int) = synchronized(got) { got.filter { it.type == type } }
        fun all() = synchronized(got) { got.toList() }

        override fun close() {
            runCatching { server.close() }
            runCatching { socket?.close() }
        }
    }

    private class Inventory : PcInventory {
        override val libraryId = "lib"
        override val revision = 1L
        val held = setOf("fa")
        val missing: MutableSet<String> = Collections.synchronizedSet(HashSet())
        override fun hasForm(formId: String) = formId in held
        override fun stems(formId: String) = false
        override fun markMissing(formId: String) { missing += formId }
    }

    private val links = ArrayList<BridgeLink>()
    private val pcs = ArrayList<FakePc>()

    @After fun tearDown() {
        links.forEach { it.stop() }
        pcs.forEach { it.close() }
    }

    private fun waitFor(what: String, ms: Long = 5_000, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!ok()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    /**
     * A played sequence end to end: song a (the PC holds it: copied), gapless into song b (it doesn't: inline, as FLAC
     * numbered in pre-Sonic frames), a live effect changing (FX now), a seek (a new render stream, copying a from
     * there), then the PC's RSTREAM_MISS for a: marked, and the stream made again sends it inline. Grants never pass
     * what the output took; DRAIN comes after the last grant.
     */
    @Test fun loopbackOverAPlayedSequence() {
        val pc = FakePc().also { pcs += it }
        val link = BridgeLink("Test phone", "test").also { links += it }
        val inv = Inventory()
        val misses = Collections.synchronizedList(ArrayList<BridgeLibraryProtocol.RstreamMiss>())
        link.on(BridgeLibraryProtocol.RSTREAM_MISS) { p ->
            val m = BridgeLibraryProtocol.readRstreamMiss(p)
            inv.markMissing(m.formId)
            misses += m
        }
        link.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { link.ready.value }
        assertTrue(link.pcLibrary)

        val trace = RenderTrace()
        val tap = tap(trace) { _, form -> inv.hasForm(form) && form !in inv.missing }
        var spatial = 0.75f
        val live = { listOf(Fx.Spatial(spatial), Fx.ChainVolume(1f)) }
        val format = BridgeAudioOutput.Format(16, 2, 4)
        // The player: the edges report a run, the buffer goes through the tap, and what comes out is written.
        fun play(o: BridgeAudioOutput, media: String, form: String, source: Long, frames: Int) {
            var left = frames
            var src = source
            while (left > 0) {
                val n = minOf(left, 4_410)
                trace.onRun(media, form, src, n)
                tap.queueInput(pcm(n, src.toInt()))
                val b = tap.output
                assertTrue(o.write(b, 1, 0))
                left -= n
                src += n
            }
        }

        val o1 = BridgeAudioOutput.openRender(link, config, format, trace, live)!!
        o1.play()
        play(o1, "a", "fa", 0, rate)
        play(o1, "b", "fb", 0, rate / 2)
        spatial = 0.25f
        Thread.sleep(110)
        play(o1, "b", "fb", rate / 2L, 441)
        waitFor("first open") { pc.of(BridgeLibraryProtocol.RSTREAM_OPEN).size == 1 }
        val id1 = pc.of(BridgeLibraryProtocol.RSTREAM_OPEN).single().p.getInt(0)
        fun audio(id: Int) = pc.of(BridgeProtocol.STREAM_AUDIO).filter { streamOf(it) == id }
        // Everything inline sent before the seek (what isn't is dropped with the stream, as today's are).
        waitFor("b's audio") { audio(id1).sumOf { it.p.getInt(12).toLong() } == rate / 2L + 441 }

        // A seek: the output goes, the chain is flushed (the edges first), a new output opens.
        o1.release()
        trace.onReset(); tap.flush(noMetadata)
        val o2 = BridgeAudioOutput.openRender(link, config, format, trace, live)!!
        play(o2, "a", "fa", 2L * rate, rate / 2)
        waitFor("second open") { pc.of(BridgeLibraryProtocol.RSTREAM_OPEN).size == 2 }
        val id2 = pc.of(BridgeLibraryProtocol.RSTREAM_OPEN)[1].p.getInt(0)

        // The PC can't copy a after all.
        pc.send(MessageWriter().begin(BridgeLibraryProtocol.RSTREAM_MISS).u32(id2).str("fa").u8(BridgeLibraryProtocol.MISS_CANT_DECODE).finish())
        waitFor("miss") { misses.isNotEmpty() }
        assertEquals(BridgeLibraryProtocol.RstreamMiss(id2, "fa", BridgeLibraryProtocol.MISS_CANT_DECODE), misses.single())
        // The phone seeks to where it is: a new stream, a inline from there.
        o2.release()
        trace.onReset(); tap.flush(noMetadata)
        val o3 = BridgeAudioOutput.openRender(link, config, format, trace, live)!!
        play(o3, "a", "fa", 2L * rate + rate / 2, rate / 4)
        o3.stop()
        waitFor("drain") { pc.of(BridgeProtocol.STREAM_DRAIN).isNotEmpty() }
        val id3 = pc.of(BridgeLibraryProtocol.RSTREAM_OPEN)[2].p.getInt(0)

        val all = pc.all()
        fun pieces(id: Int) = all.filter { it.type == BridgeLibraryProtocol.RSTREAM_PIECE && streamOf(it) == id }.map { piece(it) }
        assertEquals(listOf("copy@0 fa/a@0", "inline@$rate"), pieces(id1))
        assertEquals(listOf("copy@0 fa/a@${2 * rate}"), pieces(id2))
        assertEquals(listOf("inline@0"), pieces(id3))

        // The first OPEN carries the live effects at frame 0: two parameters, spatial 0.75 first.
        val open = pc.of(BridgeLibraryProtocol.RSTREAM_OPEN)[0].p.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        open.position(4 + 4 + 1 + 4 + 4 + 4)
        assertEquals(250, open.getInt(4 + 4 + 1 + 4))
        assertEquals(2, open.get().toInt())
        assertEquals(BridgeLibraryProtocol.FX_SPATIAL, open.get().toInt())
        assertEquals(0.75f, open.float)

        // The spatial change went as FX now on the first stream.
        val fx = all.filter { it.type == BridgeLibraryProtocol.RSTREAM_FX && streamOf(it) == id1 }
        assertEquals(1, fx.size)
        val f = fx[0].p.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        f.int
        assertEquals(BridgeLibraryProtocol.AT_NOW, f.long)

        // Inline audio: stream 1's from frame 44100 on, contiguous, each sample as the tap saw it (b's own frame numbers).
        var next = rate.toLong()
        for (m in audio(id1)) {
            val p = m.p.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            p.int
            assertEquals(next, p.long)
            val n = p.int
            val bytes = ByteArray(p.remaining()).also { p.get(it) }
            val frame = FlacTestDecoder.decode(bytes)
            assertEquals(next, frame.firstSample)
            val bFrame = (next - rate).toInt()
            assertEquals((bFrame and 0x3FFF), frame.samples[0])
            next += n
        }
        assertTrue("stream 1's inline audio: up to $next", next >= rate + rate / 2L)
        assertTrue(audio(id2).isEmpty())
        assertEquals(rate / 4L, audio(id3).sumOf { it.p.getInt(12).toLong() })

        // Grants: rising, never past what the output took; the last stream's last one before its DRAIN, all of it.
        for (id in listOf(id1, id2, id3)) {
            val g = all.filter { it.type == BridgeLibraryProtocol.RSTREAM_GRANT && streamOf(it) == id }.map { it.p.getLong(4) }
            assertEquals(g.sorted(), g)
            assertTrue(g.isNotEmpty())
        }
        val g1 = all.filter { it.type == BridgeLibraryProtocol.RSTREAM_GRANT && streamOf(it) == id1 }.map { it.p.getLong(4) }
        assertTrue(g1.last() <= rate + rate / 2L + 441)
        val types3 = all.filter { it.type in setOf(BridgeLibraryProtocol.RSTREAM_GRANT, BridgeProtocol.STREAM_DRAIN) && streamOf(it) == id3 }
        assertEquals(BridgeProtocol.STREAM_DRAIN, types3.last().type)
        assertEquals(rate / 4L, types3[types3.size - 2].p.getLong(4))
        // A render stream's OPEN, never a STREAM_OPEN.
        assertNull(pc.of(BridgeProtocol.STREAM_OPEN).firstOrNull())
    }
}
