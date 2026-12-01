package com.prism.music.connect

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The phone's keepalive to a Prism TV playing along ([TvCast]): a blank line ([HLink.ping]) rather than the whole state.
 * Every Prism's [HLink.read] skips it, sealed link or not, and it keeps the other side's read from timing out.
 */
class TvKeepaliveTest {
    private fun song(id: String) = Song(id, "Song $id", listOf(ArtistRef("Artist", null)), durationSec = 200, thumbnail = "https://i.ytimg.com/vi/$id/hqdefault.jpg")

    private open class Side(override val name: String, override val device: String, override val isTv: Boolean) : HandoffLocal {
        val secrets = ConcurrentHashMap<String, String>()
        override fun secretFor(device: String) = secrets[device]
        override fun savePairing(device: String, name: String, secret: String) { secrets[device] = secret }
        override fun forget(device: String) { secrets.remove(device) }
        override fun showCode(code: String?, from: String) = Unit
        override fun snapshot(): HandoffSnapshot? = null
        override fun takeOver(s: HandoffSnapshot, from: String): String? = null
        override fun stepAside() = Unit
    }

    /** The TV: records every message it reads after the first state, until the phone ends it. */
    private class Tv : Side("Living room TV", "tv-1", true) {
        val read = CopyOnWriteArrayList<HMsg>()
        val ended = CountDownLatch(1)
        override fun followStart(from: String): String? = null
        override fun follow(link: HLink, first: FollowState, from: String) {
            while (true) {
                val m = link.read() ?: break
                read += m
                if (m is HMsg.FollowNow) link.send(HMsg.Where(TvWhere(m.state.songs[m.state.index].id, 0, playing = true, seq = m.state.seq)))
                if (m is HMsg.FollowEnd) break
            }
            ended.countDown()
        }
    }

    @Test fun pingsOnTheSealedLinkAreNothingToTheTv() {
        val phone = Side("Davis's Pixel", "phone-1", false)
        val tv = Tv()
        val key = LinkKeys.hex(LinkKeys.nonce() + LinkKeys.nonce())
        phone.secrets[tv.device] = key
        tv.secrets[phone.device] = key
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val served = thread { runCatching { server.accept().use { s -> HLink(s).use { HandoffPeer(tv).serve(it) } } } }
        val link = HLink(Socket(InetAddress.getLoopbackAddress(), server.localPort))
        try {
            val first = FollowState(listOf(song("aaaaaaaaaaa"), song("bbbbbbbbbbb")), 0, playing = true, seq = 1)
            assertEquals(HandoffResult.Done(), HandoffPeer(phone).request(link, HandoffRequest.Follow(first), HandoffExpect(device = tv.device)) { null })
            repeat(5) { assertTrue(link.ping()) }
            // A sealed state after the pings still opens: they took nothing from the sealing's count.
            assertTrue(link.send(HMsg.FollowNow(first.copy(index = 1, seq = 2))))
            val where = link.read() as HMsg.Where
            assertEquals("bbbbbbbbbbb", where.at.songId)
            link.send(HMsg.FollowEnd())
            assertTrue(tv.ended.await(5, TimeUnit.SECONDS))
        } finally {
            link.close()
            served.join(5_000)
            server.close()
        }
        // The pings never showed up as messages.
        assertEquals(listOf("follow", "follow_end"), tv.read.map { if (it is HMsg.FollowNow) "follow" else if (it is HMsg.FollowEnd) "follow_end" else it.toString() })
    }

    @Test fun pingsKeepAQuietReadFromTimingOut() {
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val got = CountDownLatch(1)
        var message: HMsg? = null
        val reader = thread {
            server.accept().use { s ->
                HLink(s).use { link ->
                    // Far shorter than the whole wait below: only the pings keep it going.
                    link.timeout(400)
                    message = link.read()
                    got.countDown()
                }
            }
        }
        try {
            HLink(Socket(InetAddress.getLoopbackAddress(), server.localPort)).use { link ->
                repeat(10) { link.ping(); Thread.sleep(150) }
                link.send(HMsg.Ok)
                assertTrue(got.await(5, TimeUnit.SECONDS))
            }
        } finally {
            reader.join(5_000)
            server.close()
        }
        assertNotNull("the read timed out despite the pings", message)
        assertEquals(HMsg.Ok, message)
    }
}
