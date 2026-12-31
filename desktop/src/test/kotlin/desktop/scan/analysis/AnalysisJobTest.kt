package desktop.scan.analysis

import com.prism.music.analysis.SongFeatures
import com.prism.music.data.OfflineMode
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.SongEntity
import com.prism.music.data.prefs.AnalysisPrefs
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BehaviorPrefs
import desktop.data.DesktopDatabase
import desktop.services.BackgroundJobs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The daily AnalysisJob: setting/offline/player-busy gates, DB/downloads/local candidates, one-shot walk, BackgroundJobs. */
class AnalysisJobTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var database: DesktopDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var store: AnalysisStore
    private val features = SongFeatures(seconds = 180f, lufs = -18f, bpm = 90f, pulseClarity = 0.5f, onsetRate = 2f)
    private var settings = AppSettings()
    private val measured = mutableListOf<Pair<String, Boolean>>()

    @Before fun setUp() {
        OfflineMode.active = false
        database = DesktopDatabase.open(File(tmp.newFolder(), "prism.db"))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = AnalysisStore(database.db.analysis(), FakeTaggerModel(false), { AnalysisPrefs(tagger = false) }, scope)
        runBlocking { store.load() }
    }

    @After fun tearDown() {
        OfflineMode.active = false
        scope.cancel()
        database.close()
    }

    private fun service() = AnalysisScanService(
        scope, store,
        measure = { form, song, source, network, _ ->
            measured += form to network
            store.record(form, source, features, emptyList())
            if (source != null && source != form) store.record(song, null, features, emptyList())
        },
    )

    private fun job(
        candidates: suspend () -> List<String> = { emptyList() },
        playing: () -> Boolean = { false },
        offline: () -> Boolean = { false },
        maxMs: Long = AnalysisJob.MAX_MINUTES * 60_000L,
        skipped: (String) -> Boolean = { false },
        playsAtOneLevel: () -> Boolean = { false },
        normalizationReady: (String) -> Boolean = { false },
        formOf: (String) -> String = { it },
    ) = AnalysisJob(
        service = service(), analysis = store, settings = { settings }, candidateIds = candidates,
        formOf = formOf, playsAtOneLevel = playsAtOneLevel, normalizationReady = normalizationReady,
        skipped = skipped, playing = playing, offline = offline, maxMs = maxMs,
    )

    @Test fun respectsBackgroundOfflineAndBusy() = runBlocking {
        settings = AppSettings(behavior = BehaviorPrefs(analysis = AnalysisPrefs(background = false)))
        assertEquals(AnalysisJobResult.Disabled, job(candidates = { listOf("a") }).runOnce())
        settings = AppSettings()
        assertEquals(AnalysisJobResult.Offline, job(candidates = { listOf("a") }, offline = { true }).runOnce())
        assertEquals(AnalysisJobResult.Busy, job(candidates = { listOf("a") }, playing = { true }).runOnce())
        assertTrue(measured.isEmpty())
        assertEquals(AnalysisJobResult.Nothing, job(candidates = { emptyList() }).runOnce())
        assertEquals(AnalysisJobResult.Nothing, job(candidates = { listOf("a") }, skipped = { true }).runOnce())
    }

    @Test fun analysesCandidatesWithoutNetworkAndKeepsTheRestForLater() = runBlocking {
        val result = job(candidates = { listOf("j1", "j2") }).runOnce()
        assertEquals(AnalysisJobResult.Ran(2, 2, false), result)
        assertEquals(listOf("j1" to false, "j2" to false), measured)
        assertTrue(store.has("j1") && store.has("j2"))
        assertEquals(AnalysisJobResult.Nothing, job(candidates = { listOf("j1", "j2") }).runOnce())
        assertEquals(2, measured.size)
    }

    @Test fun timeLimitInterruptsAfterSomeSongs() = runBlocking {
        val result = job(candidates = { listOf("t1", "t2") }, maxMs = 0L).runOnce()
        assertEquals(AnalysisJobResult.Ran(0, 2, true), result)
        assertTrue(measured.isEmpty())
        assertFalse(store.has("t1"))
    }

    @Test fun candidatesComeFromPlayedThenLikedDownloadsAndLocalFilesKeptOnThisComputer() = runBlocking {
        val now = 10_000_000_000L
        fun song(id: String, liked: Boolean = false) = SongEntity(
            id = id, title = id, artistName = "Artist", artistId = null, albumTitle = null, albumId = null,
            durationSec = 200, thumbnail = null, liked = liked, likedAt = if (liked) 1 else 0,
        )
        database.write { db ->
            db.songs().upsertAll(listOf(song("s1"), song("s2", liked = true), song("s3"), song("s4")))
            db.plays().insert(PlayEventEntity(songId = "s1", timestamp = now - 1_000, playedMs = 60_000))
            db.plays().insert(PlayEventEntity(songId = "s1", timestamp = now - 2_000, playedMs = 60_000))
            db.plays().insert(PlayEventEntity(songId = "s3", timestamp = now - 3_000, playedMs = 60_000))
        }
        val ids = AnalysisJob.candidates(
            database = database,
            downloadedIds = { listOf("s3") },
            localIds = { listOf("local:abc") },
            availableOffline = { it == "s1" || it == "s3" },
            now = now,
        )
        // Played most first (s1 then s3), then liked (s2: not on this computer, left out), then downloaded, local.
        assertEquals(listOf("s1", "s3", "local:abc"), ids)
    }

    @Test fun registersWithBackgroundJobsAndRunsWhenDue() = runBlocking {
        val jobs = BackgroundJobs(null, now = { 1_000L }, firstDelayMs = 0, checkEveryMs = 1_000)
        job(candidates = { listOf("b1") }).register(jobs)
        assertTrue("sound_analysis" in jobs.names)
        assertEquals(listOf(AnalysisJob.JOB_NAME), jobs.runDue())
        assertTrue(store.has("b1"))
        assertEquals(1_000L, jobs.lastRunOf(AnalysisJob.JOB_NAME))
        // BackgroundJobs skips every job while Offline mode is on.
        OfflineMode.active = true
        assertTrue(jobs.runDue().isEmpty())
    }

    @Test fun normalizationGateKeepsCandidatesUntilTheFigureIsReady() = runBlocking {
        // Already analysed, but with no normalization figure yet.
        store.record("n1", null, features, emptyList())
        var oneLevel = false
        val ready = mutableSetOf<String>()
        val j = job(
            candidates = { listOf("n1") },
            playsAtOneLevel = { oneLevel },
            normalizationReady = { it in ready },
        )
        assertEquals("Normalize/Albums off: current analysis is enough", AnalysisJobResult.Nothing, j.runOnce())
        oneLevel = true // covers Normalize on and normalizeAlbums-only (playsAtOneLevel)
        val r = j.runOnce()
        assertEquals(AnalysisJobResult.Ran(0, 1, false), r)
        assertEquals("it measured the form once", 1, measured.size)
        ready += "n1"
        assertEquals("analysis current and figure ready", AnalysisJobResult.Nothing, j.runOnce())
        assertEquals(1, measured.size)
    }

    @Test fun jobAnalysesTheResolvedFormAndKeepsTheSourceSongAlias() = runBlocking {
        val result = job(
            candidates = { listOf("pickedSong") },
            formOf = { if (it == "pickedSong") "pickedVersion" else it },
        ).runOnce()
        assertEquals(AnalysisJobResult.Ran(1, 1, false), result)
        assertTrue("figure filed under the form", store.has("pickedVersion"))
        assertTrue("source song's own row also current", store.has("pickedSong"))
    }

    @Test fun candidatesEnsureLocalIsCalledBeforeReadingLocalIds() = runBlocking {
        val order = mutableListOf<String>()
        val ids = AnalysisJob.candidates(
            database = null,
            localIds = { order += "local"; listOf("local:abc") },
            ensureLocal = { order += "ensure" },
        )
        assertEquals(listOf("ensure", "local"), order)
        assertEquals(listOf("local:abc"), ids)
    }
}
