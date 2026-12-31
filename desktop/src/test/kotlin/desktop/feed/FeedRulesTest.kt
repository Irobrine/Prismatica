package desktop.feed

import com.prism.music.data.BestPart
import com.prism.music.data.Heatmap
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.ExplicitContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure feed rules on the desktop: the phone's vectors from app/src/test/.../FeedRulesTest.kt. */
class FeedRulesTest {
    private fun song(id: String, artist: String = "A$id", title: String = "Song $id", sec: Int = 200, explicit: Boolean = false) =
        Song(id, title, listOf(ArtistRef(artist, "UC$artist")), durationSec = sec, explicit = explicit)

    @Test fun theListenersOwnBestPartWins() {
        val s = FeedStart.choose(200_000, mineMs = 12_000, heatMs = 80_000, chorusMs = 60_000)
        assertEquals(FeedStart.Start(12_000, FeedStart.From.MINE), s)
    }

    @Test fun theHeatComesBeforeTheChorus() {
        assertEquals(FeedStart.Start(80_000, FeedStart.From.HEAT), FeedStart.choose(200_000, null, 80_000, 60_000))
    }

    @Test fun nothingFromTheOpeningTwentySeconds() {
        assertEquals(FeedStart.Start(60_000, FeedStart.From.CHORUS), FeedStart.choose(200_000, null, 6_000, 60_000))
        assertEquals(FeedStart.Start(60_000, FeedStart.From.DEFAULT), FeedStart.choose(200_000, null, 6_000, 15_000))
    }

    @Test fun aStartWithoutAWholeClipAfterItIsPassedOver() {
        assertEquals(FeedStart.From.CHORUS, FeedStart.choose(200_000, null, 190_000, 60_000).from)
        val short = FeedStart.choose(30_000, null, null, null)
        assertTrue(short.ms + FeedStart.CLIP_MS <= 30_000)
    }

    @Test fun anUnknownLengthStartsAtTheTop() {
        assertEquals(FeedStart.Start(0, FeedStart.From.DEFAULT), FeedStart.choose(0, null, null, null))
        assertEquals(FeedStart.From.HEAT, FeedStart.choose(0, null, 45_000, null).from)
    }

    @Test fun snappingNeverPullsBackIntoTheOpening() {
        assertEquals(20_500, FeedStart.keepPastOpening(20_500, 17_000))
        assertEquals(42_000, FeedStart.keepPastOpening(43_000, 42_000))
    }

    @Test fun theFeedsHeatPickSkipsTheOpeningsOwnHeat() {
        val curve = Heatmap(2_000, List(100) { i -> when { i == 0 -> 1f; i in 3..8 -> 1f; i in 50..55 -> 0.7f; else -> 0.3f } })
        assertEquals(6_000L, BestPart.peakMs(curve, 200_000))
        assertEquals(100_000L, BestPart.peakMs(curve, 200_000, BestPart.FEED_SKIP_HEAD_MS))
    }

    @Test fun theFeedsChorusPickSkipsTheOpening() {
        val lines = listOf(
            LyricLine(10_000, "Here it comes again"), LyricLine(30_000, "A verse line"), LyricLine(50_000, "Another verse line"),
            LyricLine(70_000, "Here it comes again"), LyricLine(90_000, "Bridge words"), LyricLine(130_000, "Here it comes again"),
        )
        assertEquals(10_000L, BestPart.chorusMs(lines, 200_000))
        assertEquals(70_000L, BestPart.chorusMs(lines, 200_000, BestPart.FEED_SKIP_HEAD_MS))
    }

    private fun rules(heard: Set<String> = emptySet(), refused: Set<String> = emptySet(), explicit: ExplicitContent = ExplicitContent.SHOW) =
        FeedPicks.Rules(heard = { it.id in heard }, refused = { it.id in refused }, explicit = explicit)

    @Test fun heardRefusedAndUnplayableSongsAreLeftOut() {
        val list = listOf(
            song("heard"), song("disliked"), song("ok"), song("short", sec = 45),
            Song("local:1", "A file", listOf(ArtistRef("F"))), song("ep").copy(isEpisode = true),
            song("live").copy(isLive = true), song("up").copy(isUpload = true), song("gone").copy(unavailable = true),
        )
        val picked = FeedPicks.pick(listOf(list), rules(heard = setOf("heard"), refused = setOf("disliked")), emptySet(), 20)
        assertEquals(listOf("ok"), picked.map { it.id })
    }

    @Test fun explicitSongsFollowTheExplicitFilter() {
        val list = listOf(song("clean"), song("e", explicit = true))
        assertEquals(2, FeedPicks.pick(listOf(list), rules(explicit = ExplicitContent.SHOW), emptySet(), 10).size)
        assertEquals(listOf("clean"), FeedPicks.pick(listOf(list), rules(explicit = ExplicitContent.SKIP), emptySet(), 10).map { it.id })
        assertEquals(listOf("clean"), FeedPicks.pick(listOf(list), rules(explicit = ExplicitContent.HIDE), emptySet(), 10).map { it.id })
    }

    @Test fun anotherCopyOfOneSongIsOneCard() {
        val list = listOf(song("1", artist = "X", title = "Glow"), song("2", artist = "X", title = "Glow (Remastered)"), song("3", artist = "Y"))
        assertEquals(listOf("1", "3"), FeedPicks.pick(listOf(list), rules(), emptySet(), 10).map { it.id })
        assertEquals(listOf("3"), FeedPicks.pick(listOf(list), rules(), setOf(FeedPicks.key(list[0])), 10).map { it.id })
    }

    @Test fun sourcesTakeTurns() {
        val radio = listOf(song("r1"), song("r2"), song("r3"))
        val mix = listOf(song("m1"), song("m2"))
        assertEquals(listOf("r1", "m1", "r2", "m2", "r3"), FeedPicks.pick(listOf(radio, mix), rules(), emptySet(), 10).map { it.id })
    }

    @Test fun artistsAreSpreadAndCapped() {
        val list = listOf(song("1", "X"), song("2", "X"), song("3", "X"), song("4", "Y"), song("5", "Z"))
        val picked = FeedPicks.pick(listOf(list), rules(), emptySet(), 10).map { it.primaryArtist }
        assertEquals(FeedPicks.PER_ARTIST, picked.count { it == "X" })
        assertTrue("never the same artist twice running: $picked", picked.zipWithNext().none { (a, b) -> a == b })
        assertEquals(3, FeedPicks.pick(listOf(list), rules(), emptySet(), 3).size)
    }

    @Test fun theCardOnScreenAndTheNextHavePlayers() {
        assertEquals(FeedPreload.Window(listOf(0, 1), listOf(2)), FeedPreload.window(0, 10, dataSaving = false))
        assertEquals(FeedPreload.Window(listOf(5, 6), listOf(7)), FeedPreload.window(5, 10, dataSaving = false))
        assertEquals(FeedPreload.Window(listOf(9), emptyList()), FeedPreload.window(9, 10, dataSaving = false))
    }

    @Test fun dataSaverOnMobileDataFetchesNoAudioAhead() {
        assertEquals(FeedPreload.Window(listOf(3), listOf(4, 5)), FeedPreload.window(3, 10, dataSaving = true))
    }

    @Test fun neverMoreThanTwoPlayers() {
        for (size in 0..6) for (at in -1..size) for (saving in listOf(true, false)) {
            val w = FeedPreload.window(at, size, saving)
            assertTrue(w.players.size <= 2)
            assertTrue(w.players.none { it in w.lookups })
        }
        assertEquals(FeedPreload.Window(emptyList(), emptyList()), FeedPreload.window(0, 0, false))
    }

    @Test fun moreCardsAreFetchedNearTheEnd() {
        assertFalse(FeedPreload.wantsMore(0, 12))
        assertTrue(FeedPreload.wantsMore(9, 12))
        assertTrue(FeedPreload.wantsMore(0, 0))
    }
}
