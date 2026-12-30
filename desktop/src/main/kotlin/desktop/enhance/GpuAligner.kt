package desktop.enhance

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.Normalizer
import java.util.UUID
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * High-level GPU lyrics forced alignment (Qwen3-ForcedAligner-0.6B via [EnhanceEngine]) plus
 * post-alignment repair & finishing utilities matching the phone's `PcAlignFinish` / `AlignRepair`.
 */
class GpuAligner(private val engine: EnhanceEngine) {
    val isReady: Boolean get() = engine.status.value.canAlign
    val version: String get() = engine.status.value.alignerVersion
    val device: String get() = engine.status.value.detail

    /** Aligns [pieces] against 16 kHz mono float PCM [audio16k] on the GPU. */
    suspend fun alignAudio(
        audio16k: FloatArray,
        pieces: List<AlignPiece>,
        onProgress: (Float) -> Unit = {},
    ): List<AlignedPieceResult> {
        val workDir = File(engine.paths.work, "align-${UUID.randomUUID()}").apply { mkdirs() }
        val inFile = File(workDir, "in.pcm")
        try {
            withContext(Dispatchers.IO) {
                BufferedOutputStream(FileOutputStream(inFile), 1 shl 16).use { out ->
                    val bytes = ByteArray(16 * 1024)
                    var i = 0
                    while (i < audio16k.size) {
                        var n = 0
                        while (n < bytes.size && i < audio16k.size) {
                            val s = (audio16k[i].coerceIn(-1f, 1f) * 32767f).toInt()
                            bytes[n] = s.toByte()
                            bytes[n + 1] = (s shr 8).toByte()
                            n += 2
                            i++
                        }
                        out.write(bytes, 0, n)
                    }
                }
            }
            return alignPcm(inFile, 16_000, 1, pieces, onProgress)
        } finally {
            workDir.deleteRecursively()
        }
    }

    /** Aligns [pieces] against an existing 16-bit LE PCM file [inputPcm] on the GPU. */
    suspend fun alignPcm(
        inputPcm: File,
        sampleRate: Int,
        channels: Int,
        pieces: List<AlignPiece>,
        onProgress: (Float) -> Unit = {},
    ): List<AlignedPieceResult> {
        engine.ensureStarted()
        return engine.align(AlignRequest(inputPcm, sampleRate, channels, pieces), onProgress)
    }
}

/** One unit timed on the GPU: what's spoken, what's displayed, and its character range in [line]. */
data class AlignPlanUnit(
    val spoken: String,
    val clean: String,
    val line: Int,
    val start: Int,
    val end: Int,
    val group: Int,
)

data class AlignPlanPiece(val fromMs: Long, val toMs: Long, val units: List<AlignPlanUnit>)

data class AlignPlan(val pieces: List<AlignPlanPiece>) {
    val unitCount: Int get() = pieces.sumOf { it.units.size }
}

data class AlignedUnit(
    val clean: String,
    val start: Int,
    val end: Int,
    val group: Int,
    val startMs: Long,
    val endMs: Long,
    val line: Int = -1,
)

data class AlignLyricLine(
    val timeMs: Long,
    val text: String,
    val endMs: Long = -1L,
    val isGap: Boolean = false,
)

data class AlignedPart(val startMs: Long, val endMs: Long, val length: Int)

data class AlignedWord(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val parts: List<AlignedPart> = emptyList(),
)

data class AlignedLine(
    val index: Int,
    val text: String,
    val timeMs: Long,
    val endMs: Long,
    val isGap: Boolean = false,
    val words: List<AlignedWord> = emptyList(),
)

data class AlignmentQuality(
    val confidence: Float = 0f,
    val phonetic: Float = 1f,
    val monotonic: Float = 1f,
    val vocalActivity: Float = 1f,
    val score: Float = 0f,
    val reliable: Boolean = false,
    val reasons: List<String> = emptyList(),
)

data class AlignFinishResult(
    val units: List<AlignedUnit>,
    val certainty: FloatArray,
    val averageConfidence: Float,
    val quality: AlignmentQuality,
    val lines: List<AlignedLine>,
)

/**
 * Post-alignment repairs & finishing (ported from `AlignRepair` and `AlignFinish`):
 * regrouping across instrumental breaks, anchoring to line timestamps, untangling doubtful stretches,
 * filling word durations along voiced frames, quality scoring, and building display words.
 */
object GpuAlignFinish {
    const val MIN_CONFIDENCE = 0.2f
    const val MAX_GAP_MS = 1_500L
    const val MIN_CHAR_MS = 150L
    const val ANCHOR_MS = 300L
    const val VOICE_DB = -30f
    const val ONSET_DB = -20f
    const val FRAME_MS = 20
    const val FRAME_SAMPLES = 16 * FRAME_MS
    const val DOUBTFUL = 0.12f
    const val SQUEEZED_MS = 80L
    const val SYLLABLE_MS = 400L
    const val WRITTEN_MARGIN = 0.05f
    const val CARRY_MS = 1_500L
    const val HOLD_MS = 1_500L

    fun rmsFrames(audio16k: FloatArray): FloatArray {
        val n = audio16k.size / FRAME_SAMPLES
        val rms = FloatArray(n)
        for (i in 0 until n) {
            var s = 0.0
            val base = i * FRAME_SAMPLES
            for (k in base until base + FRAME_SAMPLES) s += audio16k[k] * audio16k[k]
            rms[i] = sqrt(s / FRAME_SAMPLES).toFloat()
        }
        return rms
    }

    fun voicedFromRms(rmsFrames: FloatArray, thresholdDb: Float = VOICE_DB): BooleanArray {
        val n = rmsFrames.size
        if (n == 0) return BooleanArray(0)
        val rms = FloatArray(n) { rmsFrames[it] + 1e-9f }
        val sorted = rms.copyOf().also { it.sort() }
        val loud = sorted[((n - 1) * 0.95).toInt()]
        val on = BooleanArray(n) { 20f * log10(rms[it] / loud) > thresholdDb }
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

    fun finish(
        plan: AlignPlan,
        readings: List<AlignedPieceResult>,
        asWritten: List<AlignedPieceResult>?,
        lyricLines: List<AlignLyricLine>,
        rms: FloatArray,
        minConfidence: Float = MIN_CONFIDENCE,
    ): AlignFinishResult {
        val source = stripCredits(lyricLines)
        val (byReading, readingCert) = timed(plan, readings)
        val (units, certainty) = if (asWritten != null) {
            val (written, writtenCert) = timed(plan, asWritten)
            pickByLine(byReading, readingCert, written, writtenCert)
        } else {
            byReading to readingCert
        }
        val avgConfidence = when {
            units.isEmpty() -> 0f
            readings.any { it.certainty != null } -> certainty.average().toFloat()
            else -> {
                var sum = 0.0
                for (k in plan.pieces.indices) sum += readings[k].confidence.toDouble() * plan.pieces[k].units.size
                (sum / units.size).toFloat()
            }
        }
        val voiced = voicedFromRms(rms)
        val loud = voicedFromRms(rms, ONSET_DB)
        val anchored = anchor(regroup(units, voiced), source)
        val repaired = fill(untangle(anchored, certainty, voiced), voiced, loud)
        val quality = evaluateRms(repaired, rms, avgConfidence, minConfidence)
        return AlignFinishResult(repaired, certainty, avgConfidence, quality, overlayLines(lyricLines, repaired))
    }

    fun timed(plan: AlignPlan, answer: List<AlignedPieceResult>): Pair<List<AlignedUnit>, FloatArray> {
        require(answer.size >= plan.pieces.size) { "answer has ${answer.size} pieces for ${plan.pieces.size}" }
        val units = ArrayList<AlignedUnit>(plan.unitCount)
        val certainty = FloatArray(plan.unitCount)
        var idx = 0
        for (k in plan.pieces.indices) {
            val p = plan.pieces[k]
            val a = answer[k]
            require(a.starts.size >= p.units.size && a.ends.size >= p.units.size) {
                "piece $k has ${a.starts.size}/${a.ends.size} times for ${p.units.size} units"
            }
            for (i in p.units.indices) {
                val u = p.units[i]
                units += AlignedUnit(u.clean, u.start, u.end, u.group, a.starts[i], max(a.starts[i], a.ends[i]), u.line)
                certainty[idx++] = a.certainty?.getOrNull(i) ?: 1f
            }
        }
        return units to certainty
    }

    private fun voicedShare(voiced: BooleanArray?, fromMs: Long, toMs: Long): Float {
        if (voiced == null || voiced.isEmpty()) return 0f
        val a = (fromMs / FRAME_MS).toInt().coerceIn(0, voiced.size)
        val b = (toMs / FRAME_MS).toInt().coerceIn(a, voiced.size)
        if (b <= a) return 0f
        var on = 0
        for (k in a until b) if (voiced[k]) on++
        return on.toFloat() / (b - a)
    }

    private fun chars(u: AlignedUnit): Int = max(1, u.clean.length)

    private fun regroup(units: List<AlignedUnit>, voiced: BooleanArray?): List<AlignedUnit> {
        if (units.size < 2) return units
        val out = ArrayList<AlignedUnit>(units.size)
        var i = 0
        while (i < units.size) {
            var j = i
            while (j < units.size && units[j].line == units[i].line) j++
            out += regroupLine(units.subList(i, j), voiced)
            i = j
        }
        return out
    }

    private fun regroupLine(line: List<AlignedUnit>, voiced: BooleanArray?): List<AlignedUnit> {
        var g = line
        repeat(g.size) {
            if (g.size < 2) return g
            var at = -1
            var widest = 0L
            for (k in 0 until g.size - 1) {
                val gap = g[k + 1].startMs - g[k].endMs
                if (gap > widest) { widest = gap; at = k }
            }
            if (at < 0 || widest <= MAX_GAP_MS || voicedShare(voiced, g[at].endMs, g[at + 1].startMs) > 0.5f) return g
            val head = g.subList(0, at + 1)
            val tail = g.subList(at + 1, g.size)
            g = if (head.sumOf(::chars) <= tail.sumOf(::chars)) {
                var t = tail[0].startMs
                val moved = ArrayList<AlignedUnit>(g.size)
                for (k in head.lastIndex downTo 0) {
                    val u = head[k]
                    val d = max(u.endMs - u.startMs, MIN_CHAR_MS * chars(u))
                    moved.add(0, u.copy(startMs = max(0L, t - d), endMs = t))
                    t = max(0L, t - d)
                }
                moved.addAll(tail)
                moved
            } else {
                var t = head.last().endMs
                val moved = ArrayList<AlignedUnit>(g.size)
                moved.addAll(head)
                for (u in tail) {
                    val d = max(u.endMs - u.startMs, MIN_CHAR_MS * chars(u))
                    moved.add(u.copy(startMs = t, endMs = t + d))
                    t += d
                }
                moved
            }
        }
        return g
    }

    private fun spread(output: MutableList<AlignedUnit>, from: Int, to: Int, startMs: Long, endMs: Long, voiced: BooleanArray?) {
        if (to <= from || endMs <= startMs) return
        val first = (startMs / FRAME_MS).toInt()
        val end = max((endMs / FRAME_MS).toInt(), first + 1)
        val onVoice = voiced?.let { v ->
            val list = ArrayList<Int>()
            for (f in first until end) if (f in v.indices && v[f]) list += f
            list.takeIf { it.size >= 2 * (to - from) }
        }
        val frames = onVoice ?: (first until end).toList()
        if (frames.isEmpty()) return
        val weights = IntArray(to - from) { syllables(output[from + it].clean) }
        val total = max(weights.sum(), 1)
        var before = 0
        for (k in weights.indices) {
            val i = from + k
            val a = frames.size * before / total
            before += weights[k]
            val b = min(max(frames.size * before / total, a + 1), frames.size)
            val s = frames[min(a, frames.lastIndex)].toLong() * FRAME_MS
            val e = (frames[max(b - 1, 0)] + 1L) * FRAME_MS
            output[i] = output[i].copy(startMs = s, endMs = max(e, s + FRAME_MS))
        }
    }

    private fun untangle(units: List<AlignedUnit>, certainty: FloatArray?, voiced: BooleanArray?): List<AlignedUnit> {
        if (units.isEmpty()) return units
        val output = units.toMutableList()
        val sure = BooleanArray(output.size) { idx -> certainty == null || (certainty.getOrNull(idx) ?: 1f) >= DOUBTFUL }
        var i = 0
        while (i < output.size) {
            var j = i
            while (j < output.size && output[j].line == output[i].line) j++
            val nextLine = if (j < output.size) output[j].startMs else null
            fun lineEnd(from: Int, startMs: Long): Long {
                var syl = 0
                for (t in from until j) syl += syllables(output[t].clean)
                val cap = min(nextLine ?: Long.MAX_VALUE, startMs + SYLLABLE_MS * syl)
                if (voiced == null || voiced.isEmpty()) return cap
                var last = -1L
                var f = max((startMs / FRAME_MS).toInt(), 0)
                while (f < voiced.size && (f + 1L) * FRAME_MS <= cap) {
                    if (voiced[f]) last = (f + 1L) * FRAME_MS
                    f++
                }
                return if (last > startMs) last else cap
            }
            var k = i
            while (k < j) {
                if (!sure[k]) {
                    var e = k
                    while (e < j && !sure[e]) e++
                    val from = if (k > i) max(output[k - 1].endMs, output[k - 1].startMs) else output[k].startMs
                    val to = if (e < j) output[e].startMs else lineEnd(k, from)
                    spread(output, k, e, from, max(to, from + FRAME_MS * (e - k)), voiced)
                    k = e
                    continue
                }
                var end = k
                while (end < j && output[end].endMs - output[end].startMs <= SQUEEZED_MS) end++
                val squeezed = end - k
                val pilesOnNext = end < j && squeezed >= 1 && output[end].startMs - output[end - 1].startMs <= SQUEEZED_MS
                if (squeezed >= 2 || (squeezed == 1 && pilesOnNext)) {
                    val before = k - 1
                    val takeBefore = before >= i && output[before].endMs - output[before].startMs > MIN_CHAR_MS * 2 * syllables(output[before].clean)
                    val first = if (takeBefore) before else k
                    val last = if (pilesOnNext) end + 1 else end
                    val from = output[first].startMs
                    val to = when {
                        pilesOnNext -> output[end].endMs
                        end < j -> output[end].startMs
                        else -> lineEnd(k, output[k].startMs)
                    }
                    spread(output, first, last, from, max(to, from + FRAME_MS * (last - first)), voiced)
                    k = last
                    continue
                }
                k = max(end, k + 1)
            }
            i = j
        }
        return output
    }

    private fun pickByLine(
        byReading: List<AlignedUnit>,
        readingCert: FloatArray,
        asWritten: List<AlignedUnit>,
        writtenCert: FloatArray,
    ): Pair<List<AlignedUnit>, FloatArray> {
        if (asWritten.size != byReading.size) return byReading to readingCert
        val output = byReading.toMutableList()
        val cert = readingCert.copyOf()
        var i = 0
        while (i < output.size) {
            var j = i
            while (j < output.size && byReading[j].line == byReading[i].line) j++
            var r = 0.0
            var w = 0.0
            for (k in i until j) { r += readingCert[k]; w += writtenCert[k] }
            if (w / (j - i) > r / (j - i) + WRITTEN_MARGIN) {
                for (k in i until j) { output[k] = asWritten[k]; cert[k] = writtenCert[k] }
            }
            i = j
        }
        return output to cert
    }

    private fun frameOf(ms: Long, size: Int): Int = (ms / FRAME_MS).toInt().coerceIn(0, size)

    private fun onsetAfterPause(loud: BooleanArray, fromMs: Long, beforeMs: Long): Long {
        var f = frameOf(fromMs, loud.size)
        val end = frameOf(beforeMs, loud.size)
        while (f < end && loud[f]) f++
        while (f < end && !loud[f]) f++
        return if (f < end) f.toLong() * FRAME_MS else -1L
    }

    private fun fill(units: List<AlignedUnit>, voiced: BooleanArray?, loud: BooleanArray?): List<AlignedUnit> {
        if (units.isEmpty()) return units
        val output = units.toMutableList()
        var i = 0
        while (i < output.size) {
            var j = i
            while (j < output.size && output[j].line == output[i].line) j++
            for (k in i until j) {
                val u = output[k]
                val next = if (k + 1 < j) output[k + 1] else null
                if (u.endMs <= u.startMs && next != null && loud != null && next.startMs - u.startMs > 400) {
                    val onset = onsetAfterPause(loud, u.startMs, next.startMs)
                    if (onset > u.startMs) output[k] = u.copy(startMs = onset, endMs = onset)
                }
            }
            for (k in i until j) {
                val u = output[k]
                val next = if (k + 1 < j) output[k + 1] else null
                var end = u.endMs
                if (next != null) {
                    val gap = next.startMs - end
                    if (gap in 1..CARRY_MS && voicedShare(voiced, end, next.startMs) > 0.5f) {
                        end = next.startMs
                    } else if (end <= u.startMs && next.startMs > u.startMs) {
                        end = min(next.startMs, u.startMs + MIN_CHAR_MS * chars(u))
                    }
                } else if (voiced != null) {
                    val limit = min(u.endMs + HOLD_MS, if (j < output.size) output[j].startMs else Long.MAX_VALUE)
                    var f = frameOf(max(end, u.startMs), voiced.size)
                    while (f < voiced.size && voiced[f] && (f + 1L) * FRAME_MS <= limit) f++
                    end = max(end, f.toLong() * FRAME_MS)
                }
                if (end <= u.startMs) end = u.startMs + MIN_CHAR_MS * chars(u)
                output[k] = u.copy(endMs = end)
            }
            i = j
        }
        return output
    }

    private fun anchor(units: List<AlignedUnit>, lines: List<AlignLyricLine>): List<AlignedUnit> {
        val firsts = ArrayList<Pair<Int, AlignedUnit>>()
        val seen = HashSet<Int>()
        for (u in units) if (u.line >= 0 && seen.add(u.line)) firsts += u.line to u
        val distances = firsts.mapNotNull { (line, u) ->
            lines.getOrNull(line)?.takeIf { it.timeMs >= 0 }?.let { u.startMs - it.timeMs }
        }.sorted()
        if (distances.isEmpty()) return units
        val offset = distances[distances.size / 2]
        val shift = HashMap<Int, Long>()
        for ((line, u) in firsts) {
            val own = lines.getOrNull(line)?.timeMs ?: continue
            if (own < 0) continue
            val d = own + offset - u.startMs
            if (abs(d) > ANCHOR_MS) shift[line] = d
        }
        if (shift.isEmpty()) return units
        return units.map { u ->
            val d = shift[u.line] ?: return@map u
            u.copy(startMs = max(0L, u.startMs + d), endMs = max(0L, u.endMs + d))
        }
    }

    private fun evaluateRms(
        aligned: List<AlignedUnit>,
        rmsFrames: FloatArray,
        averageConfidence: Float,
        minConfidence: Float,
    ): AlignmentQuality {
        if (aligned.isEmpty()) return AlignmentQuality(reliable = false, reasons = listOf("no_words"))
        val reasons = mutableListOf<String>()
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
        val perUnit = aligned.map { max(1e-3f, (it.endMs - it.startMs).toFloat() / syllables(it.clean)) }
        val sorted = perUnit.sorted()
        val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2f
        val phonetic = perUnit.count { it in (median * 0.2f)..(median * 5f) }.toFloat() / perUnit.size
        if (phonetic < 0.7f) reasons += "word_lengths_irregular"
        val rms = if (rmsFrames.isEmpty()) FloatArray(1) else rmsFrames
        val threshold = max(0.004f, (rms.sum() / rms.size) * 0.25f)
        var coverage = 0.0
        for (u in aligned) {
            val from = (u.startMs / 20).toInt().coerceIn(0, rms.lastIndex)
            val to = (u.endMs / 20).toInt().coerceIn(from + 1, rms.size)
            var on = 0
            for (k in from until to) if (rms[k] > threshold) on++
            coverage += on.toFloat() / (to - from)
        }
        val activity = (coverage / aligned.size).toFloat()
        if (activity < 0.5f) reasons += "words_in_silence"
        val score = (0.40f * averageConfidence + 0.18f * phonetic + 0.22f * monotonic + 0.20f * activity).coerceIn(0f, 1f)
        val reliable = averageConfidence >= minConfidence && phonetic >= 0.6f && monotonic >= 0.8f && activity >= 0.45f && emptyShare <= 0.15f
        if (!reliable && reasons.isEmpty()) reasons += "low_confidence"
        return AlignmentQuality(averageConfidence, phonetic, monotonic, activity, score, reliable, reasons)
    }

    private fun overlayLines(source: List<AlignLyricLine>, aligned: List<AlignedUnit>): List<AlignedLine> {
        val byLine = aligned.groupBy { it.line }
        val output = ArrayList<AlignedLine>(source.size)
        var previousEnd = 0L
        for (i in source.indices) {
            val line = source[i]
            val units = byLine[i].orEmpty()
            if (line.isGap || units.isEmpty()) {
                if (line.isGap) {
                    val gapStart = if (line.timeMs >= 0) line.timeMs else previousEnd
                    val gapEnd = if (line.endMs > gapStart) line.endMs else gapStart
                    output += AlignedLine(i, line.text, gapStart, gapEnd, isGap = true)
                    previousEnd = max(previousEnd, gapEnd)
                } else {
                    output += AlignedLine(i, line.text, line.timeMs, line.endMs)
                }
                continue
            }
            val words = buildWords(units, line.text)
            if (words.isEmpty()) {
                output += AlignedLine(i, line.text, line.timeMs, line.endMs)
                continue
            }
            val start = if (line.timeMs >= 0) line.timeMs else words.first().startMs
            val end = if (line.endMs > line.timeMs) line.endMs else words.last().endMs
            output += AlignedLine(i, line.text, start, max(start + 1, end), words = words)
            previousEnd = max(previousEnd, end)
        }
        return output
    }

    private fun buildWords(units: List<AlignedUnit>, text: String): List<AlignedWord> {
        if (units.isEmpty()) return emptyList()
        val ordered = LinkedHashMap<Int, MutableList<AlignedUnit>>()
        for (u in units) ordered.getOrPut(u.group) { mutableListOf() }.add(u)
        val groups = ordered.values.toList()
        val out = ArrayList<AlignedWord>(groups.size)
        for (idx in groups.indices) {
            val list = groups[idx]
            val first = list.first()
            val last = list.last()
            val start = first.startMs
            val end = list.maxOf { it.endMs }
            val from = if (idx == 0) 0 else first.start
            val to = if (idx + 1 < groups.size) groups[idx + 1].first().start else text.length
            if (from < 0 || to > text.length || from >= to) continue
            val wordText = text.substring(from, to)
            val parts = if (list.size > 1 || (last.end - first.start) > wordText.trimEnd().length) {
                val p = ArrayList<AlignedPart>(wordText.length)
                var at = from
                for (u in list) {
                    if (u.start > at) p += AlignedPart(u.startMs, u.startMs, u.start - at)
                    p += AlignedPart(u.startMs, u.endMs, u.end - u.start)
                    at = u.end
                }
                if (at < to) p += AlignedPart(end, end, to - at)
                if (p.sumOf { it.length } == wordText.length) p else emptyList()
            } else {
                emptyList()
            }
            out += AlignedWord(start, end, wordText, parts)
        }
        return out
    }

    private const val VOWELS = "aeiouyàáâãäåèéêëìíîïòóôõöùúûüāăąǖǘǚǜ"

    private fun syllables(text: String): Int {
        var units = 0
        var latinVowel = false
        for (ch in text) {
            val cp = ch.code
            if (isIdeograph(cp) || isKana(cp) || isHangul(cp) || ch.isDigit()) {
                units++
                latinVowel = false
            } else if (ch.isLetter()) {
                val v = ch.lowercaseChar() in VOWELS
                if (v && !latinVowel) units++
                latinVowel = v
            } else {
                latinVowel = false
            }
        }
        return max(units, 1)
    }

    private fun isKana(cp: Int) = cp in 0x3040..0x30FF || cp == 0x30FC || cp == 0x3005
    private fun isHangul(cp: Int) = cp in 0xAC00..0xD7AF || cp in 0x1100..0x11FF || cp in 0x3130..0x318F
    private fun isIdeograph(cp: Int) = cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xF900..0xFAFF

    private val linkRegex = Regex("""^(?:https?://|www\.)\S+$""")
    private val labelSeps = charArrayOf('・', '/', '＆', '&', '、', ',', '，', '+', ' ')
    private val creditLabels = setOf(
        "作词", "作詞", "作曲", "编曲", "編曲", "词", "詞", "曲", "歌", "唄", "演唱", "歌手", "制作", "製作",
        "混音", "母带", "母帶", "录音", "錄音", "翻译", "翻譯", "lyrics", "lyric", "lyricist", "composer",
        "composed", "written", "words", "music", "arranged", "arranger", "producer", "produced", "mixed",
        "mastered", "vocals", "vocal", "performed", "singer", "artist", "album", "title", "translation",
    )
    private val byLabels = setOf(
        "lyrics", "music", "words", "song", "vocals", "vocal", "performed", "written", "produced", "arranged",
        "composed", "mixed", "mastered", "translated", "translation", "directed",
    )

    private fun stripCredits(lines: List<AlignLyricLine>): List<AlignLyricLine> {
        if (lines.size < 3) return lines
        val edge = 6
        val indices = (0 until min(edge, lines.size)) + (max(0, lines.size - edge) until lines.size)
        var out: MutableList<AlignLyricLine>? = null
        for (i in indices.distinct()) {
            val line = (out ?: lines)[i]
            if (line.isGap || !isCredit(line.text)) continue
            if (out == null) out = lines.toMutableList()
            out[i] = line.copy(isGap = true, text = "")
        }
        return out ?: lines
    }

    private fun isCredit(raw: String): Boolean {
        val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()
        if (text.isEmpty()) return true
        val lower = text.lowercase()
        if (lower.startsWith("℗") || lower.startsWith("©") || lower.startsWith("(p)") || lower.startsWith("(c)")) return true
        if (linkRegex.matches(lower) || lower.startsWith("provided to youtube")) return true
        val firstWord = lower.takeWhile { it.isLetter() }
        if (firstWord in byLabels && lower.drop(firstWord.length).trimStart().startsWith("by ")) return true
        val colon = text.indexOf(':')
        if (colon <= 0) return false
        val parts = text.substring(0, colon).trim().split(*labelSeps).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return parts.isNotEmpty() && parts.all { it in creditLabels }
    }
}
