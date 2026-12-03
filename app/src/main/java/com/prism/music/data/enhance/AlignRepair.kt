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
    fun voiced(audio16k: FloatArray, thresholdDb: Float = VOICE_DB): BooleanArray {
        val frame = 16 * FRAME_MS
        val n = audio16k.size / frame
        if (n == 0) return BooleanArray(0)
        val rms = FloatArray(n)
        for (i in 0 until n) {
            var s = 0.0
            for (k in i * frame until (i + 1) * frame) s += audio16k[k] * audio16k[k]
            rms[i] = kotlin.math.sqrt(s / frame).toFloat() + 1e-9f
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
