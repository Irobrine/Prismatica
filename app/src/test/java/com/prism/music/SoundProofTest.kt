package com.prism.music

import com.prism.music.data.prefs.SoundProofPrefs
import com.prism.music.data.soundproof.LocalOverride
import com.prism.music.data.soundproof.SoundProofClient
import com.prism.music.data.soundproof.SoundProofStatus
import com.prism.music.data.soundproof.SoundProofSurface
import com.prism.music.data.soundproof.SoundProofVerdict
import com.prism.music.data.soundproof.VerdictLabel
import com.prism.music.data.soundproof.normalizeArtistKey
import com.prism.music.data.soundproof.normalizeArtistSlug
import com.prism.music.data.soundproof.shouldBlockArtist
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundProofTest {
    @Test
    fun verdict_emptyAndTie() {
        val empty = SoundProofVerdict.compute(SoundProofStatus())
        assertTrue(empty.isEmpty)
        assertEquals(VerdictLabel.UNKNOWN, empty.label)
        assertEquals(0, empty.tugPct)

        val tie = SoundProofVerdict.compute(SoundProofStatus(humanVotes = 5, aiVotes = 5))
        assertFalse(tie.isEmpty)
        assertEquals(VerdictLabel.TIE, tie.label)
        assertEquals(50, tie.humanPct)
        assertEquals(50, tie.aiPct)
        assertEquals(0, tie.tugPct)
        assertFalse(tie.isAi)
    }

    @Test
    fun verdict_aiAndHumanAndVerified() {
        val ai = SoundProofVerdict.compute(SoundProofStatus(humanVotes = 1, aiVotes = 9))
        assertEquals(VerdictLabel.AI, ai.label)
        assertTrue(ai.isAi)
        assertEquals(90, ai.aiPct)
        assertEquals(10, ai.humanPct)
        assertEquals(80, ai.tugPct)
        assertFalse(ai.isLean)

        val leanAi = SoundProofVerdict.compute(SoundProofStatus(humanVotes = 1, aiVotes = 2))
        assertTrue(leanAi.isAi)
        assertTrue(leanAi.isLean)
        assertEquals(33, leanAi.tugPct)

        val verifiedAi = SoundProofVerdict.compute(SoundProofStatus(humanVotes = 0, aiVotes = 1, verified = true))
        assertEquals(VerdictLabel.AI, verifiedAi.label)
        assertTrue(verifiedAi.isAi)
        assertEquals(100, verifiedAi.tugPct)
        assertFalse(verifiedAi.isLean)

        val verifiedHuman = SoundProofVerdict.compute(SoundProofStatus(humanVotes = 1, aiVotes = 0, verified = true))
        assertEquals(VerdictLabel.HUMAN, verifiedHuman.label)
        assertFalse(verifiedHuman.isAi)
        assertEquals(100, verifiedHuman.tugPct)
    }

    @Test
    fun shouldBlockArtist_respectsCutoffMinVotesVerifiedAndOverrides() {
        val strongAi = SoundProofStatus(humanVotes = 1, aiVotes = 9) // tug = 80%, rawTotal = 10
        assertTrue(shouldBlockArtist(strongAi, LocalOverride.NONE, cutoffPercent = 50, minVotes = 3))
        assertTrue(shouldBlockArtist(strongAi, LocalOverride.NONE, cutoffPercent = 80, minVotes = 3))
        assertFalse(shouldBlockArtist(strongAi, LocalOverride.NONE, cutoffPercent = 81, minVotes = 3))
        assertFalse(shouldBlockArtist(strongAi, LocalOverride.NONE, cutoffPercent = 105, minVotes = 3))

        // Below minVotes
        val fewVotesAi = SoundProofStatus(humanVotes = 0, aiVotes = 2) // tug = 100%, rawTotal = 2
        assertFalse(shouldBlockArtist(fewVotesAi, LocalOverride.NONE, cutoffPercent = 50, minVotes = 3))
        assertTrue(shouldBlockArtist(fewVotesAi, LocalOverride.NONE, cutoffPercent = 50, minVotes = 2))

        // Verified bypasses minVotes
        val verifiedLow = SoundProofStatus(humanVotes = 0, aiVotes = 1, verified = true)
        assertTrue(shouldBlockArtist(verifiedLow, LocalOverride.NONE, cutoffPercent = 50, minVotes = 10))

        // Whitelist overrides even verified AI
        assertFalse(shouldBlockArtist(verifiedLow, LocalOverride.WHITELIST, cutoffPercent = 0, minVotes = 1))

        // Blacklist overrides even verified Human
        val verifiedHuman = SoundProofStatus(humanVotes = 100, aiVotes = 0, verified = true)
        assertTrue(shouldBlockArtist(verifiedHuman, LocalOverride.BLACKLIST, cutoffPercent = 100, minVotes = 10))
    }

    @Test
    fun prefs_surfaceToggles() {
        val off = SoundProofPrefs(enabled = false)
        assertFalse(off.blocks(SoundProofSurface.AUTOPLAY))
        assertFalse(off.blocks(SoundProofSurface.MIXES))
        assertFalse(off.blocks(SoundProofSurface.QUICK_PICKS))
        assertFalse(off.blocks(SoundProofSurface.SMART_DOWNLOADS))

        val partial = SoundProofPrefs(
            enabled = true,
            blockAutoplay = true,
            blockMixes = false,
            blockQuickPicks = true,
            blockSmartDownloads = false,
        )
        assertTrue(partial.blocks(SoundProofSurface.AUTOPLAY))
        assertFalse(partial.blocks(SoundProofSurface.MIXES))
        assertTrue(partial.blocks(SoundProofSurface.QUICK_PICKS))
        assertFalse(partial.blocks(SoundProofSurface.SMART_DOWNLOADS))
    }

    @Test
    fun client_parsesRpcAndDumpJson() {
        val client = SoundProofClient(OkHttpClient())
        val status = client.parseStatusJson(
            """[{"out_score":1000,"out_human":0,"out_ai":1000,"out_verified":true,"my_current_vote":"ai","out_platform":"music"}]""",
        )
        assertEquals(0, status.humanVotes)
        assertEquals(1000, status.aiVotes)
        assertEquals(1000, status.score)
        assertTrue(status.verified)
        assertEquals("ai", status.myVote)

        val empty = client.parseStatusJson("[]")
        assertEquals(0, empty.rawTotal)

        val dump = client.parseDumpJson(
            """[{"id":"dragonite-lofi","name":"Dragonite LOFI","verified":true,"votes":-50,"human_votes":100,"ai_votes":50,"platform":"music"}]""",
        )
        assertEquals(1, dump.size)
        assertEquals("dragonite-lofi", dump[0].id)
        assertEquals("Dragonite LOFI", dump[0].name)
        assertEquals(100, dump[0].humanVotes)
        assertEquals(50, dump[0].aiVotes)
        assertTrue(dump[0].verified)

        assertEquals("dragonite lofi", normalizeArtistKey("  Dragonite LOFI "))
        assertEquals("dragonite-lofi", normalizeArtistSlug("Dragonite LOFI"))
    }
}
