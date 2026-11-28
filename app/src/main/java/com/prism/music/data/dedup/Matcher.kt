package com.prism.music.data.dedup

import kotlin.math.max

/**
 * Compares two [AudioFingerprint]s entirely on the phone.
 *
 * Matching is a vote over time offsets: for every constellation landmark the two recordings share, the difference
 * between the landmark's times is a vote for one alignment. The alignment with the most votes is the match. This
 * gives the two properties the feature needs:
 *  - it is start-independent (a video's intro or a song's outro only add unmatched landmarks, they never shift the
 *    votes of the part the two recordings share), so partial matches work without comparing whole files;
 *  - it is specific to a recording (a live performance, a remix, a cover or a different master has a different set of
 *    spectral landmarks, so it produces few votes at any one offset).
 *
 * The thresholds are expressed in both absolute votes and in the fraction of the smaller fingerprint they represent.
 * The fraction matters because a long song has far more landmarks than a short clip: a fixed 80% "similarity" would
 * be meaningless here. A high score is grouped automatically; a borderline one is only offered for confirmation.
 */
object Matcher {
    enum class Level { NONE, BORDERLINE, HIGH }

    data class Match(
        /** Landmarks voting for the best alignment. */
        val votes: Int,
        /** [votes] over the smaller fingerprint's landmark count, 0…1. */
        val ratio: Double,
        /** Frames by which [b] starts after [a] at the best alignment (negative when [b] starts earlier). */
        val offsetFrames: Int,
        val level: Level,
    )

    /**
     * A match worth grouping without asking: enough independent votes, and enough of the shorter recording. The vote
     * floor stops a couple of shared tones from qualifying; the fraction stops a long, loosely related recording from
     * qualifying just because it has many landmarks. Both are needed, calibrated against real peaks (a re-encoded copy
     * scores ~0.5; unrelated material with a few coincident tones stays below 0.03).
     */
    const val HIGH_MIN_VOTES = 30
    const val HIGH_MIN_RATIO = 0.08

    /** A match worth showing for a person to confirm. Below this it is treated as unrelated. */
    const val BORDERLINE_MIN_VOTES = 12
    const val BORDERLINE_MIN_RATIO = 0.03

    /**
     * Two recordings of the same length and master score 1.0 by construction here; [ratio] is deliberately far below
     * 1 because a landmark has to match both its frequencies and its time gap, and encodes/mastering move some peaks.
     */
    fun compare(a: AudioFingerprint, b: AudioFingerprint): Match {
        if (a.landmarks.isEmpty() || b.landmarks.isEmpty()) return Match(0, 0.0, 0, Level.NONE)
        // Inverted index of the second fingerprint: hash -> the frames at which that landmark starts.
        val at = HashMap<Int, IntArray>()
        for (word in b.landmarks) {
            val h = Landmarks.hash(word)
            val old = at[h]
            if (old == null) at[h] = intArrayOf(Landmarks.time(word))
            else {
                val grown = old.copyOf(old.size + 1)
                grown[old.size] = Landmarks.time(word)
                at[h] = grown
            }
        }
        val votesByOffset = HashMap<Int, Int>()
        for (word in a.landmarks) {
            val times = at[Landmarks.hash(word)] ?: continue
            val mine = Landmarks.time(word)
            for (t in times) {
                val offset = t - mine
                votesByOffset[offset] = (votesByOffset[offset] ?: 0) + 1
            }
        }
        var bestOffset = 0
        var best = 0
        for ((offset, votes) in votesByOffset) if (votes > best) { best = votes; bestOffset = offset }
        val smaller = max(1, minOf(a.size, b.size))
        val ratio = best.toDouble() / smaller
        return Match(best, ratio, bestOffset, level(best, ratio))
    }

    /**
     * A fingerprint's landmarks sorted by hash, made once so a scan can compare it with every other fingerprint without
     * building a lookup of it again for every pair ([compare] does, which is fine for one pair and was most of a scan's
     * time for thousands). It is one long per landmark, the same as the fingerprint's own landmarks, so the scan keeps
     * the index in place of the fingerprint rather than beside it.
     *
     * Each key is the landmark's word with its top bit flipped, so sorting the keys as signed numbers orders the words
     * by their hash as an unsigned number (any blob read back sorts the same way); the low 32 bits, the time, are left
     * as they were.
     */
    class Index internal constructor(internal val keys: LongArray) {
        val size: Int get() = keys.size
    }

    fun index(fingerprint: AudioFingerprint): Index {
        val words = fingerprint.landmarks
        val keys = LongArray(words.size) { words[it] xor Long.MIN_VALUE }
        keys.sort()
        return Index(keys)
    }

    /** Working space for [votes] and [relatedVotes], reused from pair to pair by one thread. Not for sharing between threads. */
    class Scratch {
        internal var offsets = IntArray(4_096)
    }

    /**
     * The votes of the best alignment of [a] and [b]: exactly [compare]'s [Match.votes], counted from two prebuilt
     * indexes. Both are walked together in hash order; every pair of landmarks that share a hash is one vote for its
     * time difference, as in [compare], and the most common difference is the best alignment.
     */
    fun votes(a: Index, b: Index, scratch: Scratch): Int = count(a, b, scratch, prune = false)

    /**
     * The scan's question about one pair: [votes] when the pair is at least [Level.BORDERLINE], or 0 when it is unrelated.
     * A pair whose landmarks share too few hashes to reach the borderline floor, however they line up, is answered
     * without counting its alignments.
     */
    fun relatedVotes(a: Index, b: Index, scratch: Scratch): Int {
        val votes = count(a, b, scratch, prune = true)
        if (votes == 0) return 0
        return if (level(votes, votes.toDouble() / max(1, minOf(a.size, b.size))) == Level.NONE) 0 else votes
    }

    private fun count(a: Index, b: Index, scratch: Scratch, prune: Boolean): Int {
        val x = a.keys
        val y = b.keys
        if (x.isEmpty() || y.isEmpty()) return 0
        var offsets = scratch.offsets
        var n = 0
        var i = 0
        var j = 0
        while (i < x.size && j < y.size) {
            val hx = (x[i] shr 32).toInt()
            val hy = (y[j] shr 32).toInt()
            if (hx < hy) { i++; continue }
            if (hx > hy) { j++; continue }
            var iEnd = i + 1
            while (iEnd < x.size && (x[iEnd] shr 32).toInt() == hx) iEnd++
            var jEnd = j + 1
            while (jEnd < y.size && (y[jEnd] shr 32).toInt() == hx) jEnd++
            val need = n.toLong() + (iEnd - i).toLong() * (jEnd - j)
            if (need > offsets.size) {
                require(need <= Int.MAX_VALUE - 8) { "too many shared landmarks to count" }
                offsets = offsets.copyOf(maxOf(need.toInt(), minOf(Int.MAX_VALUE - 8L, offsets.size * 2L).toInt()))
                scratch.offsets = offsets
            }
            for (p in i until iEnd) {
                val mine = x[p].toInt()
                for (q in j until jEnd) offsets[n++] = y[q].toInt() - mine
            }
            i = iEnd
            j = jEnd
        }
        // No alignment can have more votes than there are shared landmarks: too few of them and the pair is unrelated.
        if (prune && (n < BORDERLINE_MIN_VOTES || n.toDouble() / max(1, minOf(x.size, y.size)) < BORDERLINE_MIN_RATIO)) return 0
        if (n == 0) return 0
        java.util.Arrays.sort(offsets, 0, n)
        var best = 1
        var run = 1
        for (k in 1 until n) {
            if (offsets[k] == offsets[k - 1]) { run++; if (run > best) best = run } else run = 1
        }
        return best
    }

    fun level(votes: Int, ratio: Double): Level = when {
        votes >= HIGH_MIN_VOTES && ratio >= HIGH_MIN_RATIO -> Level.HIGH
        votes >= BORDERLINE_MIN_VOTES && ratio >= BORDERLINE_MIN_RATIO -> Level.BORDERLINE
        else -> Level.NONE
    }

    /** Convenience for the grouping layer, which only auto-groups high-confidence pairs. */
    fun high(a: AudioFingerprint, b: AudioFingerprint): Boolean = compare(a, b).level == Level.HIGH
}
