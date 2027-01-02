package com.prism.music.data

import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.DisplayRow
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.MenuAction
import com.prism.music.data.prefs.MenuGroup
import com.prism.music.data.prefs.PlayerParts
import com.prism.music.data.prefs.availableForLocal
import com.prism.music.data.prefs.menuLayout
import com.prism.music.ui.components.SelectionPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedSongsTest {
    private fun song(
        id: String,
        title: String = "Title $id",
        artist: String = "Artist $id",
        isVideo: Boolean = false,
        isUpload: Boolean = false,
        isEpisode: Boolean = false,
        isLive: Boolean = false,
    ) = Song(
        id = id,
        title = title,
        artists = listOf(ArtistRef(artist)),
        album = AlbumRef("Album $id"),
        isVideo = isVideo,
        isUpload = isUpload,
        isEpisode = isEpisode,
        isLive = isLive,
    )

    @Test
    fun eligibilityAllowsOnlyMusicSongs() {
        assertTrue(PinnedSongs.isEligible(song("yt1")))
        assertTrue(PinnedSongs.isEligible(song("vid1", isVideo = true)))
        assertTrue(PinnedSongs.isEligible(song("up1", isUpload = true)))
        assertTrue(PinnedSongs.isEligible(song("${Song.LOCAL_PREFIX}42")))

        assertFalse(PinnedSongs.isEligible(song("ep1", isEpisode = true)))
        assertFalse(PinnedSongs.isEligible(song("${Song.RSS_PREFIX}abc", isEpisode = true)))
        assertFalse(PinnedSongs.isEligible(song("${Song.RSS_PREFIX}def")))
        assertFalse(PinnedSongs.isEligible(song("live1", isLive = true)))
    }

    @Test
    fun encodeDecodeRoundTripAndNewestFirstOrder() {
        val a = song("a", title = "Alpha")
        val b = song("b", title = "Beta")
        val ep = song("ep", isEpisode = true)

        var list = emptyList<Song>()
        list = PinnedSongs.pin(list, a)
        list = PinnedSongs.pin(list, b)
        list = PinnedSongs.pin(list, ep) // ignored
        assertEquals(listOf("b", "a"), list.map { it.id })

        // Re-pinning moves to top with fresh snapshot and no duplicates.
        val aUpdated = a.copy(title = "Alpha Remastered")
        list = PinnedSongs.pin(list, aUpdated)
        assertEquals(listOf("a", "b"), list.map { it.id })
        assertEquals("Alpha Remastered", list.first().title)

        val encoded = PinnedSongs.encode(list)
        val decoded = PinnedSongs.decode(encoded)
        assertEquals(list, decoded)

        // Malformed JSON degrades cleanly to empty list.
        assertEquals(emptyList<Song>(), PinnedSongs.decode("{not-json"))
        assertEquals(emptyList<Song>(), PinnedSongs.decode(null))

        list = PinnedSongs.unpin(list, "a")
        assertEquals(listOf("b"), list.map { it.id })
    }

    @Test
    fun splitForLibraryPrefersLiveSongIncludesOffSourceAndNeverDuplicates() {
        val liveA = song("a", title = "Live A")
        val staleA = song("a", title = "Stale A")
        val offSourceX = song("x", title = "Off Source X")
        val otherB = song("b", title = "B")
        val otherC = song("c", title = "C")

        val (top, rest) = PinnedSongs.splitForLibrary(
            base = listOf(otherB, liveA, otherC),
            pinned = listOf(offSourceX, staleA),
        )

        // Newest pin first: x then a; a uses live data from base.
        assertEquals(listOf("x", "a"), top.map { it.id })
        assertEquals("Live A", top[1].title)
        assertEquals("Off Source X", top[0].title)
        // Unpinned remainder excludes pinned ids (no duplicate listing).
        assertEquals(listOf("b", "c"), rest.map { it.id })
    }

    @Test
    fun splitForLibraryWorksWhenBaseIsEmpty() {
        val pinned = listOf(song("p2"), song("p1"))
        val (top, rest) = PinnedSongs.splitForLibrary(emptyList(), pinned)
        assertEquals(listOf("p2", "p1"), top.map { it.id })
        assertTrue(rest.isEmpty())
    }

    @Test
    fun selectionPlanFollowsToggleRuleAndFiltersIneligible() {
        val a = song("a")
        val b = song("b")
        val ep = song("ep", isEpisode = true)
        val live = song("live", isLive = true)

        // None pinned -> pin eligible only.
        val (pin1, which1) = SelectionPlan.pin(listOf(a, b, ep, live), emptySet())
        assertTrue(pin1)
        assertEquals(listOf("a", "b"), which1.map { it.id })

        // Partially pinned -> pin only the unpinned eligible ones.
        val (pin2, which2) = SelectionPlan.pin(listOf(a, b, ep), setOf("a"))
        assertTrue(pin2)
        assertEquals(listOf("b"), which2.map { it.id })

        // All eligible pinned (even with ineligible items selected) -> unpin all eligible.
        val (pin3, which3) = SelectionPlan.pin(listOf(a, b, ep, live), setOf("a", "b"))
        assertFalse(pin3)
        assertEquals(listOf("a", "b"), which3.map { it.id })

        // Only ineligible selected -> empty target list (disabled action).
        val (pin4, which4) = SelectionPlan.pin(listOf(ep, live), emptySet())
        assertTrue(pin4)
        assertTrue(which4.isEmpty())
    }

    @Test
    fun dedupViewsPrefersPinnedSongWithoutModifyingDedupPins() {
        val group = Grouping.Group("g1", setOf("a", "b"))
        // Normally "a" wins: it has a dedup pin AND lossless quality.
        val candidates = listOf(
            Candidate("a", isVideo = false, quality = Quality(formatRank = 5), pinned = true),
            Candidate("b", isVideo = true, quality = Quality(formatRank = 4), pinned = false),
        )
        val idsWithBPinnedAtTop = listOf("b", "c", "a")

        // When "b" is preferred (Library -> Songs pin), "b" represents the group at the top and "a" is hidden.
        val withPin = DedupViews(listOf(group), candidates, enabled = true, preferred = listOf("b"))
        val rows = withPin.rows(idsWithBPinnedAtTop)
        assertEquals(2, rows.size)
        val first = rows[0] as DisplayRow.Group
        assertEquals("b", first.representative)
        assertEquals(listOf("a"), first.alternatives)
        assertEquals(DisplayRow.Single("c"), rows[1])
        assertEquals(setOf("a"), withPin.hidden(idsWithBPinnedAtTop))
        assertEquals(listOf("b", "c"), withPin.queue(idsWithBPinnedAtTop))

        // When unpinned (preferred empty), normal dedup representative ("a") is restored.
        val withoutPin = DedupViews(listOf(group), candidates, enabled = true)
        val restoredRows = withoutPin.rows(listOf("c", "a", "b"))
        assertEquals(2, restoredRows.size)
        val restoredGroup = restoredRows[1] as DisplayRow.Group
        assertEquals("a", restoredGroup.representative)
        assertEquals(listOf("b"), restoredGroup.alternatives)
        assertEquals(setOf("b"), withoutPin.hidden(listOf("c", "a", "b")))
        assertEquals(listOf("c", "a"), withoutPin.queue(listOf("c", "a", "b")))

        // When both "b" and "a" are pinned (newest first: b then a), group still appears once with newest pin "b".
        val bothPinned = DedupViews(listOf(group), candidates, enabled = true, preferred = listOf("b", "a"))
        val bothRows = bothPinned.rows(listOf("b", "a", "c"))
        assertEquals(2, bothRows.size)
        assertEquals("b", (bothRows[0] as DisplayRow.Group).representative)
        assertEquals(listOf("b", "c"), bothPinned.queue(listOf("b", "a", "c")))
    }

    @Test
    fun menuActionPinParticipatesInThisSongGroupLocalAndEditorLayout() {
        assertEquals(MenuGroup.SONG, MenuAction.PIN.group)
        assertTrue(MenuAction.PIN.availableForLocal())
        assertTrue(MenuAction.PIN.foldable)

        val defaultLayout = PlayerParts().menuLayout(MenuAction.entries)
        val songGroup = defaultLayout.groups.first { it.first == MenuGroup.SONG }.second
        assertTrue(MenuAction.PIN in songGroup)

        val hiddenLayout = PlayerParts(menuHidden = setOf(MenuAction.PIN)).menuLayout(MenuAction.entries)
        assertTrue(MenuAction.PIN in hiddenLayout.more)
        assertFalse(hiddenLayout.groups.any { MenuAction.PIN in it.second })

        val tileLayout = PlayerParts(menuTiles = listOf(MenuAction.PIN)).menuLayout(MenuAction.entries)
        assertEquals(listOf(MenuAction.PIN), tileLayout.tiles)
    }
}
