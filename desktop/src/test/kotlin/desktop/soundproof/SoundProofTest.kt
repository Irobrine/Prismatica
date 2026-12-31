package desktop.soundproof

import android.content.FilePrefs
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SoundProofPrefs
import com.prism.music.data.soundproof.LocalOverride
import com.prism.music.data.soundproof.SoundProofStatus
import com.prism.music.data.soundproof.SoundProofSurface
import com.prism.music.data.soundproof.SoundProofVerdict
import com.prism.music.data.soundproof.VerdictLabel
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

/** SoundProof's desktop HTTP client and repository: parsing, TTL, dump sync, overrides, blocks and offline guards. */
class SoundProofTest {
    private class FakeServer {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val statusHits = AtomicInteger()
        val voteHits = AtomicInteger()
        val fullDumpHits = AtomicInteger()
        val recentDumpHits = AtomicInteger()
        val requestBodies = CopyOnWriteArrayList<String>()

        @Volatile var statusCode = 200
        @Volatile var voteCode = 200
        @Volatile var dumpCode = 200
        @Volatile var statusBody = """[{"out_human":7,"out_ai":2,"out_score":5,"out_verified":false,"my_current_vote":"human","out_platform":"music"}]"""
        @Volatile var fullDumpBody = """[{"id":"uc-ai","name":"AI Band","verified":false,"votes":12,"human_votes":3,"ai_votes":15,"platform":"music"}]"""
        @Volatile var recentDumpBody = """[{"id":"uc-recent","name":"Recent Band","verified":true,"votes":4,"human_votes":10,"ai_votes":6,"platform":"music"}]"""

        init {
            server.createContext("/status") { ex ->
                statusHits.incrementAndGet()
                requestBodies += ex.requestBody.readBytes().decodeToString()
                respond(ex, statusCode, statusBody)
            }
            server.createContext("/vote") { ex ->
                voteHits.incrementAndGet()
                requestBodies += ex.requestBody.readBytes().decodeToString()
                respond(ex, voteCode, "")
            }
            server.createContext("/dump-full") { ex ->
                fullDumpHits.incrementAndGet()
                respond(ex, dumpCode, fullDumpBody)
            }
            server.createContext("/dump-recent") { ex ->
                recentDumpHits.incrementAndGet()
                respond(ex, dumpCode, recentDumpBody)
            }
            server.executor = null
            server.start()
        }

        private fun respond(ex: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
            ex.close()
        }

        val base: String get() = "http://127.0.0.1:${server.address.port}"

        fun client(online: () -> Boolean = { true }) = SoundProofClient(
            OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build(),
            online = online,
            statusUrl = "$base/status",
            voteUrl = "$base/vote",
            dumpFullUrl = "$base/dump-full",
            dumpRecentUrl = "$base/dump-recent",
        )

        fun stop() = server.stop(0)
    }

    private val servers = mutableListOf<FakeServer>()
    private var dir: File? = null

    private fun newServer(): FakeServer = FakeServer().also { servers += it }

    @After fun tearDown() {
        servers.forEach { runCatching { it.stop() } }
        servers.clear()
        dir?.deleteRecursively()
        dir = null
    }

    private fun song(id: String, artist: String) = Song(id, "Made-up $id", listOf(ArtistRef(artist, "UC-$artist")), durationSec = 200)

    private fun tempDir(): File = Files.createTempDirectory("soundproof-test-").toFile().also { dir = it }

    // ---- parsing ----

    @Test fun statusJsonParsesArrayObjectAndStringsAndIgnoresJunk() {
        // Parsing needs no server: a plain client parses the raw JSON as the phone's does.
        val c = SoundProofClient(OkHttpClient())
        val fromArray = c.parseStatusJson("""[{"out_human":"5","out_ai":9.7,"out_score":"12","out_verified":"true","my_current_vote":"ai","out_platform":"music","extra":1}]""")
        assertEquals(5, fromArray.humanVotes)
        assertEquals(9, fromArray.aiVotes)
        assertEquals(12, fromArray.score)
        assertTrue(fromArray.verified)
        assertEquals("ai", fromArray.myVote)
        assertEquals(14, fromArray.rawTotal)
        val fromObject = c.parseStatusJson("""{"out_human":1,"out_ai":2,"out_score":1,"out_verified":false}""")
        assertEquals(1, fromObject.humanVotes)
        assertNull(fromObject.myVote)
        assertEquals("music", fromObject.platform)
        assertEquals(SoundProofStatus(), c.parseStatusJson("not json"))
        assertEquals(SoundProofStatus(), c.parseStatusJson("[]"))
        assertEquals(SoundProofStatus(), c.parseStatusJson("[42]"))
    }

    @Test fun dumpJsonParsesDefaultsAndIgnoresUnknownFields() {
        val c = SoundProofClient(OkHttpClient())
        val entries = c.parseDumpJson("""[{"id":"uc1","name":"Band","verified":true,"votes":7,"human_votes":10,"ai_votes":3,"platform":"music","junk":true},{"name":"Only Name"}]""")
        assertEquals(2, entries.size)
        assertEquals("Band", entries[0].name)
        assertTrue(entries[0].verified)
        assertEquals(7, entries[0].votes)
        assertEquals(10, entries[0].humanVotes)
        assertEquals(3, entries[0].aiVotes)
        assertEquals("Only Name", entries[1].name)
        assertEquals("music", entries[1].platform)
        assertTrue(c.parseDumpJson("not json").isEmpty())
    }

    @Test fun ttlMsFollowsThePhonesMarginsAndVerification() {
        assertEquals(20L * 24 * 3600 * 1000, SoundProofRepository.ttlMs(SoundProofStatus(verified = true, score = 0)))
        assertEquals(5L * 24 * 3600 * 1000, SoundProofRepository.ttlMs(SoundProofStatus(score = 10)))
        assertEquals(5L * 24 * 3600 * 1000, SoundProofRepository.ttlMs(SoundProofStatus(score = -12)))
        assertEquals(1L * 24 * 3600 * 1000, SoundProofRepository.ttlMs(SoundProofStatus(score = 3)))
        assertEquals(3L * 3600 * 1000, SoundProofRepository.ttlMs(SoundProofStatus(score = 1)))
        assertEquals(0L, SoundProofRepository.ttlMs(SoundProofStatus(score = 0)))
    }

    // ---- HTTP client ----

    @Test fun clientCallsTheEndpointsPostsPayloadsAndHonoursOnline() = runBlocking {
        val s = newServer()
        val client = s.client()
        val status = client.fetchArtistStatus("  AI Band  ").getOrThrow()
        assertEquals(7, status.humanVotes)
        assertEquals(2, status.aiVotes)
        assertEquals("human", status.myVote)
        assertEquals(1, s.statusHits.get())
        assertTrue(s.requestBodies.first().contains("\"target_id\":\"ai band\""))
        assertTrue(s.requestBodies.first().contains("\"platform_input\":\"music\""))

        assertTrue(client.castVote("AI Band", "human").isSuccess)
        assertEquals(1, s.voteHits.get())
        val voteBody = s.requestBodies.last()
        assertTrue(voteBody.contains("\"artist_id_input\":\"ai band\""))
        assertTrue(voteBody.contains("\"vote_type_input\":\"human\""))

        assertEquals(1, client.fetchDump(recentOnly = false).getOrThrow().size)
        assertEquals(1, s.fullDumpHits.get())
        assertEquals(0, s.recentDumpHits.get())
        assertEquals("Recent Band", client.fetchDump(recentOnly = true).getOrThrow().single().name)
        assertEquals(1, s.recentDumpHits.get())

        // HTTP failures become Result.failure, not exceptions.
        s.statusCode = 500
        assertTrue(client.fetchArtistStatus("AI Band").isFailure)
        s.voteCode = 503
        assertTrue(client.castVote("AI Band", "ai").isFailure)
        s.dumpCode = 404
        assertTrue(client.fetchDump(recentOnly = false).isFailure)
    }

    @Test fun clientStopsEveryRequestWhileOffline() = runBlocking {
        val s = newServer()
        var online = false
        val client = s.client { online }
        assertTrue(client.fetchArtistStatus("AI Band").isFailure)
        assertTrue(client.castVote("AI Band", "human").isFailure)
        assertTrue(client.fetchDump(recentOnly = false).isFailure)
        assertEquals(0, s.statusHits.get() + s.voteHits.get() + s.fullDumpHits.get() + s.recentDumpHits.get())

        online = true
        assertTrue(client.fetchArtistStatus("AI Band").isSuccess)
        assertEquals(1, s.statusHits.get())
    }

    // ---- repository ----

    private class RepoHarness(
        val s: FakeServer,
        val dir: File,
        var prefs: SoundProofPrefs = SoundProofPrefs(enabled = true, cutoffPercent = 50, minVotes = 3),
        var clock: Long = 1_000_000L,
    ) {
        var online = true
        val repo = SoundProofRepository(
            OkHttpClient(),
            dir,
            settings = { prefs },
            online = { online },
            now = { clock },
            client = s.client { online },
        )
    }

    private fun harness(s: FakeServer = newServer()): RepoHarness = RepoHarness(s, tempDir())

    @Test fun syncDumpStoresIndexAndBlocksAllSurfacesWithCutoffAndOverrides() = runBlocking {
        val h = harness()
        val result = h.repo.syncDump(forceFull = true)
        assertEquals(1, result.getOrThrow())
        assertTrue(File(File(h.dir, "soundproof"), "dump_index.tsv").isFile)
        val meta = FilePrefs(File(File(h.dir, "prefs"), "soundproof_meta.json"))
        assertEquals(1, meta.getInt("artist_count", 0))
        assertTrue(meta.getLong("last_sync_ms", 0L) > 0)

        // Status is in the dump, no network needed for statusSync/blocks after warm (already warmed by sync).
        val status = h.repo.statusSync("AI Band")
        assertNotNull(status)
        assertEquals(3, status!!.humanVotes)
        assertEquals(15, status.aiVotes)
        assertEquals(12, status.score)
        val verdict = SoundProofVerdict.compute(status)
        assertEquals(VerdictLabel.AI, verdict.label)
        assertTrue(verdict.tugPct >= 50)

        val song = song("s1", "AI Band")
        for (surface in SoundProofSurface.entries) assertTrue("$surface blocked", h.repo.blocks(song, surface))
        assertNotNull("slug finds the same status", h.repo.statusSync("UC-AI"))
        assertEquals(status.humanVotes, h.repo.statusSync("UC-AI")!!.humanVotes)

        // A surface switched off is not filtered; SoundProof off blocks nothing.
        h.prefs = h.prefs.copy(blockMixes = false)
        assertFalse(h.repo.blocks(song, SoundProofSurface.MIXES))
        assertTrue(h.repo.blocks(song, SoundProofSurface.AUTOPLAY))
        h.prefs = h.prefs.copy(enabled = false)
        assertFalse(h.repo.blocks(song, SoundProofSurface.AUTOPLAY))
        h.prefs = h.prefs.copy(enabled = true, cutoffPercent = 90)
        assertFalse("below the cutoff", h.repo.blocks(song, SoundProofSurface.AUTOPLAY))
        h.prefs = h.prefs.copy(cutoffPercent = 50, minVotes = 100)
        assertFalse("too few votes for a non-verified artist", h.repo.blocks(song, SoundProofSurface.AUTOPLAY))

        // Overrides: normalized keys, whitelist always allows, blacklist always blocks.
        h.prefs = h.prefs.copy(blockMixes = true, cutoffPercent = 50, minVotes = 0)
        h.repo.setOverride("AI Band", LocalOverride.WHITELIST)
        assertEquals(LocalOverride.WHITELIST, h.repo.overrideOf("  ai band "))
        assertFalse(h.repo.blocks(song, SoundProofSurface.MIXES))
        h.repo.setOverride("AI BAND", LocalOverride.BLACKLIST)
        assertTrue(h.repo.blocks(song, SoundProofSurface.MIXES))
        h.repo.setOverride("ai band", LocalOverride.NONE)
        assertEquals(LocalOverride.NONE, h.repo.overrideOf("AI Band"))
        assertTrue(FilePrefs(File(File(h.dir, "prefs"), "soundproof_local.json")).all.isEmpty())

        // Overrides persist and reload in a fresh repository; so does the dump index.
        h.repo.setOverride("AI Band", LocalOverride.BLACKLIST)
        val s2 = newServer()
        val restarted = SoundProofRepository(
            OkHttpClient(), h.dir, settings = { h.prefs }, online = { h.online }, now = { h.clock }, client = s2.client { h.online },
        )
        assertEquals(LocalOverride.BLACKLIST, restarted.overrideOf("AI Band"))
        assertNull("dump index not read until warm", restarted.statusSync("AI Band"))
        restarted.warm()
        assertNotNull(restarted.statusSync("AI Band"))
        assertEquals(0, s2.statusHits.get() + s2.fullDumpHits.get() + s2.recentDumpHits.get())
    }

    @Test fun dumpSyncUsesFullFirstThenRecentAndFullClearsOldEntries() = runBlocking {
        val h = harness()
        assertEquals(1, h.repo.syncDump(forceFull = false).getOrThrow())
        assertEquals("first sync is the full dump", 1, h.s.fullDumpHits.get())
        assertEquals(0, h.s.recentDumpHits.get())
        assertNotNull(h.repo.statusSync("AI Band"))

        // Within the week: recent changes only, merged into the index.
        h.clock += 24 * 3_600_000L
        assertEquals(2, h.repo.syncDump(forceFull = false).getOrThrow())
        assertEquals(1, h.s.recentDumpHits.get())
        assertEquals(1, h.s.fullDumpHits.get())
        assertNotNull(h.repo.statusSync("AI Band"))
        assertNotNull("recent entry kept", h.repo.statusSync("Recent Band"))
        assertTrue(h.repo.statusSync("Recent Band")!!.verified)

        // Forced full replaces the index.
        assertEquals(1, h.repo.syncDump(forceFull = true).getOrThrow())
        assertNotNull(h.repo.statusSync("AI Band"))
        assertNull("full sync clears old entries", h.repo.statusSync("Recent Band"))
        assertEquals(2, h.s.fullDumpHits.get())
    }

    @Test fun getStatusLiveCachesWithTtlAndFallsBackWhenOfflineOrFailed() = runBlocking {
        val h = harness()
        val first = h.repo.getStatusLive("AI Band")
        assertEquals(7, first.humanVotes)
        assertEquals(1, h.s.statusHits.get())
        assertTrue("rpc cache written", File(File(h.dir, "soundproof"), "rpc_cache.json").isFile)

        // Within TTL (score 5 -> 1 day): no request.
        h.clock += 3_600_000L
        assertEquals(7, h.repo.getStatusLive("AI Band").humanVotes)
        assertEquals(1, h.s.statusHits.get())

        // Past the TTL: asks again. A failing fetch falls back to the last known status (the dump in memory).
        h.clock += 25 * 3_600_000L
        h.s.statusCode = 500
        assertEquals(7, h.repo.getStatusLive("AI Band").humanVotes)
        assertEquals(2, h.s.statusHits.get())

        // Offline: never asks; a never-fetched artist gives an empty status.
        h.online = false
        val hits = h.s.statusHits.get()
        assertEquals(SoundProofStatus(), h.repo.getStatusLive("Unknown Band"))
        assertEquals(hits, h.s.statusHits.get())
        assertTrue(h.repo.syncDump(forceFull = true).isFailure)
        assertEquals(hits, h.s.statusHits.get())
        assertTrue(h.repo.vote("AI Band", "human").isFailure)
    }

    @Test fun votePostsThenReadsTheFreshStatusAndSurfacesFailures() = runBlocking {
        val h = harness()
        val result = h.repo.vote("AI Band", "human")
        assertTrue(result.isSuccess)
        assertEquals(1, h.s.voteHits.get())
        assertEquals(1, h.s.statusHits.get())
        assertTrue(h.s.requestBodies.any { it.contains("\"vote_type_input\":\"human\"") })

        val beforeVote = h.s.voteHits.get()
        h.s.voteCode = 500
        assertTrue(h.repo.vote("AI Band", "ai").isFailure)
        assertEquals(beforeVote + 1, h.s.voteHits.get())
    }

    @Test fun revisionMovesOnStatusVoteOverrideAndSync() = runBlocking {
        val h = harness()
        val start = h.repo.revision.value
        h.repo.syncDump(forceFull = true)
        val afterSync = h.repo.revision.value
        assertTrue(afterSync > start)
        h.repo.setOverride("AI Band", LocalOverride.WHITELIST)
        val afterOverride = h.repo.revision.value
        assertTrue(afterOverride > afterSync)
        h.repo.getStatusLive("AI Band", forceRefresh = true)
        assertTrue(h.repo.revision.value > afterOverride)
    }
}
