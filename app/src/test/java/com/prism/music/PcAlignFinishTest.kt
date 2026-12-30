package com.prism.music

import com.prism.music.sync.EnhanceOffloadClient
import com.prism.music.data.enhance.AlignLanguage
import com.prism.music.data.enhance.AlignRepair
import com.prism.music.data.enhance.AlignUnit
import com.prism.music.data.enhance.AlignedUnit
import com.prism.music.data.enhance.AlignmentQuality
import com.prism.music.data.enhance.AlignmentQualityCheck
import com.prism.music.data.enhance.ChunkPlanner
import com.prism.music.data.enhance.CreditLines
import com.prism.music.data.enhance.EnhanceStore
import com.prism.music.data.enhance.LyricsUnits
import com.prism.music.data.enhance.PcAlignFinish
import com.prism.music.data.enhance.PcAlignPlan
import com.prism.music.data.enhance.PcAlignPlanUnit
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.RubySpan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The PC's answers finished on the phone (docs/pc-library-sync.md, "Lyrics timed on the PC"): [PcAlignFinish.finish]
 * from the 20 ms RMS envelope gives exactly what `alignOnPc` made from the audio before it was moved out, the RMS
 * overloads equal the audio versions bit for bit, and the kept plan is keyed by a stable hash.
 */
class PcAlignFinishTest {
    // ------------------------------------------------------------------ a song

    private val lines = listOf(
        LyricLine(0, "作詞：やなぎなぎ", 900),
        LyricLine(1_000, "春風が吹いて", 4_000),
        LyricLine(5_000, "君の声を聴いた", 9_000),
        LyricLine(9_000, "", 12_000, isGap = true),
        LyricLine(12_000, "夜空に光る星", 16_000),
        LyricLine(16_500, "ありがとう", 19_000),
    )

    private val ruby = listOf(
        emptyList(),
        listOf(RubySpan(0, 2, "しゅんぷう"), RubySpan(3, 4, "ふ")),
        listOf(RubySpan(0, 1, "きみ"), RubySpan(2, 3, "こえ"), RubySpan(4, 5, "き")),
        emptyList(),
        listOf(RubySpan(0, 2, "よぞら"), RubySpan(3, 4, "ひか"), RubySpan(5, 6, "ほし")),
        emptyList(),
    )

    private val durationMs = 20_000L

    /** What alignOnPc sends: the chunk plans, a character at a time, units with nothing to say left out. */
    private fun sent(maxChunkMs: Long): List<Pair<ChunkPlanner.Plan, List<AlignUnit>>> {
        val source = CreditLines.strip(lines)
        return ChunkPlanner.plans(source, durationMs, AlignLanguage.JAPANESE, maxChunkMs, ruby, maxUnits = 4000)
            .map { p -> p to LyricsUnits.perCharacter(p.units, AlignLanguage.JAPANESE).filter { it.spoken.isNotBlank() } }
            .filter { it.second.isNotEmpty() }
    }

    /** Voice (a sung tone with noise) where the lines are, a hum and a few clicks elsewhere, and a partial last frame. */
    private fun audio(seed: Long = 7): FloatArray {
        val r = Random(seed)
        val n = (durationMs * 16).toInt() + 123
        val sung = listOf(1_100L..3_900L, 5_050L..6_700L, 7_000L..8_950L, 12_300L..15_800L, 16_600L..18_700L)
        return FloatArray(n) { i ->
            val ms = i / 16L
            val hum = 0.002f * r.nextGaussian().toFloat()
            when {
                sung.any { ms in it } -> (0.3 * sin(2 * PI * 220.0 * i / 16_000.0)).toFloat() + 0.05f * r.nextGaussian().toFloat()
                ms % 2_300 < 30 -> 0.2f * r.nextGaussian().toFloat() // a click: under three frames
                else -> hum
            }
        }
    }

    /**
     * An answer the way the PC's model gives one: words roughly through their line, some with no length, a line's
     * first character left behind across the break, a line off its own time, some it was guessing about.
     */
    private fun answer(plan: PcAlignPlan, seed: Long, withCertainty: Boolean, sureLine: Int = -1): List<EnhanceOffloadClient.AlignedPiece> {
        val r = Random(seed)
        return plan.pieces.map { p ->
            val starts = LongArray(p.units.size)
            val ends = LongArray(p.units.size)
            val certainty = FloatArray(p.units.size)
            for ((i, u) in p.units.withIndex()) {
                val line = lines[u.line]
                val inLine = p.units.filter { it.line == u.line }
                val k = inLine.indexOf(u)
                val shift = if (u.line == 5) 650L else 0L // the whole line late
                val span = (line.endMs - line.timeMs - 400) / inLine.size
                var s = line.timeMs + 150 + span * k + shift + r.nextInt(80) - 40
                var e = s + span - r.nextInt(120)
                if (r.nextInt(7) == 0) e = s // no length
                if (u.line == 4 && k == 0) { s = 8_700; e = 8_700 } // left with the line before, across the break
                if (u.line == 2 && k in 3..5) { s = starts[i - 1].coerceAtLeast(5_000) + 20; e = s + 10 } // piled up
                starts[i] = max(0, s); ends[i] = max(0, e)
                certainty[i] = when {
                    u.line == sureLine -> 0.5f + r.nextFloat() * 0.2f
                    u.line == 1 -> 0.05f + r.nextFloat() * 0.06f // a reading that isn't what's sung
                    r.nextInt(9) == 0 -> 0.08f
                    else -> 0.15f + r.nextFloat() * 0.6f
                }
            }
            EnhanceOffloadClient.AlignedPiece(0.2f + r.nextFloat() * 0.3f, starts, ends, if (withCertainty) certainty else null)
        }
    }

    // ------------------------------------------------------------------ the path as it was, verbatim

    /** AlignRepair.voiced before the RMS overload. */
    private fun legacyVoiced(audio16k: FloatArray, thresholdDb: Float = AlignRepair.VOICE_DB): BooleanArray {
        val frame = 16 * AlignRepair.FRAME_MS
        val n = audio16k.size / frame
        if (n == 0) return BooleanArray(0)
        val rms = FloatArray(n)
        for (i in 0 until n) {
            var s = 0.0
            for (k in i * frame until (i + 1) * frame) s += audio16k[k] * audio16k[k]
            rms[i] = sqrt(s / frame).toFloat() + 1e-9f
        }
        val loud = rms.sorted()[((n - 1) * 0.95).toInt()]
        val on = BooleanArray(n) { 20 * log10(rms[it] / loud) > thresholdDb }
        val out = BooleanArray(n)
        var i = 0
        while (i < n) {
            if (!on[i]) { i++; continue }
            var j = i
            while (j < n && on[j]) j++
            if (j - i >= 3) for (k in i until j) out[k] = true
            i = j
        }
        return out
    }

    /** AlignmentQualityCheck.evaluate before the RMS overload. */
    private fun legacyEvaluate(aligned: List<AlignedUnit>, audio16k: FloatArray, averageConfidence: Float, minConfidence: Float = 0.55f): AlignmentQuality {
        if (aligned.isEmpty()) return AlignmentQuality(reliable = false, reasons = listOf("no_words"))
        val reasons = ArrayList<String>()
        var ordered = 0
        var pairs = 0
        var empty = 0
        for (i in aligned.indices) {
            val a = aligned[i]
            if (a.endMs <= a.startMs) empty++
            if (i > 0) {
                pairs++
                val b = aligned[i - 1]
                if (a.startMs + 60 >= b.startMs && a.endMs + 60 >= b.endMs) ordered++
            }
        }
        val monotonic = if (pairs == 0) 1f else ordered.toFloat() / pairs
        val emptyShare = empty.toFloat() / aligned.size
        if (monotonic < 0.85f) reasons += "timing_out_of_order"
        if (emptyShare > 0.08f) reasons += "empty_words"
        val perUnit = aligned.map { max(1e-3f, (it.endMs - it.startMs).toFloat() / AlignmentQualityCheck.syllables(it.clean)) }
        val sorted = perUnit.sorted()
        val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
        var consistent = 0
        for (v in perUnit) if (v >= median * 0.2f && v <= median * 5f) consistent++
        val phonetic = consistent.toFloat() / perUnit.size
        if (phonetic < 0.7f) reasons += "word_lengths_irregular"
        val frame = 320
        val rms = FloatArray(max(1, audio16k.size / frame))
        var total = 0.0
        for (i in rms.indices) {
            var s = 0.0
            for (k in i * frame until min(audio16k.size, (i + 1) * frame)) s += audio16k[k] * audio16k[k]
            rms[i] = sqrt(s / frame).toFloat()
            total += rms[i]
        }
        val threshold = max(0.004f, (total / rms.size).toFloat() * 0.25f)
        var activeWords = 0
        var coverage = 0.0
        for (u in aligned) {
            val from = (u.startMs / 20).toInt().coerceIn(0, rms.size - 1)
            val to = (u.endMs / 20).toInt().coerceIn(from + 1, rms.size)
            var on = 0
            for (i in from until to) if (rms[i] > threshold) on++
            val share = on.toFloat() / (to - from)
            coverage += share
            if (share >= 0.25f) activeWords++
        }
        val activity = (coverage / aligned.size).toFloat()
        if (activity < 0.5f) reasons += "words_in_silence"
        val score = (0.40f * averageConfidence + 0.18f * phonetic + 0.22f * monotonic + 0.20f * activity).coerceIn(0f, 1f)
        val reliable = averageConfidence >= minConfidence && phonetic >= 0.6f && monotonic >= 0.8f && activity >= 0.45f && emptyShare <= 0.15f
        if (!reliable && reasons.isEmpty()) reasons += "low_confidence"
        return AlignmentQuality(averageConfidence, phonetic, monotonic, activity, score, reliable, reasons)
    }

    private class Old(val units: List<AlignedUnit>, val certainty: FloatArray, val confidence: Float, val quality: AlignmentQuality, val lines: List<com.prism.music.data.enhance.AlignedLine>)

    /** alignOnPc's tail as it was, on the audio itself. */
    private fun oldTail(
        sent: List<Pair<ChunkPlanner.Plan, List<AlignUnit>>>,
        answer: List<EnhanceOffloadClient.AlignedPiece>,
        written: List<EnhanceOffloadClient.AlignedPiece>?,
        audio: FloatArray,
    ): Old {
        val source = CreditLines.strip(lines)
        fun timed(answer: List<EnhanceOffloadClient.AlignedPiece>): Pair<List<AlignedUnit>, FloatArray> {
            val units = ArrayList<AlignedUnit>()
            val certainty = ArrayList<Float>()
            for ((k, pair) in sent.withIndex()) {
                val piece = answer[k]
                for ((i, u) in pair.second.withIndex()) {
                    units += AlignedUnit(u.clean, u.start, u.end, u.group, piece.starts[i], max(piece.starts[i], piece.ends[i]), u.line)
                    certainty += piece.certainty?.getOrNull(i) ?: 1f
                }
            }
            return units to certainty.toFloatArray()
        }
        val (byReading, readingCertainty) = timed(answer)
        val (units, certainty) = written?.let { w ->
            val (asWritten, writtenCertainty) = timed(w)
            AlignRepair.pickByLine(byReading, readingCertainty, asWritten, writtenCertainty)
        } ?: (byReading to readingCertainty)
        val averageConfidence = when {
            units.isEmpty() -> 0f
            answer.any { it.certainty != null } -> certainty.average().toFloat()
            else -> (answer.indices.sumOf { answer[it].confidence.toDouble() * sent[it].second.size } / units.size).toFloat()
        }
        val voiced = legacyVoiced(audio)
        val loud = legacyVoiced(audio, AlignRepair.ONSET_DB)
        val anchored = AlignRepair.anchor(AlignRepair.regroup(units, voiced), source)
        val repaired = AlignRepair.fill(AlignRepair.untangle(anchored, certainty, voiced), voiced, loud)
        val quality = legacyEvaluate(repaired, audio, averageConfidence, minConfidence = 0.2f)
        return Old(repaired, certainty, averageConfidence, quality, PcAlignFinish.overlayLines(lines, repaired, quality))
    }

    private fun assertSame(old: Old, new: PcAlignFinish.Result) {
        assertEquals(old.units, new.units)
        assertArrayEquals(old.certainty, new.certainty, 0f)
        assertEquals(old.confidence.toRawBits(), new.averageConfidence.toRawBits())
        assertEquals(old.quality, new.quality)
        assertEquals(old.lines, new.lines)
    }

    // ------------------------------------------------------------------ equivalence

    @Test fun finishFromTheEnvelopeIsTheOldTailOnTheAudio_withBothAnswers() {
        val audio = audio()
        for (chunk in listOf(290_000L, 8_000L)) {
            val sent = sent(chunk)
            val plan = PcAlignPlan.of(sent)
            assertTrue(plan.readings)
            assertEquals(chunk < 290_000L, plan.pieces.size > 1)
            val readings = answer(plan, 1, withCertainty = true)
            val written = answer(plan, 2, withCertainty = true, sureLine = 1)
            val old = oldTail(sent, readings, written, audio)
            val new = PcAlignFinish.finish(plan, readings, written, lines, AlignRepair.rmsFrames(audio))
            assertSame(old, new)
            // Line 1 was taken as written (the model was surer of it), the rest by readings.
            val (_, writtenCertainty) = PcAlignFinish.timed(plan, written)
            val lineOne = plan.pieces.flatMap { it.units }.indices.filter { plan.pieces.flatMap { p -> p.units }[it].line == 1 }
            assertTrue(lineOne.isNotEmpty() && lineOne.all { new.certainty[it] == writtenCertainty[it] })
            // The repairs really ran: the written line was taken, and units moved from where the model put them.
            assertTrue(new.units.zip(PcAlignFinish.timed(plan, readings).first).any { (a, b) -> a != b })
            assertTrue(new.lines.any { it.words.isNotEmpty() })
        }
    }

    @Test fun finishFromTheEnvelopeIsTheOldTailOnTheAudio_readingsOnlyAndNoCertainty() {
        val audio = audio(11)
        val sent = sent(290_000L)
        val plan = PcAlignPlan.of(sent)
        for (withCertainty in listOf(true, false)) {
            val readings = answer(plan, 3, withCertainty)
            assertSame(oldTail(sent, readings, null, audio), PcAlignFinish.finish(plan, readings, null, lines, AlignRepair.rmsFrames(audio)))
        }
    }

    @Test fun anAnswerThatDoesNotFitThePlanIsRefused() {
        val plan = PcAlignPlan.of(sent(290_000L))
        val short = plan.pieces.map { EnhanceOffloadClient.AlignedPiece(0.5f, LongArray(1), LongArray(1)) }
        val e = runCatching { PcAlignFinish.finish(plan, short, null, lines, FloatArray(10)) }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }

    // ------------------------------------------------------------------ RMS overloads

    @Test fun theRmsOverloadsEqualTheAudioVersionsBitForBit() {
        val r = Random(42)
        val units = (0 until 40).map { i ->
            val s = (i * 450L + r.nextInt(200))
            AlignedUnit("あ", 0, 1, i, s, s + r.nextInt(500), i / 5)
        }
        for (size in listOf(0, 100, 319, 320, 641, 16_000, 160_000 + 77)) {
            val audio = FloatArray(size) { i ->
                val loud = (i / 4_000) % 3 != 0
                (if (loud) 0.4f else 0.003f) * r.nextGaussian().toFloat()
            }
            for (db in listOf(AlignRepair.VOICE_DB, AlignRepair.ONSET_DB, -40f)) {
                val legacy = legacyVoiced(audio, db)
                assertArrayEquals(legacy, AlignRepair.voiced(audio, db))
                assertArrayEquals(legacy, AlignRepair.voicedFromRms(AlignRepair.rmsFrames(audio), db))
            }
            for (confidence in listOf(0.1f, 0.6f)) {
                val legacy = legacyEvaluate(units, audio, confidence)
                assertEquals(legacy, AlignmentQualityCheck.evaluate(units, audio, confidence))
                // Under one frame the audio version reads the partial frame; the envelope has none to give.
                if (size == 0 || size >= 320) assertEquals(legacy, AlignmentQualityCheck.evaluateRms(units, AlignRepair.rmsFrames(audio), confidence))
            }
            assertEquals(size / 320, AlignRepair.rmsFrames(audio).size)
        }
    }

    // ------------------------------------------------------------------ the plan

    private fun fixedPlan() = PcAlignPlan.of(sent(290_000L))

    @Test fun thePlanHashIsStableAndChangesWithAnyUnit() {
        val plan = fixedPlan()
        val hash = PcAlignFinish.planHash(plan)
        assertTrue(hash in 0L..0xffffffffL)
        // The same plan rebuilt, and read back from its JSON, has the same hash.
        assertEquals(hash, PcAlignFinish.planHash(fixedPlan()))
        val back = kotlinx.serialization.json.Json.decodeFromString(PcAlignPlan.serializer(), PcAlignFinish.canonicalJson(plan))
        assertEquals(plan, back)
        assertEquals(hash, PcAlignFinish.planHash(back))
        // Across runs: this literal is the hash of this song's plan; a change to the hash or the plan's form shows here.
        assertEquals(STABLE_HASH, hash)
        // Any field of any unit, or a piece's span.
        val u = plan.pieces[0].units[3]
        val changes = listOf<(PcAlignPlanUnit) -> PcAlignPlanUnit>(
            { it.copy(spoken = it.spoken + "ー") }, { it.copy(clean = it.clean + "ー") }, { it.copy(line = it.line + 1) },
            { it.copy(start = it.start + 1) }, { it.copy(end = it.end + 1) }, { it.copy(group = it.group + 1) },
        )
        for (change in changes) {
            val units = plan.pieces[0].units.toMutableList().also { it[3] = change(u) }
            val other = plan.copy(pieces = listOf(plan.pieces[0].copy(units = units)) + plan.pieces.drop(1))
            assertNotEquals(hash, PcAlignFinish.planHash(other))
        }
        assertNotEquals(hash, PcAlignFinish.planHash(plan.copy(pieces = listOf(plan.pieces[0].copy(toMs = plan.pieces[0].toMs + 1)))))
    }

    @Test fun theStoreKeepsAPlanBySongAndHash() {
        val dir: File = Files.createTempDirectory("prism-pcplan-test").toFile().apply { deleteOnExit() }
        val plan = fixedPlan()
        val hash = EnhanceStore(dir).putPcPlan("song/1", plan)
        assertEquals(PcAlignFinish.planHash(plan), hash)
        // A new store over the same folder (an app restart) reads it back.
        val store = EnhanceStore(dir)
        assertEquals(plan, store.pcPlan("song/1", hash))
        assertNull(store.pcPlan("song/1", hash xor 1))
        assertNull(store.pcPlan("song/2", hash))
        // A file that isn't the plan its name says any more doesn't pass for it.
        val other = plan.copy(pieces = plan.pieces.map { it.copy(fromMs = it.fromMs + 1) })
        val otherHash = store.putPcPlan("song/1", other)
        File(File(File(dir, "lyrics-enhance"), "pc-plans"), "song_1-%08x.json".format(hash))
            .writeText(PcAlignFinish.canonicalJson(other))
        assertNull(store.pcPlan("song/1", hash))
        assertEquals(other, store.pcPlan("song/1", otherHash))
        assertTrue(store.deletePcPlan("song/1", otherHash))
        assertNull(store.pcPlan("song/1", otherHash))
    }

    private companion object {
        const val STABLE_HASH = 1_987_803_632L
    }
}
