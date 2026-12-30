package com.prism.music.data.enhance

import com.prism.music.sync.EnhanceOffloadClient
import com.prism.music.data.lyrics.LyricLine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import kotlin.math.max

/** One unit the PC was asked to time: what's said ([spoken]), what's shown ([clean]), and where it sits. */
@Serializable
data class PcAlignPlanUnit(
    val spoken: String,
    val clean: String,
    val line: Int,
    val start: Int,
    val end: Int,
    val group: Int,
)

/** One piece of the song ([fromMs]..[toMs], song ms) and the units in it, in order. */
@Serializable
data class PcAlignPlanPiece(val fromMs: Long, val toMs: Long, val units: List<PcAlignPlanUnit>)

/**
 * Exactly what the phone asks the PC to time (docs/pc-library-sync.md, "Lyrics timed on the PC"). The readings come
 * from the furigana dictionary and the listener's choices, so they can't be rebuilt safely later: the phone keeps the
 * plan it sent (by song id and [PcAlignFinish.planHash]) and finishes the PC's answers against it.
 */
@Serializable
data class PcAlignPlan(val pieces: List<PcAlignPlanPiece>) {
    /** Whether any unit is said differently from how it's written (a reading): then the kanji as written go too. */
    val readings: Boolean get() = pieces.any { p -> p.units.any { it.spoken != it.clean } }

    /** The pieces as the PC is asked to time them by readings. */
    fun spokenPieces(): List<EnhanceOffloadClient.JobPiece> = pieces.map { p -> EnhanceOffloadClient.JobPiece(p.fromMs, p.toMs, p.units.map { it.spoken }) }

    /** The same pieces with the kanji as written. */
    fun writtenPieces(): List<EnhanceOffloadClient.JobPiece> = pieces.map { p -> EnhanceOffloadClient.JobPiece(p.fromMs, p.toMs, p.units.map { it.clean }) }

    val unitCount: Int get() = pieces.sumOf { it.units.size }

    companion object {
        /** The plan for the units [LyricsUnits.perCharacter] made per chunk, empty pieces and units left out by the caller. */
        internal fun of(sent: List<Pair<ChunkPlanner.Plan, List<AlignUnit>>>): PcAlignPlan = PcAlignPlan(
            sent.map { (p, units) ->
                PcAlignPlanPiece(p.fromMs, p.toMs, units.map { PcAlignPlanUnit(it.spoken, it.clean, it.line, it.start, it.end, it.group) })
            },
        )
    }
}

/**
 * Everything after the PC's answer, the same steps whether the phone waited for it (`alignOnPc`) or the PC timed the
 * song while the phone was away: the units given the answers' times, the readings or the kanji as written kept line by
 * line ([AlignRepair.pickByLine]), the lines brought back together and onto their own times, untangled and filled along
 * the voice, the quality check, and the overlay. The voice is read from the 20 ms RMS envelope ([AlignRepair.rmsFrames]
 * of the 16 kHz audio the PC aligned), which is all the PC has to send back. Pure: no Android, no I/O.
 */
object PcAlignFinish {
    /** The bar for the PC model's own confidence (it runs lower than the phone's). */
    const val MIN_CONFIDENCE = 0.2f
    /** Up to this long the song is aligned in one piece on the PC (the model's limit is five minutes). */
    const val WHOLE_SONG_MS = 290_000L
    /** A piece on the PC holds the whole song's units (the PC takes up to 8000 a job). */
    const val MAX_UNITS = 4000

    /**
     * What the PC is asked to time for [lines] (the enhancement's source, credit lines still in: they're left out here),
     * a song [durationMs] long, with Japanese [ruby] when the dictionary gave readings. Null when there's nothing to
     * time. One function for both the live job (`alignOnPc`) and the plan sent ahead (LIB_LYRICS).
     */
    fun plan(lines: List<LyricLine>, durationMs: Long, language: AlignLanguage, ruby: List<List<com.prism.music.data.lyrics.RubySpan>>?): PcAlignPlan? {
        val source = CreditLines.strip(lines)
        val whole = durationMs <= WHOLE_SONG_MS
        val plans = ChunkPlanner.plans(source, durationMs, language, if (whole) WHOLE_SONG_MS else ChunkPlanner.MAX_CHUNK_MS, ruby, maxUnits = MAX_UNITS)
        if (plans.isEmpty()) return null
        // A character at a time in Japanese and Chinese (what was measured, and what lets a long kana run follow the
        // voice). A unit with nothing to say (nothing left once cleaned) can't be timed: the phone's own aligner skips
        // them too.
        val sent = plans.map { p -> p to LyricsUnits.perCharacter(p.units, language).filter { it.spoken.isNotBlank() } }
            .filter { it.second.isNotEmpty() }
        return PcAlignPlan.of(sent)
    }

    /** What [finish] made: the repaired units, their certainty, the averaged confidence, the quality and the lines. */
    class Result(
        val units: List<AlignedUnit>,
        val certainty: FloatArray,
        val averageConfidence: Float,
        val quality: AlignmentQuality,
        val lines: List<AlignedLine>,
    )

    /**
     * Finishes the PC's answers for [plan]. [readings] is its answer for [PcAlignPlan.spokenPieces], [asWritten] (null
     * when not asked or it failed) for [PcAlignPlan.writtenPieces]; both one piece per plan piece, a time per unit.
     * [lyricLines] are the lyrics as shown (credit lines are left out here, as when the plan was made); [rms] is the
     * envelope of the audio that was aligned. Throws [IllegalArgumentException] when an answer doesn't fit the plan.
     */
    fun finish(
        plan: PcAlignPlan,
        readings: List<EnhanceOffloadClient.AlignedPiece>,
        asWritten: List<EnhanceOffloadClient.AlignedPiece>?,
        lyricLines: List<LyricLine>,
        rms: FloatArray,
        minConfidence: Float = MIN_CONFIDENCE,
    ): Result {
        val source = CreditLines.strip(lyricLines)
        val (byReading, readingCertainty) = timed(plan, readings)
        val (units, certainty) = asWritten?.let { w ->
            val (written, writtenCertainty) = timed(plan, w)
            AlignRepair.pickByLine(byReading, readingCertainty, written, writtenCertainty)
        } ?: (byReading to readingCertainty)
        val averageConfidence = when {
            units.isEmpty() -> 0f
            readings.any { it.certainty != null } -> certainty.average().toFloat()
            // A PC that doesn't say per unit: its pieces' own figures.
            else -> (plan.pieces.indices.sumOf { readings[it].confidence.toDouble() * plan.pieces[it].units.size } / units.size).toFloat()
        }
        val voiced = AlignRepair.voicedFromRms(rms)
        val loud = AlignRepair.voicedFromRms(rms, AlignRepair.ONSET_DB)
        // Lines brought back together, onto their own times, untangled where the model piled words up or guessed, then
        // every word given its length (AlignRepair, each found on a real song).
        val anchored = AlignRepair.anchor(AlignRepair.regroup(units, voiced), source)
        val repaired = AlignRepair.fill(AlignRepair.untangle(anchored, certainty, voiced), voiced, loud)
        val quality = AlignmentQualityCheck.evaluateRms(repaired, rms, averageConfidence, minConfidence)
        return Result(repaired, certainty, averageConfidence, quality, overlayLines(lyricLines, repaired, quality))
    }

    /** The units with one answer's times, and its certainty per unit (a PC that doesn't say: every unit is sure). */
    internal fun timed(plan: PcAlignPlan, answer: List<EnhanceOffloadClient.AlignedPiece>): Pair<List<AlignedUnit>, FloatArray> {
        require(answer.size >= plan.pieces.size) { "the answer has ${answer.size} pieces for ${plan.pieces.size}" }
        val units = ArrayList<AlignedUnit>(plan.unitCount)
        val certainty = FloatArray(plan.unitCount)
        var n = 0
        for ((k, p) in plan.pieces.withIndex()) {
            val piece = answer[k]
            require(piece.starts.size >= p.units.size && piece.ends.size >= p.units.size) {
                "piece $k has ${piece.starts.size}/${piece.ends.size} times for ${p.units.size} units"
            }
            for ((i, u) in p.units.withIndex()) {
                units += AlignedUnit(u.clean, u.start, u.end, u.group, piece.starts[i], max(piece.starts[i], piece.ends[i]), u.line)
                certainty[n++] = piece.certainty?.getOrNull(i) ?: 1f
            }
        }
        return units to certainty
    }

    /** The generated lines, preserving every original line's text and (when it has one) its own stamps. */
    fun overlayLines(source: List<LyricLine>, aligned: List<AlignedUnit>, quality: AlignmentQuality): List<AlignedLine> {
        val byLine = aligned.groupBy { it.line }
        val out = ArrayList<AlignedLine>(source.size)
        var previousEnd = 0L
        for ((i, line) in source.withIndex()) {
            val units = byLine[i].orEmpty()
            if (line.isGap || units.isEmpty()) {
                if (line.isGap) {
                    val start = if (line.timeMs >= 0) line.timeMs else previousEnd
                    val end = if (line.endMs > start) line.endMs else start
                    out += AlignedLine(i, line.text, start, end, isGap = true)
                    previousEnd = max(previousEnd, end)
                } else out += AlignedLine(i, line.text, line.timeMs, line.endMs)
                continue
            }
            val words = LyricsUnits.buildWords(units, line.text)
            if (words.isEmpty()) { out += AlignedLine(i, line.text, line.timeMs, line.endMs); continue }
            val start = if (line.timeMs >= 0) line.timeMs else words.first().startMs
            val end = if (line.endMs > line.timeMs) line.endMs else words.last().endMs
            out += AlignedLine(i, line.text, start, max(start + 1, end), words = words)
            previousEnd = max(previousEnd, end)
        }
        // A plain-text set has no stamps at all; the generated gaps keep the display's order sensible.
        if (source.all { it.timeMs < 0 }) {
            for (j in out.indices) {
                val l = out[j]
                if (!l.isGap || l.endMs > l.timeMs) continue
                val next = out.drop(j + 1).firstOrNull { !it.isGap && it.timeMs >= 0 }?.timeMs
                val start = out.take(j).lastOrNull { !it.isGap && it.endMs >= 0 }?.endMs ?: 0L
                out[j] = l.copy(timeMs = start, endMs = (next ?: start + 1_000).coerceAtLeast(start + 1))
            }
        }
        return out
    }

    /** Compact, key order as declared, no defaults to leave out: the canonical form [planHash] is taken over. */
    private val canonical = Json { encodeDefaults = true; prettyPrint = false }

    /** The plan's canonical JSON (what [planHash] hashes, and what the store keeps). */
    fun canonicalJson(plan: PcAlignPlan): String = canonical.encodeToString(PcAlignPlan.serializer(), plan)

    /**
     * The plan's identity: SHA-256 of its [canonicalJson] in UTF-8, the first 4 bytes read big-endian as an unsigned
     * 32-bit number (0..4294967295, kept in a Long). The phone makes it and the PC only echoes it back with its answer,
     * so it needs to be stable on the phone, not reproducible elsewhere; any change to a unit or a piece changes it.
     */
    fun planHash(plan: PcAlignPlan): Long {
        val d = MessageDigest.getInstance("SHA-256").digest(canonicalJson(plan).toByteArray(Charsets.UTF_8))
        return ((d[0].toLong() and 0xff) shl 24) or ((d[1].toLong() and 0xff) shl 16) or ((d[2].toLong() and 0xff) shl 8) or (d[3].toLong() and 0xff)
    }
}
