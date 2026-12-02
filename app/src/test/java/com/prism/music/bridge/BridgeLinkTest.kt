package com.prism.music.bridge

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bridge's connection against a stand-in for Prismatica Bridge on loopback TCP (the transport is only a byte
 * stream, so this is the same code path as Bluetooth past the socket). Also writes the phone's side of a session to
 * app/build/bridge-capture, which the PC app's CaptureReplayTest decodes with its own FLAC decoder.
 */
class BridgeLinkTest {
    /** A message the fake PC got. */
    private class Msg(val type: Int, val payload: ByteBuffer)

    /** Prismatica Bridge, as far as the phone can tell: greets, records what comes, answers PINGs, sends what it's told. */
    private class FakePc(val greet: Boolean = true) : AutoCloseable {
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val port get() = server.localPort
        val got: MutableList<Msg> = Collections.synchronizedList(ArrayList())
        val capture = ByteArrayOutputStream()
        @Volatile var out: OutputStream? = null
        @Volatile var socket: Socket? = null
        @Volatile var connections = 0
        private val acceptor = thread(isDaemon = true) {
            try {
                while (true) {
                    val s = server.accept()
                    connections++
                    socket = s
                    out = s.getOutputStream()
                    thread(isDaemon = true) { serve(s) }
                }
            } catch (_: Exception) {
            }
        }

        private fun serve(s: Socket) {
            val input = RecordingStream(s.getInputStream(), capture)
            val reader = MessageReader(input)
            try {
                while (true) {
                    val type = reader.next()
                    val p = reader.last
                    val copy = ByteBuffer.allocate(p.remaining()).order(ByteOrder.LITTLE_ENDIAN)
                    copy.put(p.duplicate()).flip()
                    got += Msg(type, copy)
                    when (type) {
                        BridgeProtocol.HELLO -> if (greet) {
                            send(MessageWriter().begin(BridgeProtocol.WELCOME).bytes("PRSM".toByteArray()).u16(1).u16(0).u32(20_000).str("Test PC").str("1.0").finish())
                            send(MessageWriter().begin(BridgeProtocol.OUTPUT).str("Speakers").u32(48_000).u16(2).u16(32).finish())
                        }
                        BridgeProtocol.PING -> send(MessageWriter().begin(BridgeProtocol.PONG).u64(copy.getLong(0)).finish())
                    }
                }
            } catch (_: Exception) {
            }
        }

        fun send(m: MessageWriter) = synchronized(this) { out?.write(m.bytes, 0, m.size); out?.flush() }

        fun status(id: Int, played: Long, received: Long, state: Int) =
            send(MessageWriter().begin(BridgeProtocol.STATUS).u32(1).u32(id).u64(played).u64(received).u8(state).u32(0).finish())

        fun dropConnection() = runCatching { socket?.close() }

        fun types() = synchronized(got) { got.map { it.type } }
        fun of(type: Int) = synchronized(got) { got.filter { it.type == type } }

        override fun close() {
            runCatching { server.close() }
            dropConnection()
        }
    }

    private class RecordingStream(private val inner: InputStream, private val to: ByteArrayOutputStream) : InputStream() {
        override fun read(): Int = inner.read().also { if (it >= 0) synchronized(to) { to.write(it) } }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            inner.read(b, off, len).also { if (it > 0) synchronized(to) { to.write(b, off, it) } }
    }

    private val links = ArrayList<BridgeLink>()
    private val pcs = ArrayList<FakePc>()

    @After fun tearDown() {
        links.forEach { it.stop() }
        pcs.forEach { it.close() }
    }

    private fun pc(greet: Boolean = true) = FakePc(greet).also { pcs += it }
    private fun link() = BridgeLink("Test phone", "test").also { links += it }

    private fun waitFor(what: String, ms: Long = 5_000, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!ok()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    /** The phone says HELLO, the PC's WELCOME makes the link ready, and its OUTPUT is shown. */
    @Test fun connectsAndGreets() {
        val pc = pc()
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        val hello = pc.of(BridgeProtocol.HELLO).single().payload
        assertEquals("PRSM", String(ByteArray(4).also { hello.get(it) }))
        assertEquals(BridgeProtocol.VERSION, hello.short.toInt())
        waitFor("output") { (l.state.value as? BridgeLink.State.Connected)?.output != null }
        val s = l.state.value as BridgeLink.State.Connected
        assertEquals("Test PC", s.pcName)
        assertEquals("Speakers", s.output!!.deviceName)
    }

    /** No stream can open before the PC has greeted the phone (the output then plays on the phone). */
    @Test fun noStreamBeforeTheWelcome() {
        val pc = pc(greet = false)
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("hello") { pc.types().contains(BridgeProtocol.HELLO) }
        assertNull(l.openStream(48_000, 2, 16, 3, 1000, 1f))
        assertFalse(l.ready.value)
    }

    /**
     * A stream's life: OPEN first, then its audio as contiguous FLAC frames covering every frame handed over, PLAY and
     * GAIN as they're asked, DRAIN only after the last audio, CLOSE at the end. STATUS moves the stream's position.
     * The session is kept as a capture for the PC app's replay test.
     */
    @Test fun aStreamGoesOverInOrderAndWritesACapture() {
        val pc = pc()
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        val s = l.openStream(44_100, 2, 16, 3, 1000, 1f)
        assertNotNull(s)
        s!!
        // A sine and a little noise, 16-bit stereo, 2.5 s: whole blocks and a partial one at the end.
        val frames = 110_250
        val rnd = java.util.Random(7)
        val pcm = IntArray(frames * 2) { i ->
            val f = i / 2
            val v = 12_000 * Math.sin(2 * Math.PI * 440 * f / 44_100.0 + (i % 2)) + rnd.nextGaussian() * 200
            v.toInt().coerceIn(-32768, 32767)
        }
        var at = 0
        s.lock.withLock { s.play(true); s.gain(0.5f) }
        while (at < frames) {
            val n = s.lock.withLock { minOf(s.room(), frames - at, 3_000) }
            if (n == 0) { Thread.sleep(5); continue }
            val chunk = pcm.copyOfRange(at * 2, (at + n) * 2)
            s.lock.withLock { s.push(chunk, n) }
            at += n
        }
        s.lock.withLock { s.drain() }
        waitFor("drain") { pc.types().contains(BridgeProtocol.STREAM_DRAIN) }

        val types = pc.types()
        val open = types.indexOf(BridgeProtocol.STREAM_OPEN)
        val firstAudio = types.indexOf(BridgeProtocol.STREAM_AUDIO)
        val lastAudio = types.lastIndexOf(BridgeProtocol.STREAM_AUDIO)
        assertTrue("open before audio", open in 0 until firstAudio)
        assertTrue("drain after the last audio", types.indexOf(BridgeProtocol.STREAM_DRAIN) > lastAudio)
        assertTrue(types.contains(BridgeProtocol.STREAM_PLAY))
        val gain = pc.of(BridgeProtocol.STREAM_GAIN).single().payload
        assertEquals(s.id, gain.int)
        assertEquals(0.5f, gain.float)
        var next = 0L
        for (m in pc.of(BridgeProtocol.STREAM_AUDIO)) {
            val p = m.payload
            if (p.int != s.id) continue
            assertEquals("contiguous", next, p.long)
            val n = p.int
            assertTrue(n in 1..FlacEncoder.DEFAULT_BLOCK)
            // A FLAC frame, variable block size: sync code 0xFFF9.
            assertEquals(0xFF, p.get().toInt() and 0xFF)
            assertEquals(0xF9, p.get().toInt() and 0xFF)
            next += n
        }
        assertEquals(frames.toLong(), next)

        pc.status(s.id, played = 22_050, received = frames.toLong(), state = BridgeProtocol.STATE_PLAYING)
        waitFor("status") { s.lock.withLock { s.pcPlayed } == 22_050L }
        s.lock.withLock { s.close() }
        waitFor("close") { pc.types().contains(BridgeProtocol.STREAM_CLOSE) }

        val dir = File("build/bridge-capture").apply { mkdirs() }
        File(dir, "session.bin").writeBytes(synchronized(pc.capture) { pc.capture.toByteArray() })
        val expected = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach { expected.putShort(it.toShort()) }
        File(dir, "expected-${s.id}.pcm").writeBytes(expected.array())
    }

    /** Nothing more is accepted than the PC's buffer allows ahead of what it has played; its STATUS frees room. */
    @Test fun sendsNoFurtherAheadThanAllowed() {
        val pc = pc()
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        val s = l.openStream(48_000, 2, 16, 3, 1000, 1f)!!
        val max = s.maxAheadFrames
        assertEquals(48_000 * BridgeLink.DEFAULT_AHEAD_MS / 1000, max.toLong())
        val block = IntArray(4096 * 2)
        var pushed = 0
        while (true) {
            val n = s.lock.withLock { minOf(s.room(), 4096) }
            if (n == 0) break
            s.lock.withLock { s.push(block, n) }
            pushed += n
        }
        assertEquals(max, pushed)
        pc.status(s.id, played = 10_000, received = pushed.toLong(), state = BridgeProtocol.STATE_PLAYING)
        waitFor("room") { s.lock.withLock { s.room() } == 10_000 }
    }

    /** A dropped connection: streams on it die, the link isn't ready, and it connects again by itself. */
    @Test fun reconnectsAfterTheConnectionDrops() {
        val pc = pc()
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        val s = l.openStream(48_000, 2, 16, 3, 1000, 1f)!!
        pc.dropConnection()
        waitFor("lost") { !l.ready.value }
        assertTrue(s.dead)
        assertEquals(0, s.lock.withLock { s.room() })
        waitFor("back", ms = 8_000) { l.ready.value && pc.connections == 2 }
    }

    /** Disconnect pressed on the PC (BYE 1): the link ends and doesn't call again until asked. */
    @Test fun aDisconnectOnThePcIsntRetried() {
        val pc = pc()
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        pc.send(MessageWriter().begin(BridgeProtocol.BYE).u8(BridgeProtocol.BYE_USER).str("disconnected on the PC").finish())
        waitFor("ended") { l.state.value is BridgeLink.State.Ended }
        Thread.sleep(1_500)
        assertEquals(1, pc.connections)
        l.retryNow()
        waitFor("again") { l.ready.value && pc.connections == 2 }
    }

    /** Turning it off on the phone says goodbye (BYE 1) and stops. */
    @Test fun stoppingSaysGoodbye() {
        val pc = pc()
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        l.stop()
        waitFor("bye") { pc.types().contains(BridgeProtocol.BYE) }
        assertEquals(BridgeProtocol.BYE_USER, pc.of(BridgeProtocol.BYE).single().payload.get().toInt())
        assertEquals(BridgeLink.State.Off, l.state.value)
    }

    /**
     * What's playing reaches the PC once greeted (set before connecting too), again only when it changed, and again to a
     * new connection; the PC's buttons come back as commands.
     */
    @Test fun nowPlayingGoesToThePcAndItsButtonsComeBack() {
        val pc = pc()
        val l = link()
        val commands = java.util.concurrent.LinkedBlockingQueue<Int>()
        val args = java.util.concurrent.LinkedBlockingQueue<Long>()
        l.onCommand = { cmd, arg, _ -> commands += cmd; args += arg }
        l.setNowPlaying("Song", "Artist", "Album", 1 or 4, 1, 200_000, 5_000)
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("now playing") { pc.of(BridgeProtocol.NOW_PLAYING).isNotEmpty() }
        val p = pc.of(BridgeProtocol.NOW_PLAYING).single().payload
        fun str(): String = String(ByteArray(p.short.toInt() and 0xFFFF).also { p.get(it) }, Charsets.UTF_8)
        assertEquals("Song", str()); assertEquals("Artist", str()); assertEquals("Album", str())
        assertEquals(5, p.get().toInt()); assertEquals(1, p.get().toInt())
        assertEquals(200_000, p.int); assertEquals(5_000, p.int)
        // The same again isn't sent; a change is.
        l.setNowPlaying("Song", "Artist", "Album", 1 or 4, 1, 200_000, 5_000)
        l.setNowPlaying("Song", "Artist", "Album", 4, 1, 200_000, 6_000)
        waitFor("the change") { pc.of(BridgeProtocol.NOW_PLAYING).size == 2 }
        Thread.sleep(200)
        assertEquals(2, pc.of(BridgeProtocol.NOW_PLAYING).size)
        pc.send(MessageWriter().begin(BridgeProtocol.COMMAND).u8(BridgeProtocol.CMD_NEXT).finish())
        assertEquals(BridgeProtocol.CMD_NEXT, commands.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        args.poll()
        // The seeks carry their place: to (unsigned ms), by (signed ms).
        pc.send(MessageWriter().begin(BridgeProtocol.COMMAND).u8(BridgeProtocol.CMD_SEEK_TO).u32(3_000_000_000L.toInt()).finish())
        assertEquals(BridgeProtocol.CMD_SEEK_TO, commands.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(3_000_000_000L, args.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        pc.send(MessageWriter().begin(BridgeProtocol.COMMAND).u8(BridgeProtocol.CMD_SEEK_BY).u32(-5_000).finish())
        assertEquals(BridgeProtocol.CMD_SEEK_BY, commands.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(-5_000L, args.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        // A new connection hears it from the start.
        pc.dropConnection()
        waitFor("back", ms = 8_000) { pc.connections == 2 && pc.of(BridgeProtocol.NOW_PLAYING).size == 3 }
    }

    /**
     * When the PC starts playing a stream (after its buffering) the phone hears it once, to send what's playing with the
     * place again; further STATUS while it plays don't repeat it, and starting again after running dry does.
     */
    @Test fun aStreamStartingOnThePcIsHeardOnce() {
        val pc = pc()
        val l = link()
        val started = java.util.concurrent.atomic.AtomicInteger()
        l.onStreamPlaying = { started.incrementAndGet() }
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        val s = l.openStream(48_000, 2, 16, 3, 1000, 1f)!!
        pc.status(s.id, played = 0, received = 48_000, state = BridgeProtocol.STATE_BUFFERING)
        pc.status(s.id, played = 100, received = 48_000, state = BridgeProtocol.STATE_PLAYING)
        pc.status(s.id, played = 4_900, received = 48_000, state = BridgeProtocol.STATE_PLAYING)
        waitFor("started") { started.get() == 1 }
        pc.status(s.id, played = 48_000, received = 48_000, state = BridgeProtocol.STATE_STARVED)
        pc.status(s.id, played = 48_100, received = 96_000, state = BridgeProtocol.STATE_PLAYING)
        waitFor("again") { started.get() == 2 }
        Thread.sleep(200)
        assertEquals(2, started.get())
    }

    /**
     * The queue's text: given before connecting it reaches the PC once greeted (QUEUE, then the songs), again to a new
     * connection; the PC's requests and its "play this song" (with the uid) come back to the phone.
     */
    @Test fun theQueueGoesToThePcAndItsRequestsComeBack() {
        val pc = pc()
        val l = link()
        val requests = java.util.concurrent.LinkedBlockingQueue<Triple<Long, Int, Int>>()
        val uids = java.util.concurrent.LinkedBlockingQueue<String>()
        l.onQueueRequest = { v, first, count -> requests += Triple(v, first, count) }
        l.onCommand = { cmd, arg, uid -> if (cmd == BridgeProtocol.CMD_PLAY_QUEUED) uids += "$arg:$uid" }
        val info = MessageWriter().begin(BridgeProtocol.QUEUE).u32(1).u32(300).u32(10).finish().toArray()
        val items = MessageWriter().begin(BridgeProtocol.QUEUE_ITEMS).u32(1).u32(0).u16(1).str("u0").u32(0).str("T").str("A").u32(1000).finish().toArray()
        l.setQueue(info, listOf(items))
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("the queue") { pc.of(BridgeProtocol.QUEUE_ITEMS).isNotEmpty() }
        val types = pc.types()
        assertTrue("QUEUE before its songs", types.indexOf(BridgeProtocol.QUEUE) < types.indexOf(BridgeProtocol.QUEUE_ITEMS))
        pc.send(MessageWriter().begin(BridgeProtocol.QUEUE_REQUEST).u32(1).u32(50).u16(500).finish())
        assertEquals("at most 100 asked for", Triple(1L, 50, 100), requests.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        pc.send(MessageWriter().begin(BridgeProtocol.COMMAND).u8(BridgeProtocol.CMD_PLAY_QUEUED).u32(7).str("u7").finish())
        assertEquals("7:u7", uids.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        // A song moved beside another: both by index and uid.
        val moves = java.util.concurrent.LinkedBlockingQueue<String>()
        l.onMoveQueued = { i, u, ti, tu -> moves += "$i:$u>$ti:$tu" }
        pc.send(MessageWriter().begin(BridgeProtocol.COMMAND).u8(BridgeProtocol.CMD_MOVE_QUEUED).u32(12).str("u12").u32(15).str("u15").finish())
        assertEquals("12:u12>15:u15", moves.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        // A move on (no window): only QUEUE.
        l.setQueue(MessageWriter().begin(BridgeProtocol.QUEUE).u32(1).u32(300).u32(11).finish().toArray(), null)
        waitFor("the move") { pc.of(BridgeProtocol.QUEUE).size == 2 }
        assertEquals(1, pc.of(BridgeProtocol.QUEUE_ITEMS).size)
        // A new connection gets the queue again (the latest place, and the songs last sent with a change).
        pc.dropConnection()
        waitFor("again", ms = 8_000) { pc.connections == 2 && pc.of(BridgeProtocol.QUEUE_ITEMS).size == 2 }
    }

    /** With audio always waiting (a busy link), the queue's text still goes, at least one message every 500 ms. */
    @Test fun audioDoesntStarveTheQueue() {
        val pc = pc()
        val l = link()
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("ready") { l.ready.value }
        val s = l.openStream(48_000, 2, 16, 3, 1000, 1f)!!
        val block = IntArray(4096 * 2)
        while (s.lock.withLock { s.room() } >= 4096) s.lock.withLock { s.push(block, 4096) }
        val items = List(4) { i -> MessageWriter().begin(BridgeProtocol.QUEUE_ITEMS).u32(1).u32(i * 25).u16(0).finish().toArray() }
        l.sendQueueItems(items)
        waitFor("the queue's text", ms = 5_000) { pc.of(BridgeProtocol.QUEUE_ITEMS).size == 4 }
    }

    /**
     * Lists: the catalog reaches the PC once greeted and again to a new connection; the PC's list requests, searches,
     * lyrics requests and "play from a list" come back to the phone with their payloads.
     */
    @Test fun listsGoToThePcAndItsRequestsComeBack() {
        val pc = pc()
        val l = link()
        val got = java.util.concurrent.LinkedBlockingQueue<Pair<Int, Int>>()
        l.onListMessage = { type, payload -> got += type to payload.remaining() }
        l.setLists(MessageWriter().begin(BridgeProtocol.LISTS).u32(1).u16(0).finish().toArray())
        l.start(TcpConnector("127.0.0.1", pc.port))
        waitFor("the catalog") { pc.of(BridgeProtocol.LISTS).isNotEmpty() }
        pc.send(MessageWriter().begin(BridgeProtocol.LIST_REQUEST).str("songs").u32(0).u32(0).u16(50).finish())
        assertEquals(BridgeProtocol.LIST_REQUEST to 2 + 5 + 10, got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        pc.send(MessageWriter().begin(BridgeProtocol.SEARCH).u32(1).str("abc").finish())
        assertEquals(BridgeProtocol.SEARCH to 4 + 2 + 3, got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        pc.send(MessageWriter().begin(BridgeProtocol.LYRICS_REQUEST).str("").finish())
        assertEquals(BridgeProtocol.LYRICS_REQUEST to 2, got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        // COMMAND 12: the payload after the command byte.
        pc.send(MessageWriter().begin(BridgeProtocol.COMMAND).u8(BridgeProtocol.CMD_PLAY_FROM_LIST).str("songs").u32(3).str("k").u8(1).finish())
        assertEquals(BridgeProtocol.COMMAND to 2 + 5 + 4 + 2 + 1 + 1, got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        pc.dropConnection()
        waitFor("again", ms = 8_000) { pc.connections == 2 && pc.of(BridgeProtocol.LISTS).size == 2 }
    }

    /** Nobody listening: it keeps trying, with the error kept for the settings line. */
    @Test fun keepsTryingWhenThePcIsntThere() {
        val port = ServerSocket(0).use { it.localPort }
        val l = link()
        l.start(TcpConnector("127.0.0.1", port))
        waitFor("an error") { (l.state.value as? BridgeLink.State.Connecting)?.error != null }
        assertFalse(l.ready.value)
    }
}
