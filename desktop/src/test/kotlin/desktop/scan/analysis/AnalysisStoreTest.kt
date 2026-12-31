package desktop.scan.analysis

import com.prism.music.analysis.Descriptors
import com.prism.music.analysis.Similarity
import com.prism.music.analysis.SongFeatures
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.prefs.AnalysisPrefs
import desktop.data.DesktopDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The desktop AnalysisStore over a real temp Room database: needs/stale/record, tags, votes, signals, sleep score, packing. */
class AnalysisStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var database: DesktopDatabase
    private lateinit var dao: com.prism.music.data.db.AnalysisDao
    private lateinit var model: FakeTaggerModel
    private lateinit var scope: CoroutineScope
    private lateinit var store: AnalysisStore
    private var prefs = AnalysisPrefs(tagger = true)
    private var target: Float? = -14f
    private var taggerRuns = 0
    private var heard = FloatArray(YamnetTagger.CLASSES).also { it[148] = 0.8f; it[185] = 0.15f }

    private val fake = object : AudioTagger {
        override val id = YamnetTagger.ID
        override val version = YamnetTagger.VERSION
        override fun run(windows: List<FloatArray>, step: () -> Unit): TaggerOutput {
            taggerRuns++
            return TaggerOutput(heard.copyOf(), FloatArray(1024) { (it % 7).toFloat() }, 10)
        }
        override fun close() {}
    }

    private val features = SongFeatures(
        seconds = 200f, lufs = -20f, lra = 5f, maxMomentary = -14f, bpm = 70f, pulseClarity = 0.2f, onsetRate = 1.2f,
        percussive = 0.15f, centroidHz = 800f, rolloffHz = 1600f, segLoud = List(20) { -20f }, segBright = List(20) { 800f },
    )

    private val window = listOf(FloatArray(16_000 * 5))

    @Before fun setUp() {
        database = DesktopDatabase.open(File(tmp.newFolder(), "prism.db"))
        dao = database.db.analysis()
        model = FakeTaggerModel(true)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = makeStore()
        runBlocking { store.load() }
    }

    @After fun tearDown() {
        scope.cancel()
        database.close()
    }

    private fun makeStore() = AnalysisStore(dao, model, { prefs }, scope, { fake }, { target })

    @Test fun aRecordedSongNeedsNoMoreAndHasAScore() = runBlocking {
        assertTrue(store.needs("a"))
        store.record("a", null, features, window)
        assertFalse(store.needs("a"))
        assertTrue(store.has("a"))
        val score = store.sleepScore("a")
        assertNotNull(score)
        assertTrue("calm piano scores high: $score", score!! >= 70)
        assertEquals(1, store.count.value)
        val row = dao.get("a")!!
        assertEquals(Descriptors.VERSION, row.algorithmVersion)
        assertEquals(YamnetTagger.ID, row.taggerId)
        assertEquals(YamnetTagger.VERSION, row.taggerVersion)
        assertEquals(1024, row.embedding!!.size)
        assertEquals(YamnetTagger.CLASSES, row.scores!!.size)
        assertEquals(1, taggerRuns)
        assertNotNull(store.sleepResult("a"))
    }

    @Test fun aSongAnalysedByAnOlderVersionIsAnalysedAgain() = runBlocking {
        store.record("v", null, features, window)
        assertFalse(store.stale("v"))
        dao.put(dao.get("v")!!.copy(algorithmVersion = 1, sleepScore = 100))
        val fresh = makeStore()
        fresh.load()
        assertTrue("the old analysis still shows", fresh.has("v"))
        assertTrue("and is out of date", fresh.stale("v"))
        assertTrue(fresh.needs("v"))
        assertEquals(listOf("v"), fresh.oldIds())
        assertFalse(fresh.stale("never"))
        fresh.record("v", null, features, window)
        assertFalse(fresh.needs("v"))
        assertFalse(fresh.stale("v"))
        assertTrue(fresh.oldIds().isEmpty())
        assertEquals(Descriptors.VERSION, dao.get("v")!!.algorithmVersion)
    }

    @Test fun withoutTheTaggerASongIsAnalysedAgainOnceItIsOn() = runBlocking {
        prefs = AnalysisPrefs(tagger = false)
        store.record("b", null, features, window)
        assertEquals(0, taggerRuns)
        assertFalse(store.needs("b"))
        assertTrue(dao.tags("b").isEmpty())
        assertFalse(store.taggerReady())
        prefs = AnalysisPrefs(tagger = true)
        assertTrue("the tagger hasn't heard it", store.needs("b"))
        assertTrue(store.taggerReady())
    }

    @Test fun theListenersTagDecisionsOutliveReanalysis() = runBlocking {
        store.record("c", null, features, window)
        val tags = dao.tags("c").associateBy { it.tag }
        assertEquals(TagStatus.AUTO.ordinal, tags.getValue("instrument:piano").status)
        assertEquals(TagStatus.REVIEW.ordinal, tags.getValue("instrument:strings").status)
        store.setTagStatus("c", "instrument:strings", TagStatus.ACCEPTED)
        store.setTagStatus("c", "instrument:piano", TagStatus.REJECTED)
        heard[24] = 0.6f
        store.record("c", null, features, window)
        val again = dao.tags("c").associateBy { it.tag }
        assertEquals(TagStatus.REJECTED.ordinal, again.getValue("instrument:piano").status)
        assertEquals(TagStatus.ACCEPTED.ordinal, again.getValue("instrument:strings").status)
        assertEquals(TagStatus.AUTO.ordinal, again.getValue("vocals:singing").status)
        dao.replaceMachineTags("c", listOf(com.prism.music.data.db.SongAutoTagEntity("c", "mood:tender", "MOOD", 0.2f, "yamnet:1", 1, 1L)))
        assertEquals(listOf("c"), store.review(10).map { it.songId })
    }

    @Test fun theNormalizeSettingRescoresWithoutAnalysingAgain() = runBlocking {
        val loud = features.copy(
            lufs = -8f, maxMomentary = -3f, bpm = 128f, pulseClarity = 0.9f, onsetRate = 5f, percussive = 0.7f, centroidHz = 2500f,
        )
        store.record("n1", null, loud, window)
        val equalized = store.sleepScore("n1")!!
        target = null
        val asRecorded = store.sleepScore("n1")!!
        assertTrue("as recorded $asRecorded should be held back more than equalized $equalized", asRecorded < equalized)
        assertEquals(1, store.count.value)
        assertEquals(1, taggerRuns)
    }

    @Test fun aVoteMovesTheScoreAndCanBeTakenBack() = runBlocking {
        store.record("d", null, features.copy(lufs = -8f, onsetRate = 5f, pulseClarity = 0.9f, percussive = 0.7f, bpm = 128f), window)
        val before = store.sleepScore("d")!!
        store.setVote("d", 1)
        assertEquals((before + SleepScore.VOTE_SHIFT).coerceAtMost(100), store.sleepScore("d"))
        assertEquals(1, store.vote("d"))
        store.setVote("d", 0)
        assertEquals(before, store.sleepScore("d"))
        assertEquals(0, store.vote("d"))
    }

    @Test fun theSongItPlayedForGetsTheFormsAnalysis() = runBlocking {
        store.record("video1", "song1", features, window)
        assertTrue(store.has("video1") && store.has("song1"))
        assertEquals(dao.get("video1")!!.featuresJson, dao.get("song1")!!.featuresJson)
        assertEquals(2, store.count.value)
    }

    @Test fun queuedSongsAndSignalsAreCounted() = runBlocking {
        dao.bump("e", queued = 1)
        dao.bump("e", queued = 1, sleepSkips = 1)
        assertEquals(2, store.queuedCounts()["e"])
        assertEquals(1, dao.signal("e")!!.sleepSkips)
        store.noteQueued(listOf("f", "f"))
        val deadline = System.currentTimeMillis() + 3_000
        while (store.queuedCounts()["f"] != 1 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, store.queuedCounts()["f"])
    }

    @Test fun forgettingLoadedIdsLetsThemBeAnalysedAgain() = runBlocking {
        store.record("g", null, features, window)
        assertTrue(store.has("g"))
        dao.put(dao.get("g")!!.copy(songId = "g2"))
        store.forgetLoaded(listOf("g"))
        assertFalse(store.has("g"))
        assertTrue(store.needs("g"))
    }

    @Test fun packedScoresAndEmbeddingsStayFinite() {
        val s = FloatArray(521) { it / 520f }
        val back = AnalysisStore.unpackScores(AnalysisStore.packScores(s))
        for (i in s.indices) assertEquals(s[i], back[i], 1f / 255)
        val odd = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -0.5f, 0.5f, 2f)
        val packedOdd = AnalysisStore.packScores(odd)
        assertTrue(AnalysisStore.unpackScores(packedOdd).all { it.isFinite() && it in 0f..1f })

        val e = FloatArray(1024) { kotlin.math.sin(it * 0.37).toFloat() + 1.2f }
        val packed = AnalysisStore.packEmbedding(e)
        assertEquals(1024, packed.size)
        assertTrue(Similarity.cosine(e, AnalysisStore.unpackEmbedding(packed)) > 0.999)
        val oddEmbedding = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -0.2f, 0.3f)
        assertTrue(AnalysisStore.unpackEmbedding(AnalysisStore.packEmbedding(oddEmbedding)).all { it.isFinite() })
        assertTrue(AnalysisStore.packScores(FloatArray(0)).isEmpty())
        assertTrue(AnalysisStore.unpackEmbedding(ByteArray(4)).all { it.isFinite() })
    }

    @Test fun yamnetModelStateIsHonestAndLocal() {
        val root = tmp.newFolder("yamnet-model")
        val m = YamnetAnalysisTagger(root)
        assertFalse(m.ready())
        assertTrue(m.state.value is TaggerModelState.Missing)
        val dir = File(root, "models/yamnet")
        dir.mkdirs()
        File(dir, "yamnet.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, ".ready").writeText("x")
        val ready = YamnetAnalysisTagger(root)
        assertTrue(ready.ready())
        assertEquals(TaggerModelState.Ready, ready.state.value)
        ready.delete()
        assertFalse(ready.ready())
        assertEquals(TaggerModelState.Missing, ready.state.value)
        assertFalse(NoTaggerModel.ready())
    }
}

/** A test tagger model: ready flag and download result under test control. */
class FakeTaggerModel(var ready: Boolean = true, var downloadWorks: Boolean = true) : AnalysisTaggerModel {
    override val state: StateFlow<TaggerModelState> = MutableStateFlow<TaggerModelState>(if (ready) TaggerModelState.Ready else TaggerModelState.Missing)
    var downloads = 0
    override fun ready(): Boolean = ready
    override suspend fun download(): Boolean {
        downloads++
        if (downloadWorks) {
            ready = true
            (state as MutableStateFlow).value = TaggerModelState.Ready
        } else {
            (state as MutableStateFlow).value = TaggerModelState.Failed("offline")
        }
        return downloadWorks
    }
    override fun delete() {
        ready = false
        (state as MutableStateFlow).value = TaggerModelState.Missing
    }
    override fun open(): AudioTagger? = null
}
