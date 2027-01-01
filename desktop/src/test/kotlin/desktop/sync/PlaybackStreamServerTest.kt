package desktop.sync

import com.prism.music.sync.link.PcStreamWire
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
    fun forwardsNonPlaybackFramesToDelegate() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { rate -> NullOutput(rate) }, log = {})
        val delegate = SyncHandler { _, req -> byteArrayOf(9) + req }
        val handler = server.wrap(delegate)
        val back = handler.onRequest(peer, byteArrayOf(0, 1, 2))
        assertTrue(back.contentEquals(byteArrayOf(9, 0, 1, 2)))
        server.close()
    }
}
