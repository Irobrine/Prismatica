package com.prism.music.data.enhance

import com.prism.music.data.lyrics.LyricLine
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Repairs for a whole-song alignment, found on a real song against Apple Music's line times (docs/pc-bridge.md,
 * "Lyrics enhancement on the PC"):
 *
 * - [regroup]: the aligner sometimes leaves a line's first or last characters with the neighbouring line, across an
 *   instrumental break (a 20 s error). A line sung in one go has no long silent gap inside it; when one has, its smaller
 *   side is moved up against the rest.
 * - [anchor]: when the lyrics have line times, those are better line starts than the aligner's (median 59 ms off
 *   Apple's against 119 ms); a line whose aligned start is far from its own time is moved onto it whole, keeping its
 *   words' spacing. The aligner's job is then the words inside each line.
 */
internal object AlignRepair {
    /** A silent gap longer than this inside a line means part of it was placed with another line. */
    const val MAX_GAP_MS = 1_500L
    /** A moved unit keeps its length, but at least this much per character (one with no length had none to keep). */
    const val MIN_CHAR_MS = 150L
    /** A line whose aligned start is further than this from its own time (after the song's offset) is moved onto it. */
    const val ANCHOR_MS = 300L
    /** 20 ms frames, voice where louder than this below the stem's loud level (its 95th percentile). */
    const val VOICE_DB = -30f
    const val FRAME_MS = 20

    /**
     * Where there's voice in [audio16k] (the vocal stem, or the mix), a 20 ms frame at a time. A sound shorter than
     * three frames (a breath, a click of bleed) doesn't count.
     */
    fun voiced(audio16k: FloatArray, thresholdDb: Float = VOICE_DB): BooleanArray = voicedFromRms(rmsFrames(audio16k), thresholdDb)

    /** Samples in one [FRAME_MS] frame at 16 kHz. */
    const val FRAME_SAMPLES = 16 * FRAME_MS

    /**
     * The 20 ms RMS envelope of [audio16k]: one value per whole [FRAME_SAMPLES] frame (a trailing partial frame is
     * left out; audio shorter than a frame has none). This is what [voicedFromRms] and
     * [AlignmentQualityCheck.evaluateRms] read, and what the PC sends with lyrics it timed while the phone was away.
     */
    fun rmsFrames(audio16k: FloatArray): FloatArray {
        val frame = FRAME_SAMPLES
        val n = audio16k.size / frame
        val rms = FloatArray(n)
        for (i in 0 until n) {
            var s = 0.0
            for (k in i * frame until (i + 1) * frame) s += audio16k[k] * audio16k[k]
            rms[i] = kotlin.math.sqrt(s / frame).toFloat()
        }
        return rms
    }

    /** [voiced] from the envelope [rmsFrames] made. */
    fun voicedFromRms(rmsFrames: FloatArray, thresholdDb: Float = VOICE_DB): BooleanArray {
        val n = rmsFrames.size
        if (n == 0) return BooleanArray(0)
        val rms = FloatArray(n) { rmsFrames[it] + 1e-9f }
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

    private fun voicedShare(voiced: BooleanArray?, fromMs: Long, toMs: Long): Float {
        if (voiced == null || voiced.isEmpty()) return 0f
        val a = (fromMs / FRAME_MS).toInt().coerceIn(0, voiced.size)
        val b = (toMs / FRAME_MS).toInt().coerceIn(a, voiced.size)
        if (b <= a) return 0f
        var on = 0
        for (k in a until b) if (voiced[k]) on++
        return on.toFloat() / (b - a)
    }

    private fun chars(u: AlignedUnit) = max(1, u.clean.length)

    /**
     * [units] in order, each line's together; a line with a gap of more than [MAX_GAP_MS] inside it, where [voiced]
     * (when known) is mostly silent, has its smaller side (by characters) moved against the larger. Repeated until no
     * such gap is left in the line.
     */
    fun regroup(units: List<AlignedUnit>, voiced: BooleanArray?): List<AlignedUnit> {
        if (units.size < 2) return units
        val out = ArrayList<AlignedUnit>(units.size)
        var i = 0
        while (i < units.size) {
            var j = i
            while (j < units.size && units[j].line == units[i].line) j++
            out += regroupLine(units.subList(i, j).toMutableList(), voiced)
            i = j
        }
        return out
    }

    private fun regroupLine(line: MutableList<AlignedUnit>, voiced: BooleanArray?): List<AlignedUnit> {
        var g = line.toList()
        // Each pass closes one gap; a line can't need more passes than it has gaps.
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
                // The head goes forward, to end where the tail starts.
                var t = tail.first().startMs
                val moved = ArrayList<AlignedUnit>(head.size)
                for (u in head.asReversed()) {
                    val d = max(u.endMs - u.startMs, MIN_CHAR_MS * chars(u))
                    moved.add(0, u.copy(startMs = max(0, t - d), endMs = t))
                    t = max(0, t - d)
                }
                moved + tail
            } else {
                // The tail goes back, to start where the head ends.
                var t = head.last().endMs
                val moved = ArrayList<AlignedUnit>(tail.size)
                for (u in tail) {
                    val d = max(u.endMs - u.startMs, MIN_CHAR_MS * chars(u))
                    moved.add(u.copy(startMs = t, endMs = t + d))
                    t += d
                }
                head + moved
            }
        }
        return g
    }

    /**
     * Below this the model was guessing about a unit (its chosen probabilities, averaged). On a real song, lines it
     * couldn't place came out at 0.00–0.10 throughout (天使になっちゃう気がした, the English in 正解は How low?…), and units
     * it placed well at 0.14–0.8. Set from that one song.
     */
    const val DOUBTFUL = 0.12f
    /** A unit this short or shorter has no real length: the model put it on (nearly) the same instant as the next. */
    const val SQUEEZED_MS = 80L
    /** Room a stretch at a line's end may take, per syllable, when nothing after it in the line bounds it. */
    const val SYLLABLE_MS = 400L

    private fun weight(u: AlignedUnit) = AlignmentQualityCheck.syllables(u.clean)

    /**
     * Shares [startMs]..[endMs] out among out[from until to] by syllables, along the voice: the frames [voiced] has in
     * it (all of them when the voice isn't known or hardly there), so a pause inside the stretch holds the words back.
     */
    private fun spread(out: MutableList<AlignedUnit>, from: Int, to: Int, startMs: Long, endMs: Long, voiced: BooleanArray?) {
        if (to <= from || endMs <= startMs) return
        val all = (startMs / FRAME_MS).toInt() until (endMs / FRAME_MS).toInt().coerceAtLeast((startMs / FRAME_MS).toInt() + 1)
        val frames = voiced?.let { v -> all.filter { it in v.indices && v[it] } }?.takeIf { it.size >= 2 * (to - from) } ?: all.toList()
        val weights = (from until to).map { weight(out[it]) }
        val total = weights.sum().coerceAtLeast(1)
        var before = 0
        for ((k, i) in (from until to).withIndex()) {
            val a = frames.size * before / total
            before += weights[k]
            val b = (frames.size * before / total).coerceAtLeast(a + 1).coerceAtMost(frames.size)
            val s = frames[a.coerceAtMost(frames.size - 1)].toLong() * FRAME_MS
            val e = (frames[(b - 1).coerceAtLeast(0)] + 1L) * FRAME_MS
            out[i] = out[i].copy(startMs = s, endMs = maxOf(e, s + FRAME_MS))
        }
    }

    /**
     * Where the model's timing inside a line can't be followed, the line's own span is shared out along the voice:
     * - a stretch of units it was guessing about ([certainty] under [DOUBTFUL]): between the sure unit before it (or the
     *   line's start) and the sure one after it (or the line's end);
     * - units squeezed onto one instant ([SQUEEZED_MS] or less), with the word before them when that one is too long
     *   for its syllables (it took their time: 日に日に was に over both に's and 日 piled on 近) and the word after them
     *   when they're piled onto its start.
     * A line's end, for a stretch with nothing after it, is where the voice stops before the next line (at most
     * [SYLLABLE_MS] a syllable on). [certainty] is per unit, or null when the PC didn't send it.
     */
    fun untangle(units: List<AlignedUnit>, certainty: FloatArray?, voiced: BooleanArray?): List<AlignedUnit> {
        if (units.isEmpty()) return units
        val out = units.toMutableList()
        val sure = BooleanArray(out.size) { certainty == null || certainty.getOrElse(it) { 1f } >= DOUBTFUL }
        var i = 0
        while (i < out.size) {
            var j = i
            while (j < out.size && out[j].line == out[i].line) j++
            val nextLine = out.getOrNull(j)?.startMs
            fun lineEnd(from: Int, startMs: Long): Long {
                val cap = minOf(nextLine ?: Long.MAX_VALUE, startMs + SYLLABLE_MS * (from until j).sumOf { weight(out[it]) })
                if (voiced == null || voiced.isEmpty()) return cap
                var last = -1L
                var f = (startMs / FRAME_MS).toInt().coerceAtLeast(0)
                while (f < voiced.size && (f + 1L) * FRAME_MS <= cap) { if (voiced[f]) last = (f + 1L) * FRAME_MS; f++ }
                return if (last > startMs) last else cap
            }
            var k = i
            while (k < j) {
                // A stretch the model was guessing about.
                if (!sure[k]) {
                    var e = k
                    while (e < j && !sure[e]) e++
                    val from = if (k > i) out[k - 1].endMs.coerceAtLeast(out[k - 1].startMs) else out[k].startMs
                    val to = if (e < j) out[e].startMs else lineEnd(k, from)
                    spread(out, k, e, from, maxOf(to, from + FRAME_MS * (e - k)), voiced)
                    k = e
                    continue
                }
                // Units squeezed onto one instant.
                var e = k
                while (e < j && out[e].endMs - out[e].startMs <= SQUEEZED_MS) e++
                val squeezed = e - k
                val pilesOnNext = e < j && squeezed >= 1 && out[e].startMs - out[e - 1].startMs <= SQUEEZED_MS
                if (squeezed >= 2 || (squeezed == 1 && pilesOnNext)) {
                    val before = k - 1
                    val takeBefore = before >= i && out[before].endMs - out[before].startMs > MIN_CHAR_MS * 2 * weight(out[before])
                    val first = if (takeBefore) before else k
                    val last = if (pilesOnNext) e + 1 else e
                    val from = out[first].startMs
                    val to = when {
                        pilesOnNext -> out[e].endMs
                        e < j -> out[e].startMs
                        else -> lineEnd(k, out[k].startMs)
                    }
                    spread(out, first, last, from, maxOf(to, from + FRAME_MS * (last - first)), voiced)
                    k = last
                    continue
                }
                k = maxOf(e, k + 1)
            }
            i = j
        }
        return out
    }

    /** How much surer the model must be of the written kanji than of the readings for a line to take that version. */
    const val WRITTEN_MARGIN = 0.05f

    /**
     * Line by line, the better of two alignments of the same units: [byReading] (kanji given the dictionary's reading)
     * and [asWritten] (kanji as they are), by the model's certainty over the line. A dictionary reading that isn't
     * what's sung (春風 read しゅんぷう, sung はるかぜ) leaves the model guessing at 0.09; as written it was 0.48 and
     * where the song has it. Returns the units and their certainties.
     */
    fun pickByLine(
        byReading: List<AlignedUnit>, readingCertainty: FloatArray,
        asWritten: List<AlignedUnit>, writtenCertainty: FloatArray,
    ): Pair<List<AlignedUnit>, FloatArray> {
        if (asWritten.size != byReading.size) return byReading to readingCertainty
        val out = byReading.toMutableList()
        val cert = readingCertainty.copyOf()
        var i = 0
        while (i < out.size) {
            var j = i
            while (j < out.size && byReading[j].line == byReading[i].line) j++
            val reading = (i until j).map { readingCertainty[it] }.average()
            val written = (i until j).map { writtenCertainty[it] }.average()
            if (written > reading + WRITTEN_MARGIN) for (k in i until j) { out[k] = asWritten[k]; cert[k] = writtenCertainty[k] }
            i = j
        }
        return out to cert
    }

    /** Where the voice clearly comes back (louder than this): a breath or bleed in a pause doesn't count. */
    const val ONSET_DB = -20f
    /** A word's end runs on to the next word over a gap at most this long when the voice carries on through it. */
    const val CARRY_MS = 1_500L
    /** A line's last word is held while the voice goes on, at most this much longer. */
    const val HOLD_MS = 1_500L

    private fun frameOf(ms: Long, size: Int) = (ms / FRAME_MS).toInt().coerceIn(0, size)

    /** The first frame from [fromMs] where [loud] starts a run after a pause, before [beforeMs]; -1 for none. */
    private fun onsetAfterPause(loud: BooleanArray, fromMs: Long, beforeMs: Long): Long {
        var f = frameOf(fromMs, loud.size)
        val end = frameOf(beforeMs, loud.size)
        while (f < end && loud[f]) f++ // the word's own sound, if any
        while (f < end && !loud[f]) f++ // the pause
        return if (f < end) f.toLong() * FRAME_MS else -1
    }

    /**
     * Gives the words real lengths, which is what the karaoke fill runs on (a word with none lights at once, and a
     * line with one was spread evenly by the phone, its real timing dropped):
     * - a word with no length followed by a pause is moved to where the voice comes back (before the next word): on a
     *   real song the model put 頁 at the end of the phrase before, 1 s ahead of where it's sung;
     * - a word's end runs on to the next word's start while the voice carries on between them (the model's ends come
     *   early, so each word filled and then waited);
     * - a line's last word is held while the voice goes on (at most [HOLD_MS]), not cut at the model's end.
     * [voiced] says where the voice is (-30 dB), [loud] where it clearly is (-20 dB); without them only the lengths
     * of words with none are set, from the room up to the next word.
     */
    fun fill(units: List<AlignedUnit>, voiced: BooleanArray?, loud: BooleanArray?): List<AlignedUnit> {
        if (units.isEmpty()) return units
        val out = units.toMutableList()
        var i = 0
        while (i < out.size) {
            var j = i
            while (j < out.size && out[j].line == out[i].line) j++
            for (k in i until j) {
                val u = out[k]
                val next = if (k + 1 < j) out[k + 1] else null
                if (u.endMs <= u.startMs && next != null && loud != null && next.startMs - u.startMs > 400) {
                    val onset = onsetAfterPause(loud, u.startMs, next.startMs)
                    if (onset > u.startMs) out[k] = u.copy(startMs = onset, endMs = onset)
                }
            }
            for (k in i until j) {
                val u = out[k]
                val next = if (k + 1 < j) out[k + 1] else null
                var end = u.endMs
                if (next != null) {
                    val gap = next.startMs - end
                    val carries = gap in 1..CARRY_MS && voicedShare(voiced, end, next.startMs) > 0.5f
                    if (carries) end = next.startMs
                    else if (end <= u.startMs && next.startMs > u.startMs) end = minOf(next.startMs, u.startMs + MIN_CHAR_MS * chars(u))
                } else if (voiced != null) {
                    // The line's end: on while the voice goes on, up to the next line's first word.
                    val limit = minOf(u.endMs + HOLD_MS, out.getOrNull(j)?.startMs ?: Long.MAX_VALUE)
                    var f = frameOf(maxOf(end, u.startMs), voiced.size)
                    while (f < voiced.size && voiced[f] && (f + 1L) * FRAME_MS <= limit) f++
                    end = maxOf(end, f.toLong() * FRAME_MS)
                }
                if (end <= u.startMs) end = u.startMs + MIN_CHAR_MS * chars(u)
                out[k] = u.copy(endMs = end)
            }
            i = j
        }
        return out
    }

    /**
     * Moves a line whose first unit starts more than [ANCHOR_MS] from its own time onto it, all its units by the same
     * amount. The lyrics' times may all be off the recording by the same amount (another master, an intro cut): that
     * offset is the median distance between the aligned starts and the lyrics' own, and the lines are anchored to their
     * times plus it. Lines without a time ([LyricLine.timeMs] < 0, plain lyrics) are left as they are.
     */
    fun anchor(units: List<AlignedUnit>, lines: List<LyricLine>): List<AlignedUnit> {
        val firsts = LinkedHashMap<Int, AlignedUnit>()
        for (u in units) if (u.line >= 0 && u.line !in firsts) firsts[u.line] = u
        val distances = firsts.mapNotNull { (line, u) -> lines.getOrNull(line)?.takeIf { it.timeMs >= 0 }?.let { u.startMs - it.timeMs } }
        if (distances.isEmpty()) return units
        val offset = distances.sorted()[distances.size / 2]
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
            u.copy(startMs = max(0, u.startMs + d), endMs = max(0, u.endMs + d))
        }
    }
}
