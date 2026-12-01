package com.prism.music.bridge

import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Against the real Prismatica Bridge (pc-bridge/), only when asked: start it with `PrismaticaBridge.exe --tcp` and run
 * with `PRISM_BRIDGE_TCP=127.0.0.1`. Plays 3 s of a quiet tone (−30 dBFS) on the PC's default output and checks the PC
 * plays all of it, through its own clock, to ENDED.
 */
class BridgeLivePcTest {
    @Test fun playsAToneOnTheRealPcApp() {
        val host = System.getenv("PRISM_BRIDGE_TCP")
        assumeTrue("set PRISM_BRIDGE_TCP to run against Prismatica Bridge", !host.isNullOrBlank())
        val link = BridgeLink("Live test phone", "test")
        try {
            link.start(TcpConnector(host!!))
            val until = System.currentTimeMillis() + 10_000
            while (!link.ready.value) { check(System.currentTimeMillis() < until) { "not connected: ${link.state.value}" }; Thread.sleep(20) }
            val rate = 48_000
            val frames = rate * 3
            val s = link.openStream(rate, 2, 16, 3, 500, 1f)!!
            s.lock.withLock { s.play(true) }
            val chunk = IntArray(4_800 * 2)
            var at = 0
            while (at < frames) {
                val n = s.lock.withLock { minOf(s.room(), frames - at, 4_800) }
                if (n == 0) { Thread.sleep(5); continue }
                for (i in 0 until n) {
                    val v = (1_036 * Math.sin(2 * Math.PI * 440 * (at + i) / rate)).toInt()
                    chunk[2 * i] = v; chunk[2 * i + 1] = v
                }
                s.lock.withLock { s.push(chunk, n) }
                at += n
            }
            s.lock.withLock { s.drain() }
            val end = System.currentTimeMillis() + 15_000
            while (s.lock.withLock { s.pcState } != BridgeProtocol.STATE_ENDED) {
                check(System.currentTimeMillis() < end) { "not ended: played ${s.pcPlayed}, state ${s.pcState}" }
                Thread.sleep(50)
            }
            println("PC played ${s.pcPlayed} of $frames frames, underruns ${s.pcUnderruns}, stats ${link.stats.value}")
            assertEquals(frames.toLong(), s.pcPlayed)
            assertEquals(0L, s.pcUnderruns)
            s.lock.withLock { s.close() }
        } finally {
            link.stop()
        }
    }
}
