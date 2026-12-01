package com.prism.music.connect

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The web remote's live stream while nothing changes: no state is made or sent again (making one asks the phone's main
 * thread for the whole queue), only a comment line now and then, which the page's EventSource ignores.
 */
class RemoteServerQuietStreamTest {
    private class MemoryStore : RemoteAuth.Store {
        val map = ConcurrentHashMap<String, String>()
        override fun all() = HashMap(map)
        override fun put(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    private class QuietPhone : RemoteApi {
        val states = AtomicInteger()
        @Volatile var title = "Blinding Lights"
        private val lock = Object()
        private var version = 0L

        fun change() = synchronized(lock) { version++; lock.notifyAll() }

        override fun phoneName() = "Test Phone"
        override fun state(): String { states.incrementAndGet(); return """{"song":{"title":${RemoteServer.q(title)}},"positionMs":1000,"playing":true}""" }
        override fun control(action: String, value: Long?) = false
        override fun queue(action: String, index: Int, to: Int) = false
        override fun search(query: String) = "{}"
        override fun play(song: JsonObject, mode: String) = false
        override fun lyrics() = "{}"
        override fun art(id: String): Pair<String, ByteArray>? = null
        override fun awaitChange(seen: Long, timeoutMs: Long): Long = synchronized(lock) {
            if (version == seen && timeoutMs > 0) lock.wait(timeoutMs)
            version
        }
    }

    @Test
    fun aQuietStreamGetsPingsNotStates() {
        val phone = QuietPhone()
        val auth = RemoteAuth(MemoryStore())
        val server = RemoteServer(auth, phone, { null }, port = 0, wrongDelayMs = 0, checkMs = 50, pingMs = 200)
        assertTrue(server.start())
        try {
            val token = (auth.pair(auth.code, "t", "127.0.0.1") as RemoteAuth.PairResult.Paired).token
            val c = URL("http://127.0.0.1:${server.port}/api/events").openConnection() as HttpURLConnection
            c.setRequestProperty("Cookie", "prism_remote=$token")
            c.readTimeout = 10_000
            assertEquals(200, c.responseCode)
            val r = c.inputStream.bufferedReader()
            fun next(): String {
                while (true) {
                    val line = r.readLine() ?: throw AssertionError("stream ended")
                    if (line.startsWith("data: ") || line.startsWith(":")) return line
                }
            }
            assertTrue(next().contains("Blinding Lights"))
            // Quiet for a while: pings, and the state isn't made again.
            repeat(3) { assertEquals(": ping", next()) }
            assertEquals(1, phone.states.get())
            // A change still goes out at once.
            phone.title = "Save Your Tears"
            phone.change()
            var line = next()
            while (line == ": ping") line = next()
            assertTrue(line, line.contains("Save Your Tears"))
            assertEquals(2, phone.states.get())
            c.disconnect()
        } finally {
            server.stop()
        }
    }
}
