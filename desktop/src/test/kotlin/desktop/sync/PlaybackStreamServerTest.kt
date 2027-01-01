package desktop.sync

import com.prism.music.sync.link.PcStreamWire
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import com.prism.music.sync.link.SyncHandler
import com.prism.music.sync.link.SyncPeer
import desktop.player.NullOutput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStreamServerTest {
    private val peer = SyncPeer("pc-1", "Test PC")

    private fun request(op: String, streamId: Int = 1, tail: ByteArray? = null, block: (PcStreamWire.Request.() -> PcStreamWire.Request)? = null): ByteArray {
        val base = PcStreamWire.Request(op = op, streamId = streamId)
        val req = block?.invoke(base) ?: base
        return PcStreamWire.encodeRequest(req, tail)
    }

    private fun reply(raw: ByteArray): PcStreamWire.Reply = PcStreamWire.decodeReply(raw).first

    private fun pcm(frames: Int, value: Short = 0x1000): ByteArray {
        val out = ByteArray(frames * 4)
        var p = 0
        repeat(frames) {
            out[p++] = (value.toInt() and 0xFF).toByte()
            out[p++] = ((value.toInt() shr 8) and 0xFF).toByte()
            out[p++] = (value.toInt() and 0xFF).toByte()
            out[p++] = ((value.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun streamsPcmToOutputAndReportsPlayedFrames() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { rate -> NullOutput(rate) }, log = {})
        val handler = server.wrap(null)
        val opened = reply(handler.onRequest(peer, request(PcStreamWire.OP_OPEN) {
            copy(sampleRate = 48_000, channels = 2, bits = 16, startThresholdMs = 50, gain = 1f)
        }))
        assertTrue(opened.ok)
        assertEquals(48_000, opened.sampleRate)
        assertNotNull(server.playing.value)
        assertEquals("Test PC", server.playing.value?.peerName)

        val audio = reply(handler.onRequest(peer, request(PcStreamWire.OP_AUDIO, tail = pcm(4800)) {
            copy(firstFrame = 0, frames = 4800)
        }))
        assertTrue(audio.ok)
        assertEquals(4800, audio.received)
        assertEquals(0, audio.played)
        // A status query returns the same counters without sending more audio.
        val status = reply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS)))
        assertTrue(status.ok)
        assertEquals(4800, status.received)

        // Play: the output thread writes the buffered audio; NullOutput reports it played.
        var state = reply(handler.onRequest(peer, request(PcStreamWire.OP_PLAY))).state
        val deadline = System.currentTimeMillis() + 2_000
        var last = audio
        while (System.currentTimeMillis() < deadline) {
            last = reply(handler.onRequest(peer, request(PcStreamWire.OP_PLAY)))
            state = last.state
            if (state == PcStreamWire.STATE_PLAYING && last.played > 0) break
            Thread.sleep(10)
        }
        assertEquals(PcStreamWire.STATE_PLAYING, state)
        assertTrue("played frames ${last.played}", last.played > 0)

        // Drain: everything played, then ENDED.
        handler.onRequest(peer, request(PcStreamWire.OP_DRAIN))
        var ended = last
        val endDeadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < endDeadline) {
            ended = reply(handler.onRequest(peer, request(PcStreamWire.OP_PLAY)))
            if (ended.state == PcStreamWire.STATE_ENDED) break
            Thread.sleep(10)
        }
        assertEquals(PcStreamWire.STATE_ENDED, ended.state)
        assertEquals(4800, ended.played)

        val closed = reply(handler.onRequest(peer, request(PcStreamWire.OP_CLOSE)))
        assertTrue(closed.ok)
        assertNull(server.playing.value)
        server.close()
    }

    @Test
    fun rejectsBadStreamAndOutOfOrderAudio() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { rate -> NullOutput(rate) }, log = {})
        val handler = server.wrap(null)
        assertFalse(reply(handler.onRequest(peer, request(PcStreamWire.OP_AUDIO, tail = pcm(10)) { copy(firstFrame = 0, frames = 10) })).ok)
        assertTrue(reply(handler.onRequest(peer, request(PcStreamWire.OP_OPEN) { copy(sampleRate = 44_100, channels = 2, bits = 16) })).ok)
        val bad = reply(handler.onRequest(peer, request(PcStreamWire.OP_AUDIO, tail = pcm(10)) { copy(firstFrame = 5, frames = 10) }))
        assertFalse(bad.ok)
        assertNotNull(bad.error)
        // A wrong payload length is refused too.
        assertFalse(reply(handler.onRequest(peer, request(PcStreamWire.OP_AUDIO, tail = ByteArray(3)) { copy(firstFrame = 0, frames = 10) })).ok)
        // Ping keeps the session alive and answers.
        assertTrue(reply(handler.onRequest(peer, request(PcStreamWire.OP_PING))).ok)
        server.close()
    }

    @Test
    fun sendsNowPlayingAndCarriesDesktopCommandsBack() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { rate -> NullOutput(rate) }, log = {})
        val handler = server.wrap(null)
        assertTrue(reply(handler.onRequest(peer, request(PcStreamWire.OP_OPEN) { copy(sampleRate = 44_100, channels = 2, bits = 16) })).ok)
        val now = reply(handler.onRequest(peer, request(PcStreamWire.OP_NOW_PLAYING) {
            copy(
                title = "Song A", artist = "Artist B", album = "Album C", songId = "id1",
                durationMs = 180_000, positionMs = 1_000, playing = true, liked = true,
                upNext = listOf(PcStreamWire.QueueItem(index = 4, songId = "id2", title = "Next Song", artist = "Artist D")),
            )
        }))
        assertTrue(now.ok)
        val p = server.playing.value!!
        assertEquals("Song A", p.now?.title)
        assertEquals("Artist B", p.now?.artist)
        assertTrue(p.now?.liked == true)
        assertEquals("Next Song", p.now?.upNext?.firstOrNull()?.title)
        assertTrue(server.command(PcStreamWire.CMD_PAUSE))
        val first = reply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS)))
        assertEquals(PcStreamWire.CMD_PAUSE, first.command)
        val second = reply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS)))
        assertNull(second.command)
        assertTrue(server.command(PcStreamWire.CMD_PLAY_QUEUED, 4))
        val third = reply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS)))
        assertEquals(PcStreamWire.CMD_PLAY_QUEUED, third.command)
        assertEquals(4L, third.commandArg)
        server.close()
    }

    private fun encodeOpus(frames: Int, channels: Int = 2, kbps: Int = 256): Pair<Int, List<ByteArray>> {
        val enc = OpusEncoder(48_000, channels, OpusApplication.OPUS_APPLICATION_AUDIO)
        enc.setBitrate(kbps * 1000)
        enc.setUseVBR(false)
        val preSkip = enc.lookahead
        val packetFrames = 960
        val packets = (frames + preSkip + packetFrames - 1) / packetFrames
        val pcm = ShortArray(packets * packetFrames * channels) { i ->
            val n = i / channels
            (if (n < frames) (4000.0 * kotlin.math.sin(2.0 * Math.PI * 440.0 * n / 48_000.0)).toInt().toShort() else 0)
        }
        val out = ByteArray(PcStreamWire.MAX_OPUS_PACKET_BYTES)
        val list = ArrayList<ByteArray>()
        for (p in 0 until packets) {
            val len = enc.encode(pcm, p * packetFrames * channels, packetFrames, out, 0, out.size)
            assertTrue("encoder failed: $len", len > 0)
            list += out.copyOf(len)
        }
        return preSkip to list
    }

    @Test
    fun streamsOpusPacketsToOutputAndCountsFramesExactly() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { rate -> NullOutput(rate) }, log = {})
        val handler = server.wrap(null)
        val frames = 48_000 + 123
        val (preSkip, packets) = encodeOpus(frames)
        val opened = reply(handler.onRequest(peer, request(PcStreamWire.OP_OPEN) {
            copy(sampleRate = 48_000, channels = 2, bits = 16, startThresholdMs = 50, gain = 1f, codec = PcStreamWire.CODEC_OPUS, preSkip = preSkip, kbps = 256)
        }))
        assertTrue(opened.ok)
        assertEquals(PcStreamWire.CODEC_OPUS, server.playing.value?.codec)
        assertEquals(256, server.playing.value?.kbps)
        fun after(n: Int): Long = ((n.toLong() * 960 - preSkip).coerceIn(0, frames.toLong()))
        var sent = 0
        var announced = 0L
        val groups = intArrayOf(1, 3, 2, 1, 4)
        var g = 0
        while (sent < packets.size) {
            val n = minOf(groups[g++ % groups.size], packets.size - sent)
            val afterNow = after(sent + n)
            val audio = reply(handler.onRequest(peer, request(PcStreamWire.OP_AUDIO, tail = PcStreamWire.encodeOpusPackets(packets.subList(sent, sent + n))) {
                copy(firstFrame = announced, frames = (afterNow - announced).toInt())
            }))
            assertTrue(audio.ok)
            sent += n
            announced = afterNow
            assertEquals(announced, audio.received)
        }
        assertEquals(frames.toLong(), announced)
        reply(handler.onRequest(peer, request(PcStreamWire.OP_DRAIN)))
        reply(handler.onRequest(peer, request(PcStreamWire.OP_PLAY)))
        val deadline = System.currentTimeMillis() + 3_000
        var last = reply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS)))
        while (System.currentTimeMillis() < deadline) {
            last = reply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS)))
            if (last.state == PcStreamWire.STATE_ENDED) break
            Thread.sleep(10)
        }
        assertEquals(PcStreamWire.STATE_ENDED, last.state)
        assertEquals(frames.toLong(), last.played)
        server.close()
    }

    @Test
    fun rejectsBrokenOpusPacket() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { rate -> NullOutput(rate) }, log = {})
        val handler = server.wrap(null)
        assertTrue(reply(handler.onRequest(peer, request(PcStreamWire.OP_OPEN) {
            copy(sampleRate = 48_000, channels = 2, bits = 16, codec = PcStreamWire.CODEC_OPUS, preSkip = 312, kbps = 128)
        })).ok)
        val bad = PcStreamWire.encodeOpusPackets(listOf(byteArrayOf(0xFF.toByte(), 0, 0)))
        val answer = reply(handler.onRequest(peer, request(PcStreamWire.OP_AUDIO, tail = bad) { copy(firstFrame = 0, frames = 960) }))
        assertFalse(answer.ok)
        server.close()
    }
    @Test
    fun forwardsNonPlaybackFramesToDelegate() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { rate -> NullOutput(rate) }, log = {})
        val delegate = SyncHandler { _, req -> byteArrayOf(9) + req }
        val handler = server.wrap(delegate)
        val back = handler.onRequest(peer, byteArrayOf(0, 1, 2))
        assertTrue(back.contentEquals(byteArrayOf(9, 0, 1, 2)))
        server.close()
    }
}
