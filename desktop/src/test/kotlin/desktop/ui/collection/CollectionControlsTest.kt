package desktop.ui.collection

import com.prism.music.Strings
import com.prism.music.data.prefs.ExplicitContent
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import desktop.data.LibraryOrder
import desktop.ui.offline.DownloadKind
import desktop.ui.components.PlayActionAvailability
import desktop.ui.components.PlayPinAction
import desktop.ui.components.SelectionPlan
import desktop.ui.components.SelectScope
import desktop.ui.components.SongSelection
import desktop.ui.components.ShareCollectionType
import desktop.ui.components.ShareTarget
import desktop.ui.components.collectionShareTarget
import desktop.ui.components.playActionKeys
import desktop.ui.components.shareLink
import desktop.ui.components.trackListText
import desktop.ui.library.badgeText
import desktop.ui.library.buildDedupListState
import desktop.ui.library.groupActionLabel
import desktop.ui.library.toggleDedupGroup
import desktop.ui.offline.downloadedCollectionsData
import desktop.ui.screens.CollectionControlsState
import desktop.ui.screens.CollectionSort
import desktop.ui.screens.InMemoryCollectionPrefs
import desktop.ui.screens.LibraryOrderCollectionPrefs
import desktop.ui.screens.RearrangeBlock
import desktop.ui.screens.availableCollectionSorts
import desktop.ui.screens.collectionGenreCounts
import desktop.ui.screens.collectionSortKeyForPlaylist
import desktop.ui.screens.collectionSortKeyForTag
import desktop.ui.screens.filterCollectionSongs
import desktop.ui.screens.moveSongTo
import desktop.ui.screens.movedSong
import desktop.ui.screens.plannedMove
import desktop.ui.screens.readCollectionSort
import desktop.ui.screens.rearrangeBlock
import desktop.ui.screens.sortCollectionSongs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure collection controls: filters, sorts, persisted choices, rearrange rules, selection, share, dedup and groupings. */
class CollectionControlsTest {
    private val alpha = testSong("a1", "Alpha Song", "Band One", "First Album", "alb1", 200)
    private val beta = testSong("a2", "beta tune", "Band Two", "Second Album", "alb2", 100, explicit = true)
    private val gamma = testSong("a3", "Gamma Video", "Band One", "First Album", "alb1", 300, isVideo = true)
    private val delta = testSong("a4", "Delta", "Band Three", "Third Album", "alb3", 50)
    private val songs = listOf(alpha, beta, gamma, delta)

    @Test
    fun filterHonoursExplicitSongsOnlyKindGenreAndSearch() {
        assertEquals(listOf("a1", "a3", "a4"), filterCollectionSongs(songs, explicit = ExplicitContent.HIDE).map { it.id })
        assertEquals(listOf("a1", "a2", "a4"), filterCollectionSongs(songs, songsOnly = true).map { it.id })

        val saved = { s: Song -> s.id == "a1" }
        assertTrue(DownloadKind.worthShowing(songs, saved))
        assertTrue("a song with a saved video counts as both kinds", DownloadKind.worthShowing(listOf(alpha, delta), saved))
        assertFalse(DownloadKind.worthShowing(listOf(alpha, delta), { false }))
        assertEquals(listOf("a1", "a2", "a4"), filterCollectionSongs(songs, downloadKind = DownloadKind.SONGS).map { it.id })
        assertEquals(listOf("a1", "a3"), filterCollectionSongs(songs, downloadKind = DownloadKind.VIDEOS, videoSaved = saved).map { it.id })
        assertEquals(listOf("a3"), filterCollectionSongs(songs, downloadKind = DownloadKind.VIDEOS).map { it.id })

        // Search reads title, artist and album (haystack), every word anywhere.
        assertEquals(listOf("a1", "a3"), filterCollectionSongs(songs, query = "band one").map { it.id })
        assertEquals(listOf("a1", "a3"), filterCollectionSongs(songs, query = "first album").map { it.id })
        assertEquals(listOf("a2"), filterCollectionSongs(songs, query = "beta").map { it.id })
        // Punctuation only doesn't empty the list.
        assertEquals(songs.map { it.id }, filterCollectionSongs(songs, query = "!!!").map { it.id })

        val genresOf = { id: String -> if (id == "a3") listOf("Jazz") else listOf("Rock") }
        assertEquals(listOf("a1", "a2", "a4"), filterCollectionSongs(songs, genreFilter = "Rock", genresOf = genresOf).map { it.id })
        assertEquals(listOf("a1", "a2", "a4"), filterCollectionSongs(songs, songsOnly = true, genreFilter = "Rock", genresOf = genresOf).map { it.id })
        assertEquals(emptyList<String>(), filterCollectionSongs(songs, songsOnly = true, genreFilter = "Jazz", genresOf = genresOf).map { it.id })
    }

    @Test
    fun sortingModesFollowPhoneRulesAndGenresCounts() {
        assertEquals(listOf("a1", "a2", "a4", "a3"), sortCollectionSongs(songs, CollectionSort.TITLE).map { it.id })
        assertEquals(listOf("a1", "a3", "a4", "a2"), sortCollectionSongs(songs, CollectionSort.ARTIST).map { it.id })
        assertEquals(listOf("a4", "a2", "a1", "a3"), sortCollectionSongs(songs, CollectionSort.DURATION).map { it.id })
        assertEquals(listOf("a1", "a3", "a2", "a4"), sortCollectionSongs(songs, CollectionSort.ALBUM).map { it.id })
        assertEquals(songs.map { it.id }.reversed(), sortCollectionSongs(songs, CollectionSort.OLDEST).map { it.id })
        val genres = mapOf("a1" to "Rock", "a3" to "Jazz", "a2" to "Rock", "a4" to "Jazz")
        assertEquals(listOf("a3", "a4", "a1", "a2"), sortCollectionSongs(songs, CollectionSort.GENRE, genres).map { it.id })

        val counts = collectionGenreCounts(songs, songsOnly = false) { id -> listOfNotNull(genres[id]) }
        assertEquals(listOf("Rock" to 2, "Jazz" to 2), counts)
        val withoutVideos = collectionGenreCounts(songs, songsOnly = true) { id -> listOfNotNull(genres[id]) }
        assertEquals(listOf("Rock" to 2, "Jazz" to 1), withoutVideos)
    }

    @Test
    fun statePersistsSortAndGroupChoicesAndResetsForRearrange() {
        val prefs = InMemoryCollectionPrefs()
        val key = collectionSortKeyForPlaylist("PL1")
        assertEquals(key, "playlist:PL1")
        assertEquals("playlist:tag:night", collectionSortKeyForTag("night"))

        val state = CollectionControlsState(sortKey = key, prefs = prefs, initialGenre = "Jazz")
        assertEquals(CollectionSort.DEFAULT, state.sort)
        state.pickSort(CollectionSort.TITLE)
        assertEquals("TITLE", prefs.sortOf(key))
        state.toggleGroupByGenre()
        assertEquals("on", prefs.sortOf("$key:genre"))
        state.genreFilter = "Rock"
        state.query = "alpha"

        val reopened = CollectionControlsState(
            sortKey = key, prefs = prefs,
            initialShowGenres = false, initialSongsOnly = true, initialShowAlbums = false,
        )
        assertEquals(CollectionSort.TITLE, reopened.sort)
        assertTrue(reopened.groupByGenre)
        assertFalse(reopened.showGenres)
        assertTrue(reopened.songsOnly)
        assertFalse(reopened.showAlbums)

        state.resetForRearrange()
        assertEquals(CollectionSort.DEFAULT, state.sort)
        assertNull(prefs.sortOf(key))
        assertFalse(state.groupByGenre)
        assertNull(prefs.sortOf("$key:genre"))
        assertNull(state.genreFilter)
        assertEquals("", state.query)

        assertEquals(
            listOf(CollectionSort.DEFAULT, CollectionSort.TITLE, CollectionSort.ARTIST, CollectionSort.GENRE, CollectionSort.DURATION, CollectionSort.ALBUM),
            availableCollectionSorts(isDownloads = false, showGenres = true),
        )
        assertTrue(CollectionSort.OLDEST in availableCollectionSorts(isDownloads = true, showGenres = true))
        assertFalse(CollectionSort.GENRE in availableCollectionSorts(isDownloads = true, showGenres = false))

        // LibraryOrder adapter uses the phone's sort:<list> keys.
        val order = LibraryOrder.inMemory()
        val adapter = LibraryOrderCollectionPrefs(order)
        adapter.setSort(key, "ARTIST")
        assertEquals("ARTIST", order.sortOf(key))
        assertEquals(CollectionSort.ARTIST, readCollectionSort(adapter, key))
    }

    @Test
    fun rearrangeRulesAndPureMoves() {
        assertEquals(RearrangeBlock.SMART, rearrangeBlock(true, true, songs, false, false, false))
        assertEquals(RearrangeBlock.NOT_EDITABLE, rearrangeBlock(false, false, songs, false, false, false))
        assertEquals(RearrangeBlock.TOO_SHORT, rearrangeBlock(true, false, listOf(alpha), false, false, false))
        assertEquals(RearrangeBlock.SONGS_ONLY, rearrangeBlock(true, false, songs, true, false, false))
        assertEquals(RearrangeBlock.LOADING_MORE, rearrangeBlock(true, false, songs, false, true, false))
        assertEquals(RearrangeBlock.DUPLICATES, rearrangeBlock(true, false, listOf(alpha, alpha.copy()), false, false, true))
        assertEquals(RearrangeBlock.NONE, rearrangeBlock(true, false, songs, false, false, true))

        assertEquals(listOf("a2", "a1", "a3", "a4"), moveSongTo(songs, "a1", 1)?.map { it.id })
        assertNull(moveSongTo(songs, "missing", 1))
        assertNull(moveSongTo(songs, "a1", 0))
        val moved = moveSongTo(songs, "a1", 1)!!
        assertEquals("a1", movedSong(songs, moved)?.id)
        assertEquals(moved, plannedMove(songs, "a1", 1))
    }

    @Test
    fun selectionModelSupportsClicksCheckboxesRangesAllAndClear() {
        val scope = SelectScope().also { it.songs = songs }
        val selection = SongSelection()
        assertFalse(selection.selecting)

        // Plain click plays (not consumed); Ctrl-click starts picking.
        assertFalse(selection.handleClick(alpha, 0, songs, ctrl = false, shift = false, scope = scope))
        assertFalse(selection.selecting)
        assertTrue(selection.handleClick(alpha, 0, songs, ctrl = true, shift = false, scope = scope))
        assertTrue(selection.selecting)
        assertEquals(setOf("a1"), selection.picked?.keys)
        assertEquals(0, selection.anchorIndex)

        // Shift-click picks the range from the anchor.
        assertTrue(selection.handleClick(gamma, 2, songs, ctrl = false, shift = true, scope = scope))
        assertEquals(setOf("a1", "a2", "a3"), selection.picked?.keys)

        // Plain click while picking toggles.
        assertTrue(selection.handleClick(beta, 1, songs, ctrl = false, shift = false, scope = scope))
        assertEquals(setOf("a1", "a3"), selection.picked?.keys)

        // Checkbox toggles/starts; right-click starts when not picking.
        selection.clear()
        selection.checkboxClick(beta, 1, songs, scope)
        assertEquals(setOf("a2"), selection.picked?.keys)
        selection.rightClick(delta, 3, songs, scope)
        assertEquals(setOf("a2", "a4"), selection.picked?.keys)

        // All picks every song from the scope, then unpicks the scope's songs.
        selection.all()
        assertEquals(songs.map { it.id }.toSet(), selection.picked?.keys)
        selection.all()
        assertFalse(selection.selecting)
        assertNull(selection.scope)
    }

    @Test
    fun selectionPlanChoosesLikeDownloadPlaylistTagsAndCopyText() {
        val liked = setOf("a1")
        assertEquals(true to listOf(beta), SelectionPlan.like(listOf(alpha, beta), liked))
        assertEquals(false to listOf(alpha), SelectionPlan.like(listOf(alpha), liked))
        assertEquals(emptyList<Song>(), SelectionPlan.like(emptyList(), liked).second)

        val downloaded = setOf("a1")
        assertEquals(true to listOf(delta), SelectionPlan.download(listOf(alpha, delta)) { it.id in downloaded })
        assertEquals(false to listOf(alpha, delta), SelectionPlan.download(listOf(alpha, delta)) { true })

        val rss = Song("rss:1", "Episode", isEpisode = true)
        assertEquals(listOf(alpha, delta), SelectionPlan.forPlaylist(listOf(alpha, rss, delta)))
        assertEquals(listOf(alpha, delta), SelectionPlan.taggable(listOf(alpha, rss, delta)))
        assertEquals(listOf(alpha), SelectionPlan.snooze(listOf(alpha, rss, alpha)))
        assertTrue(SelectionPlan.maySuggest(alpha))
        assertFalse(SelectionPlan.maySuggest(rss))

        val text = SelectionPlan.copyText(listOf(alpha), youtubeLinks = false)
        assertTrue(text.contains("Alpha Song — Band One"))
        assertTrue(text.contains("https://music.youtube.com/watch?v=a1"))
        assertTrue(SelectionPlan.copyText(listOf(alpha), youtubeLinks = true).contains("https://youtu.be/a1"))
        assertFalse(SelectionPlan.copyText(listOf(rss), youtubeLinks = true).contains("http"))
    }

    @Test
    fun shareTargetsUseShareLinksAndTrackLists() {
        Strings.withLanguage("en") {
            val album = collectionShareTarget(
                ShareCollectionType.ALBUM, "MPREb1", "First Album",
                subtitle = "Band One", artists = listOf("Band One", "Guest"), releaseKind = "Album", songs = songs,
            )
            assertEquals("https://music.youtube.com/browse/MPREb1", album.url)
            assertEquals("Band One, Guest", album.subtitle)
            assertEquals("Album", album.kind)

            val playlist = collectionShareTarget(
                ShareCollectionType.PLAYLIST, "PL1", "Mix", subtitle = "Playlist • Curated",
                owned = true, privacy = "PRIVATE", songs = songs,
            )
            assertEquals("https://music.youtube.com/playlist?list=PL1", playlist.url)
            assertEquals("Curated", playlist.subtitle)
            assertEquals("PL1", playlist.playlistId)
            assertEquals("PRIVATE", playlist.privacy)

            val liked = collectionShareTarget(ShareCollectionType.LIKED, "liked", "Liked", songs = songs)
            assertNull(liked.url)
            assertEquals(songCount(songs.size), liked.subtitle)
            assertEquals(songs, liked.songs)

            val downloads = collectionShareTarget(ShareCollectionType.DOWNLOADS, "downloads", "Downloads", songs = songs)
            assertNull(downloads.url)
            assertEquals(songs, downloads.songs)

            val mix = collectionShareTarget(ShareCollectionType.MIX, "daily:1", "Daily Mix", subtitle = "Made for you", songs = songs)
            assertNull(mix.url)

            val prism = collectionShareTarget(ShareCollectionType.PRISM, "prism:1", "Prism list", songs = songs)
            assertNull(prism.url)
            assertEquals(songs, prism.songs)

            val tag = collectionShareTarget(ShareCollectionType.TAG, "night", "night", songs = songs)
            assertNull(tag.url)
            assertEquals(songs, tag.songs)

            assertEquals(playlist.url, shareLink(playlist, youtubeLinks = false))
            assertEquals("https://www.youtube.com/playlist?list=PL1", shareLink(playlist, youtubeLinks = true))
            assertNull(shareLink(liked, youtubeLinks = true))

            val target = ShareTarget("List", "2 songs", "Playlist", null, null, songs = songs)
            val text = trackListText(target)
            assertTrue(text.startsWith("List · 2 songs"))
            assertTrue(text.contains("1. Alpha Song — Band One"))
            assertTrue(text.contains("2. beta tune — Band Two"))
            val many = ShareTarget("Big", "", "Playlist", null, null, songs = (1..55).map { testSong("x$it", "Song $it") })
            val big = trackListText(many) { "and ${it} more" }
            assertTrue(big.contains("50. Song 50"))
            assertTrue(big.endsWith("and 5 more"))
            assertFalse(big.contains("51. Song 51"))
        }
    }

    @Test
    fun dedupListHidesAlternativesUntilExpandedAndQueueSkipsThem() {
        val songs = listOf(testSong("d1", "Same"), testSong("d1b", "Same video", isVideo = true), testSong("d2", "Other"))
        val controller = TestDedupController(isEnabled = true, initialGroups = listOf(Grouping.Group("g1", setOf("d1", "d1b"))))

        val collapsed = buildDedupListState(
            songs = songs, scope = DedupScope.PLAYLISTS, expanded = emptySet(), buildLines = true,
            controller = controller, enabled = true, groups = controller.groups.value, suggestions = emptyList(),
        )
        assertTrue(collapsed.enabled)
        assertEquals(2, collapsed.lines.size)
        val rep = collapsed.lines.first { it.isGroup }
        assertTrue(rep.representative)
        assertEquals(2, rep.count)
        assertEquals(com.prism.music.tr(com.prism.music.R.string.dedup_versions, 2), rep.groupActionLabel(emptySet()))
        assertEquals(com.prism.music.tr(com.prism.music.R.string.dedup_off), rep.groupActionLabel(setOf("g1")))
        assertEquals(com.prism.music.tr(com.prism.music.R.string.dedup_versions, 2), rep.badgeText())
        assertTrue(collapsed.hidden.contains("d1b") || collapsed.hidden.contains("d1"))
        assertEquals(2, collapsed.queue(songs).size)

        val expanded = buildDedupListState(
            songs = songs, scope = DedupScope.PLAYLISTS, expanded = setOf("g1"), buildLines = true,
            controller = controller, enabled = true, groups = controller.groups.value, suggestions = emptyList(),
        )
        assertEquals(3, expanded.lines.size)
        val alt = expanded.lines.first { it.alternative }
        assertEquals(com.prism.music.tr(com.prism.music.R.string.dedup_group), alt.badgeText())
        assertEquals(setOf("g1"), toggleDedupGroup(emptySet(), "g1"))
        assertEquals(emptySet<String>(), toggleDedupGroup(setOf("g1"), "g1"))

        val disabled = buildDedupListState(
            songs = songs, scope = DedupScope.PLAYLISTS, expanded = emptySet(), buildLines = true,
            controller = controller, enabled = false, groups = emptyList(), suggestions = emptyList(),
        )
        assertFalse(disabled.enabled)
        assertEquals(songs, disabled.queue(songs))
        assertEquals(songs.map { it.id }, disabled.lines.map { it.song.id })
    }

    @Test
    fun playActionKeysOnlyIncludeAvailableActions() {
        val available = PlayActionAvailability(addToPlaylist = true, copyAsPrism = true, pinToHome = true, dedupManager = true)
        val keys = playActionKeys(available)
        assertTrue(keys.containsAll(listOf("play", "shuffle", "play_next", "add_to_queue", "add_to_playlist", "copy_as_prism", "pin_home", "dedup_manager")))
        assertFalse(keys.contains("download"))
        assertFalse(keys.contains("keep_downloaded"))
        assertFalse(keys.contains("delete"))
        assertFalse(keys.any { it.contains("dj") || it.contains("widget") || it.contains("story") })
        // Pin action carries the current Home layout and pin.
        val pin = com.prism.music.data.prefs.HomeSectionConfig("pin:playlist:PL1", "Mix")
        val action = PlayPinAction(listOf(pin), pin, {})
        assertEquals(pin, action.config)
    }

    @Test
    fun downloadedCollectionsGroupKeptPagesAndCompletedSongs() {
        val nat = "Nobody Real"
        val a1 = testSong("d1", "One", nat, "Made-up Album", "alb1", thumbnail = "t1")
        val a2 = testSong("d2", "Two", nat, "Made-up Album", "alb1")
        val b1 = testSong("d3", "Three", nat, "Other Album", "alb2")
        val b2 = testSong("d4", "Four", nat, "Other Album", "alb2")
        val single = testSong("d5", "Single", nat, "One Song Album", "alb3")
        val skipped = testSong("d6", "Skipped", nat, "Kept Album", "alb4")
        val keptSong = testSong("d7", "Kept", nat, "Kept Album", "alb4")
        val notDone = testSong("d8", "Not done", nat, "Not done album", "alb5")
        val completed = listOf(a1, a2, b1, b2, single, keptSong)

        val keptPages = listOf(
            "alb4" to CollectionPage("alb4", CollectionKind.ALBUM, "Kept Album", "", thumbnail = null, songs = listOf(skipped, keptSong)),
            "PLkept" to CollectionPage("PLkept", CollectionKind.PLAYLIST, "Kept Playlist", "", thumbnail = null, songs = listOf(a1, a2)),
            "PLshort" to CollectionPage("PLshort", CollectionKind.PLAYLIST, "Short", "", thumbnail = null, songs = listOf(a1)),
            "PLnotdone" to CollectionPage("PLnotdone", CollectionKind.PLAYLIST, "Not done", "", thumbnail = null, songs = listOf(b1, notDone)),
        )
        val done = completed.mapTo(HashSet()) { it.id }
        val data = downloadedCollectionsData(
            keptPages = keptPages,
            completedSongs = completed,
            done = done,
            skipped = setOf("d6"),
            downloadedLabel = { "Downloaded · $it" },
        )
        // From songs: Made-up Album (2 songs) and Other Album (2); One Song Album has only 1.
        val albumTitles = data.albums.map { it.title }
        assertTrue(albumTitles.containsAll(listOf("Made-up Album", "Other Album", "Kept Album")))
        assertFalse(albumTitles.contains("One Song Album"))
        assertEquals(1, data.albums.count { it.title == "Kept Album" }) // deduped by title + artist
        val madeUp = data.albums.first { it.title == "Made-up Album" }
        assertEquals("alb1", madeUp.id)
        assertTrue(madeUp.subtitle.contains("Downloaded · 2"))
        assertEquals(listOf("d1", "d2"), data.albumSongs["alb1"]?.map { it.id })
        // Playlist kept page: fully downloaded (skips not involved) and at least 2 songs.
        assertEquals(listOf("Kept Playlist"), data.playlists.map { it.title })
        assertEquals(listOf("d1", "d2"), data.playlistSongs["PLkept"]?.map { it.id })
        // Query filters kept pages and from-song albums get filtered out when `filtered` and visible doesn't match.
        val filtered = downloadedCollectionsData(
            keptPages = keptPages, completedSongs = completed, visible = emptyList(), filtered = true,
            done = done, skipped = setOf("d6"), query = "kept", downloadedLabel = { "Downloaded · $it" },
        )
        assertEquals(listOf("Kept Playlist"), filtered.playlists.map { it.title })
        assertTrue(filtered.albums.none { it.title == "Made-up Album" })
        // Sorted TITLE / ARTIST / OLDEST.
        val byTitle = downloadedCollectionsData(
            keptPages = keptPages, completedSongs = completed, done = done, skipped = setOf("d6"), sort = CollectionSort.TITLE,
        )
        assertEquals(byTitle.albums.map { it.title.lowercase() }.sorted(), byTitle.albums.map { it.title.lowercase() })
        val oldest = downloadedCollectionsData(
            keptPages = keptPages, completedSongs = completed, done = done, skipped = setOf("d6"), sort = CollectionSort.OLDEST,
        )
        assertEquals(listOf("alb4", "alb2", "alb1"), oldest.albums.map { it.id })
        // Hidden if empty.
        val none = downloadedCollectionsData(emptyList(), emptyList(), done = emptySet())
        assertTrue(none.isEmpty)
    }

    @Test
    fun downloadedCollectionsDedupSameAlbumTitleAndArtistAcrossIdsAndKeptPages() {
        val a = testSong("a1", "A", "Artist", "Same", "albA")
        val b = testSong("a2", "B", "Artist", "Same", "albA")
        val c = testSong("a3", "C", "Artist", "Same", "albA")
        val kept = "albA" to CollectionPage(
            "albA", CollectionKind.ALBUM, "Same", "", thumbnail = null, songs = listOf(a, b),
            artists = listOf(com.prism.music.data.model.ArtistRef("Artist")),
        )
        val data = downloadedCollectionsData(
            keptPages = listOf(kept), completedSongs = listOf(a, b, c), done = setOf("a1", "a2", "a3"),
        )
        assertEquals(1, data.albums.count { it.title == "Same" })
    }
}
