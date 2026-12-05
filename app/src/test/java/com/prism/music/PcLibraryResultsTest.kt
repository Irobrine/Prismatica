package com.prism.music

import com.prism.music.bridge.BridgeLibraryProtocol
import com.prism.music.bridge.BridgeProtocol
import com.prism.music.bridge.PcResultHost
import com.prism.music.bridge.PcResultIntake
import com.prism.music.bridge.keptPlanHash
import com.prism.music.bridge.mayAskResult
import com.prism.music.bridge.wirePlan
import com.prism.music.bridge.wirePlanHash
import com.prism.music.data.enhance.AlignLanguage
import com.prism.music.data.enhance.AlignRepair
import com.prism.music.data.enhance.AlignmentRecord
import com.prism.music.data.enhance.EnhanceKeys
import com.prism.music.data.enhance.EnhanceStore
import com.prism.music.data.enhance.PcAlignFinish
import com.prism.music.data.enhance.PcAlignPlan
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.lyrics.RubySpan
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.LyricsSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

/**
 * Lyrics the PC timed while the phone was away (docs/pc-library-sync.md, "Lyrics timed on the PC"): a result is stale
 * when what it was made from has changed, the phone's own words win when they're newer or the listener asked for them,
 * and a stored result is exactly what the live job would have made from the same answers.
 */
class PcLibraryResultsTest {
    private val song = Song("song1", "春風", durationSec = 20)
    private val lines = listOf(
        LyricLine(1_000, "春風が吹いて", 4_000),
        LyricLine(5_000, "君の声を聴いた", 9_000),
        LyricLine(9_000, "", 12_000, isGap = true),
        LyricLine(12_000, "夜空に光る星", 16_000),
        LyricLine(16_500, "ありがとう", 19_000),
    )
    private val ruby = listOf(
        listOf(RubySpan(0, 2, "しゅんぷう"), RubySpan(3, 4, "ふ")),
        listOf(RubySpan(0, 1, "きみ"), RubySpan(2, 3, "こえ"), RubySpan(4, 5, "き")),
        emptyList(),
        listOf(RubySpan(0, 2, "よぞら"), RubySpan(3, 4, "ひか"), RubySpan(5, 6, "ほし")),
        emptyList(),
    )
    private val lyrics = Lyrics(LyricsSource.entries.first(), true, lines)
    private val plan: PcAlignPlan = PcAlignFinish.plan(lines, 20_000, AlignLanguage.JAPANESE, ruby)!!
    private val planHash = PcAlignFinish.planHash(plan)

    private fun audio(): FloatArray {
        val r = Random(5)
        val sung = listOf(1_100L..3_900L, 5_050L..8_950L, 12_300L..15_800L, 16_600L..18_700L)
        return FloatArray(320_000) { i ->
            if (sung.any { i / 16L in it }) (0.3 * sin(2 * PI * 220.0 * i / 16_000.0)).toFloat() + 0.05f * r.nextGaussian().toFloat()
            else 0.002f * r.nextGaussian().toFloat()
        }
    }

    private fun answer(seed: Long): List<BridgeProtocol.AlignedPiece> {
        val r = Random(seed)
        return plan.pieces.map { p ->
            val starts = LongArray(p.units.size); val ends = LongArray(p.units.size); val cert = FloatArray(p.units.size)
            for ((i, u) in p.units.withIndex()) {
                val line = lines[u.line]
                val inLine = p.units.filter { it.line == u.line }
                val span = (line.endMs - line.timeMs - 400) / inLine.size
                starts[i] = line.timeMs + 150 + span * inLine.indexOf(u) + r.nextInt(60)
                ends[i] = if (r.nextInt(6) == 0) starts[i] else starts[i] + span - r.nextInt(100)
                cert[i] = if (u.line == 0) 0.06f else 0.15f + r.nextFloat() * 0.6f
            }
            BridgeProtocol.AlignedPiece(0.3f, starts, ends, cert)
        }
    }

    private val rms = AlignRepair.rmsFrames(audio())
    private val readings = answer(1)
    private val written = answer(2)

    private fun result(
        lyricsHash: String = EnhanceKeys.lyricsHash(lyrics),
        audioKey: String = EnhanceKeys.audioKey(song),
        fingerprint: String = "fp",
        hash: Long = planHash,
        created: Long = 2_000,
    ) = BridgeLibraryProtocol.LibResult(
        song.id, lyricsHash, audioKey, AlignLanguage.JAPANESE.name, true, fingerprint, "qwen3-fa", "polarformer",
        wirePlanHash(hash), created, readings, written, rms,
    )

    private class Host(
        var plan: PcAlignPlan?,
        var song: Song?,
        var lyrics: Lyrics?,
        var known: String? = null,
        var own: AlignmentRecord? = null,
        var asked: Boolean = false,
    ) : PcResultHost {
        val put = ArrayList<AlignmentRecord>()
        val deleted = ArrayList<Long>()
        var overlays = 0
        override fun plan(songId: String, planHash: Long) = plan?.takeIf { PcAlignFinish.planHash(it) == planHash }
        override fun deletePlan(songId: String, planHash: Long) { deleted += planHash }
        override suspend fun song(songId: String) = song
        override suspend fun source(song: Song) = lyrics
        override fun knownFingerprint(songId: String) = known
        override fun own(songId: String) = own
        override fun current(record: AlignmentRecord, song: Song, lyricsHash: String) =
            record.lyricsHash == lyricsHash && record.audioKey == EnhanceKeys.audioKey(song)
        override fun listenerAsked(songId: String) = asked
        override fun settingsKey(language: String) = EnhanceKeys.settingsKey(true, language)
        override fun put(record: AlignmentRecord) { put += record }
        override fun overlayChanged() { overlays++ }
    }

    private fun host() = Host(plan, song, lyrics)
    private fun take(h: Host, r: BridgeLibraryProtocol.LibResult) = runBlocking { PcResultIntake(h).take(r) }

    private fun ownRecord(version: String, created: Long) = AlignmentRecord(
        song.id, EnhanceKeys.lyricsHash(lyrics), EnhanceKeys.audioKey(song), "fp", version, createdAt = created,
    )

    // ------------------------------------------------------------------ stored

    @Test fun aStoredResultIsWhatTheLiveJobMakesFromTheSameAnswers() {
        val h = host()
        val o = take(h, result())
        assertEquals(BridgeLibraryProtocol.RESULT_STORED, o.ack)
        val record = h.put.single()
        assertEquals(1, h.overlays)
        // alignOnPc's tail on the audio the PC aligned, with the same answers.
        val live = PcAlignFinish.finish(plan, readings, written, lyrics.lines, AlignRepair.rmsFrames(audio()), PcAlignFinish.MIN_CONFIDENCE)
        assertEquals(live.lines, record.lines)
        assertEquals(live.quality, record.quality)
        assertTrue(record.lines.any { it.words.isNotEmpty() })
        assertEquals("pc:qwen3-fa", record.modelVersion)
        assertEquals("fp", record.audioFingerprint)
        assertEquals(EnhanceKeys.lyricsHash(lyrics), record.lyricsHash)
        assertEquals(EnhanceKeys.audioKey(song), record.audioKey)
        assertEquals(EnhanceKeys.settingsKey(true, "JAPANESE"), record.settingsKey)
        assertEquals(2_000L, record.createdAt)
        assertTrue(record.usedVocals)
        // Its plan has done its work.
        assertEquals(listOf(planHash), h.deleted)
    }

    @Test fun anOlderPcRecordIsReplaced() {
        val h = host().apply { own = ownRecord("pc:qwen3-fa", 1_000) }
        assertEquals(BridgeLibraryProtocol.RESULT_STORED, take(h, result(created = 2_000)).ack)
    }

    @Test fun aRecordForOtherLyricsIsReplaced() {
        val h = host().apply { own = ownRecord("phone-v1", 9_000).copy(lyricsHash = "old") }
        assertEquals(BridgeLibraryProtocol.RESULT_STORED, take(h, result()).ack)
    }

    // ------------------------------------------------------------------ stale

    private fun assertStale(h: Host, r: BridgeLibraryProtocol.LibResult) {
        assertEquals(BridgeLibraryProtocol.RESULT_STALE, take(h, r).ack)
        assertTrue(h.put.isEmpty())
        assertEquals(0, h.overlays)
    }

    /** The phone couldn't tell: nothing is ACKed, and the plan stays for the next connection. */
    private fun assertUndecided(h: Host, r: BridgeLibraryProtocol.LibResult) {
        val o = take(h, r)
        assertTrue("undecided, not stale", o.undecided)
        assertEquals(PcResultIntake.NO_ACK, o.ack)
        assertTrue(h.put.isEmpty())
        assertEquals(0, h.overlays)
        assertTrue("the plan stays", h.deleted.isEmpty())
    }

    @Test fun aResultForOtherLyricsIsStale() {
        assertStale(host(), result(lyricsHash = "another"))
        // The lyrics changed on the phone since the plan went.
        val changed = Lyrics(lyrics.source, true, lines.map { it.copy(text = it.text + "!") })
        assertStale(host().apply { lyrics = changed }, result())
        // The lyrics can't be had now (offline): not a conflict, so nothing is said to the PC and it's asked again later.
        assertUndecided(host().apply { lyrics = null }, result())
    }

    @Test fun aResultForASongNotLoadedYetIsLeftForLater() {
        assertUndecided(host().apply { song = null }, result())
    }

    @Test fun aResultForAnotherAudioKeyIsStale() {
        assertStale(host(), result(audioKey = EnhanceKeys.audioKey(song.copy(durationSec = 21))))
        assertStale(host().apply { song = song!!.copy(durationSec = 21) }, result())
    }

    @Test fun aResultForAnotherRecordingIsStale() {
        assertStale(host().apply { known = "other" }, result(fingerprint = "fp"))
        // Before any measurement, or from a PC that didn't say, it isn't a conflict.
        assertEquals(BridgeLibraryProtocol.RESULT_STORED, take(host().apply { known = null }, result()).ack)
        assertEquals(BridgeLibraryProtocol.RESULT_STORED, take(host().apply { known = "fp" }, result(fingerprint = "")).ack)
    }

    @Test fun aResultWhosePlanIsGoneIsStale() {
        val h = host().apply { plan = null }
        assertStale(h, result())
        assertStale(host(), result(hash = planHash xor 1))
    }

    @Test fun aResultThatDoesNotFitItsPlanIsStale() {
        val short = readings.map { BridgeProtocol.AlignedPiece(0.3f, LongArray(1), LongArray(1)) }
        assertStale(host(), result().let { r ->
            BridgeLibraryProtocol.LibResult(r.songId, r.lyricsHash, r.audioKey, r.language, r.usedVocals, r.fingerprint, r.aligner, r.separator, r.planHash, r.createdUnixMs, short, null, r.rms)
        })
    }

    // ------------------------------------------------------------------ the phone's own kept

    @Test fun aNewerPcRecordOnThePhoneIsKept() {
        val h = host().apply { own = ownRecord("pc:qwen3-fa", 3_000) }
        assertEquals(BridgeLibraryProtocol.RESULT_KEPT_OWN, take(h, result(created = 2_000)).ack)
        assertTrue(h.put.isEmpty())
        assertEquals(listOf(planHash), h.deleted)
    }

    @Test fun whatTheListenerAskedForIsKept() {
        // Made by the phone's own aligner, which runs only when asked, however old.
        val phone = host().apply { own = ownRecord("qwen3-fa-q4-v1", 1) }
        assertEquals(BridgeLibraryProtocol.RESULT_KEPT_OWN, take(phone, result(created = 2_000)).ack)
        // A timing job of theirs queued or running.
        val job = host().apply { asked = true }
        assertEquals(BridgeLibraryProtocol.RESULT_KEPT_OWN, take(job, result()).ack)
        assertTrue(phone.put.isEmpty() && job.put.isEmpty())
    }

    // ------------------------------------------------------------------ the plan on the wire and in the store

    @Test fun thePlanGoesOnTheWireAsKeptAndComesBackByItsHash() {
        val wire = wirePlan(plan)
        assertEquals(plan.pieces.size, wire.size)
        for ((p, w) in plan.pieces.zip(wire)) {
            assertEquals(p.fromMs, w.fromMs); assertEquals(p.toMs, w.toMs)
            for ((u, v) in p.units.zip(w.units)) {
                assertEquals(u.spoken, v.spoken)
                assertEquals(if (u.clean == u.spoken) "" else u.clean, v.clean)
                assertEquals(listOf(u.line, u.start, u.end, u.group), listOf(v.line, v.start, v.end, v.group))
            }
        }
        // Readings went: some units are said differently from how they're written.
        assertTrue(wire.any { p -> p.units.any { it.clean.isNotEmpty() } })
        assertEquals(planHash, keptPlanHash(wirePlanHash(planHash)))
        val store = EnhanceStore(Files.createTempDirectory("prism-pcresult").toFile().apply { deleteOnExit() })
        val kept = store.putPcPlan(song.id, plan, song)
        assertEquals(plan, store.pcPlan(song.id, keptPlanHash(wirePlanHash(kept))))
        assertEquals(song, store.pcPlanSong(song.id))
    }

    // ------------------------------------------------------------------ the delivery's pause

    @Test fun theDeliveryGateStopsWhenPausedAndGoesOnWhenResumed() {
        assertTrue("something waits", mayAskResult(paused = false, waiting = 3, taken = 0, serial = 1, givenUpSerial = -1))
        assertFalse("paused", mayAskResult(paused = true, waiting = 3, taken = 0, serial = 1, givenUpSerial = -1))
        assertTrue("resumed", mayAskResult(paused = false, waiting = 3, taken = 0, serial = 1, givenUpSerial = -1))
        assertFalse("every result taken", mayAskResult(paused = false, waiting = 3, taken = 3, serial = 1, givenUpSerial = -1))
        assertFalse("that session gave up", mayAskResult(paused = false, waiting = 3, taken = 0, serial = 1, givenUpSerial = 1))
        assertTrue("a new session tries again", mayAskResult(paused = false, waiting = 3, taken = 0, serial = 2, givenUpSerial = 1))
    }

    @Test fun aSongKeepsOnlyItsNewestPlans() {
        val dir = Files.createTempDirectory("prism-pcresult").toFile().apply { deleteOnExit() }
        val store = EnhanceStore(dir)
        val hashes = (0 until EnhanceStore.MAX_PC_PLANS + 2).map { k ->
            val p = plan.copy(pieces = plan.pieces.map { it.copy(toMs = it.toMs + k) })
            val h = store.putPcPlan(song.id, p)
            java.io.File(java.io.File(java.io.File(dir, "lyrics-enhance"), "pc-plans"), "song1-%08x.json".format(h)).setLastModified(1_000_000L * (k + 1))
            h to p
        }
        // One more put prunes by age.
        store.putPcPlan("other", plan)
        val last = plan.copy(pieces = plan.pieces.map { it.copy(toMs = it.toMs + 99) })
        store.putPcPlan(song.id, last)
        assertNotNull(store.pcPlan(song.id, PcAlignFinish.planHash(last)))
        val left = hashes.count { (h, _) -> store.pcPlan(song.id, h) != null }
        assertEquals(EnhanceStore.MAX_PC_PLANS - 1, left)
        assertNull(store.pcPlan(song.id, hashes.first().first))
        assertNotNull(store.pcPlan("other", planHash))
    }
}
