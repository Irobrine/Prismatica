package desktop.ui.live

import com.prism.music.sync.link.PcStreamWire
import com.prism.music.sync.link.SyncPeer
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveState
import desktop.player.NullOutput
import desktop.sync.PlaybackStreamServer
import desktop.ui.debug.FakePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneStreamLiveTest {
    private val peer = SyncPeer("phone-1", "V2413")

    private fun request(op: String, streamId: Int = 1, block: (PcStreamWire.Request.() -> PcStreamWire.Request)? = null): ByteArray {
        val base = PcStreamWire.Request(op = op, streamId = streamId)
        return PcStreamWire.encodeRequest(block?.invoke(base) ?: base)
    }

    @Test
    fun phoneStreamDrivesDesktopPlayerUiAndCommands() = runBlocking {
        val server = PlaybackStreamServer(outputFactory = { r -> NullOutput(r) }, log = {})
        val player = FakePlayer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val live = PhoneStreamLive(server, player, scope)
        val handler = server.wrap(null)
        assertTrue(PcStreamWire.decodeReply(handler.onRequest(peer, request(PcStreamWire.OP_OPEN) {
            copy(sampleRate = 44_100, channels = 2, bits = 16, startThresholdMs = 50)
        })).first.ok)
        assertTrue(PcStreamWire.decodeReply(handler.onRequest(peer, request(PcStreamWire.OP_NOW_PLAYING) {
            copy(
                title = "Song A", artist = "Artist B", album = "Album C", songId = "id1", deviceName = "V2413",
                durationMs = 180_000, positionMs = 12_000, playing = true, liked = true,
                upNext = listOf(PcStreamWire.QueueItem(index = 3, songId = "id2", title = "Next Song", artist = "Artist D")),
            )
        })).first.ok)
        withTimeout(2_000) {
            while (live.state.value.now == null) delay(10)
        }
        val state = live.state.value
        assertTrue(state is LiveState.Elsewhere)
        val now = state.now!!
        assertEquals("Song A", now.song.title)
        assertEquals("V2413", now.device.name)
        assertTrue(now.liked == true)
        assertEquals(listOf("Next Song"), now.coming.map { it.title })
        assertFalse(live.canPlayHere)
        assertTrue(live.takesKeysWhenPaused)
        assertEquals(LiveResult.Done, live.pause())
        val pause = PcStreamWire.decodeReply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS))).first
        assertEquals(PcStreamWire.CMD_PAUSE, pause.command)
        assertEquals(LiveResult.Done, live.setLiked(false))
        val like = PcStreamWire.decodeReply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS))).first
        assertEquals(PcStreamWire.CMD_LIKE, like.command)
        assertEquals(0L, like.commandArg)
        assertEquals(LiveResult.Done, live.playComing(0, now.coming[0]))
        val play = PcStreamWire.decodeReply(handler.onRequest(peer, request(PcStreamWire.OP_STATUS))).first
        assertEquals(PcStreamWire.CMD_PLAY_QUEUED, play.command)
        assertEquals(3L, play.commandArg)
        assertTrue(live.setVolume(40) == LiveResult.Done)
        assertEquals(0.4f, player.state.value.volume, 0.001f)
        scope.cancel()
        server.close()
    }
}
