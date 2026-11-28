package com.prism.music.data.dedup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The scan compares prebuilt indexes ([Matcher.Index]) on several threads instead of calling [Matcher.compare] for
 * every pair. These check that it finds exactly the pairs, the votes and the order the one-pair-at-a-time comparison
 * found, on fingerprints made at random with copies, faint copies and unrelated recordings among them.
 */
class DedupFastCompareTest {
    private fun word(hash: Int, time: Int): Long = (hash.toLong() shl 32) or (time.toLong() and 0xffffffffL)

    private fun fingerprint(words: LongArray) = AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, words)

    /** Random landmarks over a small hash space, so unrelated fingerprints still share some hashes by chance. */
    private fun random(rng: Random, count: Int, hashes: Int = 4_096): LongArray =
        LongArray(count) { word(rng.nextInt(hashes), rng.nextInt(3_000)) }

    /** [keep] of [from]'s landmarks, moved by [shift] frames, mixed with as many again of noise. */
    private fun copyOf(rng: Random, from: LongArray, keep: Double, shift: Int): LongArray {
        val kept = from.filter { rng.nextDouble() < keep }.map { word(Landmarks.hash(it), Landmarks.time(it) + shift) }
        val noise = random(rng, rng.nextInt(20, 200)).toList()
        return (kept + noise).shuffled(rng).toLongArray()
    }

    private fun library(seed: Int): List<Pair<String, AudioFingerprint>> {
        val rng = Random(seed)
        val out = ArrayList<Pair<String, AudioFingerprint>>()
        repeat(12) { song ->
            val base = random(rng, rng.nextInt(150, 1_200))
            out += "s$song" to fingerprint(base)
            // A close copy (high), a faint one (often borderline) and, now and then, one at a negative shift.
            out += "s$song-copy" to fingerprint(copyOf(rng, base, 0.6, rng.nextInt(-400, 400)))
            out += "s$song-faint" to fingerprint(copyOf(rng, base, 0.06, rng.nextInt(0, 50)))
            if (song % 3 == 0) out += "s$song-early" to fingerprint(copyOf(rng, base, 0.3, -rng.nextInt(1, 2_000)))
        }
        // Repeated landmarks, words whose hash has its top bit set, and times past Int.MAX_VALUE all count the same way.
        val repeated = LongArray(300) { word(rng.nextInt(8), rng.nextInt(40)) }
        out += "repeated" to fingerprint(repeated)
        out += "repeated-copy" to fingerprint(repeated.copyOf())
        val odd = LongArray(400) { word(rng.nextInt(), rng.nextInt()) }
        out += "odd" to fingerprint(odd)
        out += "odd-copy" to fingerprint(odd.map { word(Landmarks.hash(it), Landmarks.time(it) + 7) }.toLongArray())
        return out.shuffled(rng)
    }

    /** The scan's comparison as it was: every pair, [Matcher.compare] on each, in order. */
    private fun pairwise(fps: List<Pair<String, AudioFingerprint>>): List<Triple<String, String, Double>> {
        val fresh = ArrayList<Triple<String, String, Double>>()
        for (i in fps.indices) for (j in i + 1 until fps.size) {
            val (aId, a) = fps[i]
            val (bId, b) = fps[j]
            val m = Matcher.compare(a, b)
            if (m.level != Matcher.Level.NONE) fresh += Triple(aId, bId, m.votes.toDouble())
        }
        return fresh
    }

    @Test
    fun theScanFindsExactlyThePairsAndVotesThePairwiseComparisonDid() = runBlocking {
        var borderline = 0
        for (seed in 1..6) {
            val fps = library(seed)
            val expected = pairwise(fps)
            assertTrue("the library has related pairs to find ($seed)", expected.size >= 12)
            borderline += expected.count { it.third < Matcher.HIGH_MIN_VOTES }
            val indexed = fps.map { it.first to Matcher.index(it.second) }
            for (threads in listOf(1, 3, 8)) {
                val found = DedupScanner.relate(indexed, threads).map {
                    assertEquals(RelationSource.AUTO, it.source)
                    Triple(it.a, it.b, it.score)
                }
                assertEquals("seed $seed on $threads threads", expected, found)
            }
        }
        // Votes alone say little about the level (it needs the ratio too), but a faint copy's few votes are the
        // borderline cases the pruning must not drop.
        assertTrue("some related pairs had few votes", borderline > 0)
    }

    @Test
    fun indexedVotesAreCompareVotesForEveryPair() {
        val fps = library(42)
        val indexed = fps.map { Matcher.index(it.second) }
        val scratch = Matcher.Scratch()
        for (i in fps.indices) for (j in fps.indices) {
            val old = Matcher.compare(fps[i].second, fps[j].second)
            assertEquals("${fps[i].first} ~ ${fps[j].first}", old.votes, Matcher.votes(indexed[i], indexed[j], scratch))
            val related = Matcher.relatedVotes(indexed[i], indexed[j], scratch)
            assertEquals(if (old.level == Matcher.Level.NONE) 0 else old.votes, related)
        }
    }

    @Test
    fun anEmptyFingerprintHasNoVotes() {
        val empty = Matcher.index(fingerprint(LongArray(0)))
        val some = Matcher.index(fingerprint(longArrayOf(word(1, 2), word(3, 4))))
        val scratch = Matcher.Scratch()
        assertEquals(0, Matcher.votes(empty, some, scratch))
        assertEquals(0, Matcher.votes(some, empty, scratch))
        assertEquals(0, Matcher.relatedVotes(empty, empty, scratch))
    }

    @Test
    fun fewerThanTwoFingerprintsHaveNothingToCompare() = runBlocking {
        assertTrue(DedupScanner.relate(emptyList()).isEmpty())
        assertTrue(DedupScanner.relate(listOf("a" to Matcher.index(fingerprint(longArrayOf(word(1, 1)))))).isEmpty())
    }
}
