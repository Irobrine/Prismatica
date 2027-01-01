package desktop.ui.collection

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.DedupPrefs
import desktop.offline.DesktopDownloads
import desktop.offline.DesktopNetwork
import desktop.offline.DownloadEntry
import desktop.offline.DownloadIndex
import desktop.offline.DownloadState
import desktop.offline.FileFetcher
import desktop.offline.LocalOffline
import desktop.offline.Offline
import desktop.offline.OfflineCovers
import desktop.offline.SongSource
import desktop.scan.dedup.LocalDedup
import desktop.ui.components.SelectScope
import desktop.ui.components.SelectionBar
import desktop.ui.components.ShareTarget
import desktop.ui.components.SongActions
import desktop.library.OwnLibrary
import desktop.ui.components.SongSelection
import desktop.ui.library.SmartPlaylistScreen
import desktop.ui.offline.DownloadedCollections
import desktop.ui.screens.InMemoryCollectionPrefs
import desktop.ui.screens.PlaylistScreen
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Desktop collection parity UI: controls, select-many, share, play actions, rearrange/undo, dedup and Downloads cards. */
class CollectionUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var scope: CoroutineScope
    private val opened = ArrayList<AutoCloseable>()

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        OfflineMode.active = false
    }

    @After fun tearDown() {
        OfflineMode.active = false
        opened.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private fun playlistPage(
        id: String = "PL1",
        title: String = "Made-up mix",
        songs: List<Song>,
        owned: Boolean = false,
        setVideoIds: Map<String, String> = emptyMap(),
    ) = CollectionPage(
        id, CollectionKind.PLAYLIST, title, "Curated", thumbnail = null, songs = songs,
        owned = owned, setVideoIds = setVideoIds,
    )

    private fun count(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun top(tag: String) =
        rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun searchSortGenreAndDownloadKindChipsFilterAndSort() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "Beta tune", "Quartet", "First Album", "alb1")
            val s2 = testSong("s2", "alpha song", "Trio", "Second Album", "alb2")
            val s3 = testSong("s3", "Gamma video", "Trio", "First Album", "alb1", isVideo = true)
            val source = TestMusicSource(onPlaylist = { id -> playlistPage(id, songs = listOf(s1, s2, s3)) })
            val listening = TestListening(mapOf("s1" to "Rock", "s2" to "Jazz", "s3" to "Rock"))
            val prefs = InMemoryCollectionPrefs()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(playlistHeroCover = false)) {
                    PlaylistScreen("PL1", "Made-up mix", source, onPlaySongs = { _, _ -> }, onNavigate = {}, listening = listening, prefs = prefs)
                }
            }
            rule.waitForIdle()
            assertTrue(
                "loaded rows: s1=${count("playlist_track_s1")} s2=${count("playlist_track_s2")} s3=${count("playlist_track_s3")}",
                count("playlist_track_s1") > 0 && count("playlist_track_s2") > 0 && count("playlist_track_s3") > 0,
            )

            // Search: every word in title/artist/album.
            rule.onNodeWithTag("collectionSearch").performTextInput("first album")
            rule.waitUntil(5_000) { count("playlist_track_s1") > 0 }
            assertEquals(0, count("playlist_track_s2"))
            assertTrue(count("playlist_track_s3") > 0)
            rule.onNodeWithTag("collectionSearch").performTextReplacement("")
            rule.waitUntil(5_000) { count("playlist_track_s1") > 0 && count("playlist_track_s2") > 0 }

            // Sort by title persists under the phone's playlist key and orders rows.
            rule.onNodeWithTag("collectionSortButton").performClick()
            rule.onNodeWithTag("collection_sort_title").performClick()
            rule.waitForIdle()
            assertEquals("TITLE", prefs.sortOf("playlist:PL1"))
            assertTrue(top("playlist_track_s2") < top("playlist_track_s1")) // alpha < Beta
            assertTrue(top("playlist_track_s1") < top("playlist_track_s3")) // Beta < Gamma

            // Genre chips: only Jazz while picked; All brings the others back.
            rule.waitUntil(5_000) { count("playlist_genre_Jazz") > 0 }
            rule.onNodeWithTag("playlist_genre_Jazz").performClick()
            rule.waitForIdle()
            assertTrue(count("playlist_track_s2") > 0)
            assertEquals(0, count("playlist_track_s1"))
            rule.onNodeWithTag("playlist_genre_all").performClick()
            rule.waitForIdle()
            assertTrue(count("playlist_track_s1") > 0)

            // Kind chips show for a mixed list and filter Videos/Songs; worthShowing hides with only one kind.
            rule.onNodeWithTag("downloadKind:VIDEOS").performClick()
            rule.waitForIdle()
            assertTrue(count("playlist_track_s3") > 0)
            assertEquals(0, count("playlist_track_s1"))
            rule.onNodeWithTag("downloadKind:ALL").performClick()
            rule.waitForIdle()
            assertTrue(count("playlist_track_s1") > 0)

            // Songs only from the sort menu hides video rows and persists its toggle action.
            rule.onNodeWithTag("collectionSortButton").performClick()
            rule.onNodeWithTag("songsOnlyMenu").performClick()
            rule.waitForIdle()
            assertTrue(count("playlist_track_s1") > 0)
            assertEquals(0, count("playlist_track_s3"))
            rule.onNodeWithTag("collectionSortButton").performClick()
            rule.onNodeWithTag("songsOnlyMenu").performClick()
            rule.waitForIdle()
            assertTrue(count("playlist_track_s3") > 0)
        }
    }

    @Test
    fun selectManyCheckboxBatchActionsAndShareCopy() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "One")
            val s2 = testSong("s2", "Two")
            val s3 = testSong("s3", "Three")
            val source = TestMusicSource(onPlaylist = { id -> playlistPage(id, songs = listOf(s1, s2, s3)) })
            val next = ArrayList<List<String>>()
            val queue = ArrayList<List<String>>()
            val toPlaylist = ArrayList<List<String>>()
            val tagged = ArrayList<List<String>>()
            val toggledLiked = ArrayList<String>()
            val copied = ArrayList<String>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings(playlistHeroCover = false)) {
                    PlaylistScreen(
                        "PL1", "Made-up mix", source,
                        onPlaySongs = { _, _ -> }, onNavigate = {},
                        songActions = SongActions(
                            enabled = true,
                            likedIds = setOf("s1"),
                            onToggleLike = { toggledLiked += it.id },
                        ),
                        onPlayNextSongs = { list -> next += list.map { it.id } },
                        onAddToQueueSongs = { list -> queue += list.map { it.id } },
                        onAddToPlaylistSongs = { list -> toPlaylist += list.map { it.id } },
                        onAddTagSongs = { list -> tagged += list.map { it.id } },
                        shareCopyText = { copied += it },
                    )
                }
            }
            rule.waitForIdle()
            assertEquals(0, count("selection_bar"))

            // Checkbox starts picking, another adds, Play next sends both and clears.
            rule.onNodeWithTag("selection_check_s1").performClick()
            rule.onNodeWithTag("selection_bar").assertExists()
            rule.onNodeWithTag("selection_check_s2").performClick()
            rule.onNodeWithTag("selection_play_next").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1", "s2")), next)
            assertEquals(0, count("selection_bar"))

            // Add to queue, playlist, tag callbacks.
            rule.onNodeWithTag("selection_check_s1").performClick()
            rule.onNodeWithTag("selection_add_queue").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1")), queue)
            rule.onNodeWithTag("selection_check_s1").performClick()
            rule.onNodeWithTag("selection_check_s3").performClick()
            rule.onNodeWithTag("selection_add_playlist").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1", "s3")), toPlaylist)
            rule.onNodeWithTag("selection_check_s1").performClick()
            rule.onNodeWithTag("selection_add_tag").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1")), tagged)

            // Like chooses only the not-yet-liked picked songs (s1 is liked, s2 isn't).
            rule.onNodeWithTag("selection_check_s1").performClick()
            rule.onNodeWithTag("selection_check_s2").performClick()
            rule.onNodeWithTag("selection_like").performClick()
            rule.waitForIdle()
            assertEquals(listOf("s2"), toggledLiked)

            // Copy writes links; Share opens the desktop Share dialog (no Android intents).
            rule.onNodeWithTag("selection_check_s1").performClick()
            rule.onNodeWithTag("selection_copy").performClick()
            rule.waitForIdle()
            assertTrue(copied.last().contains("One — Made-up Artist"))
            assertTrue(copied.last().contains("https://music.youtube.com/watch?v=s1"))
            rule.onNodeWithTag("selection_share").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("share_dialog").assertExists()
            rule.onNodeWithTag("share_copy_tracks").performClick()
            rule.waitForIdle()
            assertTrue(copied.last().contains("1. One — Made-up Artist"))
            rule.onNodeWithTag("share_close").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("share_dialog").assertDoesNotExist()
            // No unsupported batch actions are offered.
            assertEquals(0, count("selection_remove"))
            assertEquals(0, count("selection_download"))
        }
    }

    @Test
    fun shareDialogRespectsYoutubeLinksAndTrackLists() {
        Strings.withLanguage("en") {
            val songs = listOf(testSong("s1", "One"), testSong("s2", "Two"))
            val source = TestMusicSource(onPlaylist = { id -> playlistPage(id, songs = songs) })
            var settings by mutableStateOf(AppSettings())
            val copied = ArrayList<String>()
            var targetOverride by mutableStateOf<ShareTarget?>(null)
            rule.setContent {
                PrismDesktopTheme(settings = settings) {
                    PlaylistScreen(
                        "PLshare", "Made-up mix", source,
                        onPlaySongs = { _, _ -> }, onNavigate = {},
                        shareCopyText = { copied += it },
                        shareTarget = targetOverride,
                    )
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("playlist_share").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("share_dialog").assertExists()
            rule.onNodeWithTag("share_link_text").assertExists()
            rule.onNodeWithTag("share_copy_link").performClick()
            assertEquals("https://music.youtube.com/playlist?list=PLshare", copied.last())

            settings = settings.copy(shareYoutubeLinks = true)
            rule.waitForIdle()
            rule.onNodeWithTag("share_copy_link").performClick()
            assertEquals("https://www.youtube.com/playlist?list=PLshare", copied.last())
            rule.onNodeWithTag("share_close").performClick()
            rule.waitForIdle()

            // A Prism-only list has no link: copy its track list.
            targetOverride = ShareTarget("Liked", "2 songs", "Playlist", null, null, songs = songs)
            rule.waitForIdle()
            rule.onNodeWithTag("playlist_share").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("share_copy_link").assertDoesNotExist()
            rule.onNodeWithTag("share_copy_tracks").performClick()
            rule.waitForIdle()
            assertTrue(copied.last().contains("1. One — Made-up Artist"))
            assertTrue(copied.last().contains("2. Two — Made-up Artist"))
        }
    }

    @Test
    fun playActionsMenuWiresSupportedCallbacksAndOmitsDeadOnes() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "One")
            val s2 = testSong("s2", "Two")
            val source = TestMusicSource(onPlaylist = { id ->
                playlistPage(id, title = "Mine", songs = listOf(s1, s2), owned = true)
            })
            val next = ArrayList<List<String>>()
            val queue = ArrayList<List<String>>()
            val toPlaylist = ArrayList<List<String>>()
            val prismCopies = ArrayList<Pair<String, List<String>>>()
            var pinnedLayout: List<com.prism.music.data.prefs.HomeSectionConfig>? = null
            var toggledLibrary = 0
            var excludedToggle = 0
            val renamed = ArrayList<Pair<String, String>>()
            val deleted = ArrayList<Pair<String, String>>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    PlaylistScreen(
                        "PLmine", "Mine", source,
                        onPlaySongs = { _, _ -> }, onNavigate = {},
                        songActions = SongActions(enabled = true, signedIn = true),
                        onPlayNextSongs = { list -> next += list.map { it.id } },
                        onAddToQueueSongs = { list -> queue += list.map { it.id } },
                        onAddToPlaylistSongs = { list -> toPlaylist += list.map { it.id } },
                        onCopyAsPrism = { title, list -> prismCopies += title to list.map { it.id } },
                        onSetHomeLayout = { layout -> pinnedLayout = layout },
                        onToggleLibrary = { toggledLibrary++ },
                        onToggleExclusion = { excludedToggle++ },
                        onRenamePlaylist = { id, title -> renamed += id to title },
                        onDeletePlaylist = { id, title -> deleted += id to title },
                    )
                }
            }
            rule.waitForIdle()

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_play_next").assertExists()
            rule.onNodeWithTag("collection_menu_add_queue").assertExists()
            rule.onNodeWithTag("collection_menu_add_to_playlist").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1", "s2")), toPlaylist)

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_play_next").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1", "s2")), next)

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_add_queue").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("s1", "s2")), queue)

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_copy_as_prism").performClick()
            rule.waitForIdle()
            assertEquals("Mine" to listOf("s1", "s2"), prismCopies.last())

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_pin_home").performClick()
            rule.waitForIdle()
            assertNotNull(pinnedLayout)
            assertTrue(pinnedLayout!!.any { it.key.contains("PLmine") })

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_toggle_library").performClick()
            rule.waitForIdle()
            assertEquals(1, toggledLibrary)

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_exclusions").performClick()
            rule.waitForIdle()
            assertEquals(1, excludedToggle)

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("playlist_menu_rename").performClick()
            rule.waitForIdle()
            assertEquals("PLmine" to "Mine", renamed.last())

            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("playlist_menu_delete").performClick()
            rule.waitForIdle()
            assertEquals("PLmine" to "Mine", deleted.last())

            // Unsupported/dead actions are omitted: no downloads/keep without offline, no dedup manager without one,
            // no Android share sheet/DJ/widget items.
            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_download").assertDoesNotExist()
            rule.onNodeWithTag("playlist_menu_keep").assertDoesNotExist()
            rule.onNodeWithTag("collection_menu_dedup").assertDoesNotExist()
            rule.onNodeWithTag("collection_menu_change_cover").assertDoesNotExist()
        }
    }

    @Test
    fun rearrangeMoveUndoAndRollback() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "One")
            val s2 = testSong("s2", "Two")
            val s3 = testSong("s3", "Three")
            val page = playlistPage("PL1", songs = listOf(s1, s2, s3), owned = true, setVideoIds = mapOf("s1" to "slot1", "s2" to "slot2", "s3" to "slot3"))
            val source = TestMusicSource(onPlaylist = { page })
            val moves = ArrayList<Triple<String, String, String?>>()
            var fail = false
            val messages = ArrayList<String>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    PlaylistScreen(
                        "PL1", "Made-up mix", source,
                        onPlaySongs = { _, _ -> }, onNavigate = {},
                        songActions = SongActions(enabled = true, signedIn = true, onMessage = { messages += it }),
                        onMovePlaylistItem = { _, videoId, setVideoId, nextSetVideoId, onDone ->
                            moves += Triple(videoId, setVideoId, nextSetVideoId)
                            if (fail) onDone(false, "no") else onDone(true, null)
                        },
                    )
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_rearrange").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("rearrange_bar").assertExists()

            // Move s1 down one: successor s3's slot is sent; undo bar shows.
            rule.onNodeWithTag("rearrange_down_s1").performClick()
            rule.waitForIdle()
            assertEquals(Triple("s1", "slot1", "slot3"), moves.last())
            rule.onNodeWithTag("rearrange_undo_bar").assertExists()
            assertTrue(top("playlist_track_s2") < top("playlist_track_s1"))

            // Undo puts it back (the moved song is whichever one moved in the pure diff).
            rule.onNodeWithTag("rearrange_undo").performClick()
            rule.waitForIdle()
            assertEquals(2, moves.size)
            assertTrue(top("playlist_track_s1") < top("playlist_track_s2"))
            rule.onNodeWithTag("rearrange_undo_bar").assertDoesNotExist()

            // Failure rolls back the row and says why.
            fail = true
            rule.onNodeWithTag("rearrange_down_s1").performClick()
            rule.waitForIdle()
            assertTrue(messages.any { it.contains("Couldn't move it") })
            assertTrue(top("playlist_track_s1") < top("playlist_track_s2"))
            rule.onNodeWithTag("rearrange_undo_bar").assertDoesNotExist()

            // Done leaves rearranging.
            rule.onNodeWithTag("rearrange_done").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("rearrange_bar").assertDoesNotExist()
        }
    }

    @Test
    fun rearrangeIsBlockedForDuplicatesAndShowsMessage() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "One")
            val dup = testSong("s1", "One again")
            val source = TestMusicSource(onPlaylist = { id -> playlistPage(id, songs = listOf(s1, dup), owned = true) })
            val messages = ArrayList<String>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    PlaylistScreen(
                        "PL1", "Made-up mix", source,
                        onPlaySongs = { _, _ -> }, onNavigate = {},
                        songActions = SongActions(enabled = true, signedIn = true, onMessage = { messages += it }),
                        onMovePlaylistItem = { _, _, _, _, onDone -> onDone(true, null) },
                    )
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("playlist_menu").performClick()
            rule.onNodeWithTag("collection_menu_rearrange").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("rearrange_bar").assertDoesNotExist()
            assertTrue(messages.any { it.contains("twice") })
        }
    }

    @Test
    fun dedupHidesAlternativesExpandsAndAlternativeTapPlaysExactVersion() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "Same")
            val s1b = testSong("s1b", "Same video", isVideo = true)
            val s2 = testSong("s2", "Other")
            val page = playlistPage("PL1", songs = listOf(s1, s1b, s2))
            val source = TestMusicSource(onPlaylist = { page })
            val rep = Representative.select(listOf(Candidate("s1", false), Candidate("s1b", true)), setOf("s1", "s1b"))!!
            val alt = if (rep == "s1") "s1b" else "s1"
            val controller = TestDedupController(isEnabled = true, initialGroups = listOf(Grouping.Group("g1", setOf("s1", "s1b"))))
            val played = ArrayList<Pair<List<String>, Int>>()
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalDedup provides controller) {
                        PlaylistScreen(
                            "PL1", "Made-up mix", source,
                            onPlaySongs = { list, i -> played += list.map { it.id } to i },
                            onNavigate = {},
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { count("playlist_track_$rep") > 0 }
            assertEquals(0, count("playlist_track_$alt"))
            rule.onNodeWithTag("dedup_expand_g1").assertExists()

            // Expand via the badge, then an alternative tap plays the full list at that exact version.
            rule.onNodeWithTag("dedup_expand_g1").performClick()
            rule.waitForIdle()
            assertTrue(count("playlist_track_$alt") > 0)
            rule.onNodeWithTag("dedup_alternative_$alt").assertExists()
            rule.onNodeWithTag("playlist_track_$alt").performClick()
            rule.waitForIdle()
            assertEquals(listOf("s1", "s1b", "s2"), played.last().first)
            assertEquals(listOf("s1", "s1b", "s2").indexOf(alt), played.last().second)

            // The collection Play button uses the deduplicated queue: no alternative.
            rule.onNodeWithTag("playlist_play").performClick()
            rule.waitForIdle()
            assertFalse(alt in played.last().first)
            assertTrue(rep in played.last().first)

            // Collapse again.
            rule.onNodeWithTag("dedup_expand_g1").performClick()
            rule.waitForIdle()
            assertEquals(0, count("playlist_track_$alt"))

            // Override toggle and inherit live in the sort menu.
            rule.onNodeWithTag("collectionSortButton").performClick()
            rule.onNodeWithTag("collection_dedup_toggle").performClick()
            rule.waitForIdle()
            assertEquals(listOf(DedupScope.PLAYLISTS to false), controller.overrideCalls)
        }
    }

    @Test
    fun dedupOverrideToggleAndInheritFromSortMenu() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "One")
            val source = TestMusicSource(onPlaylist = { id -> playlistPage(id, songs = listOf(s1)) })
            val controller = TestDedupController(isEnabled = false)
            val settings = AppSettings(
                behavior = AppSettings().behavior.copy(
                    dedup = DedupPrefs(enabled = false, overrides = "playlists:true"),
                ),
            )
            rule.setContent {
                PrismDesktopTheme(settings = settings) {
                    CompositionLocalProvider(LocalDedup provides controller) {
                        PlaylistScreen("PL1", "Made-up mix", source, onPlaySongs = { _, _ -> }, onNavigate = {})
                    }
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag("collectionSortButton").performClick()
            rule.onNodeWithTag("collection_dedup_toggle").performClick()
            rule.waitForIdle()
            assertEquals(listOf(DedupScope.PLAYLISTS to true), controller.overrideCalls)
            rule.onNodeWithTag("collectionSortButton").performClick()
            rule.onNodeWithTag("collection_dedup_inherit").performClick()
            rule.waitForIdle()
            assertEquals(listOf(DedupScope.PLAYLISTS to true, DedupScope.PLAYLISTS to null), controller.overrideCalls)
        }
    }

    @Test
    fun selectionBarHidesUnsupportedAndWiresGenericActions() {
        // The SelectionBar composable itself works standalone too (used by Smart/Tag/Library surfaces).
        val s1 = testSong("s1", "One")
        val s2 = testSong("s2", "Two")
        val selection = SongSelection()
        val copied = ArrayList<String>()
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings()) {
                SelectionBar(
                    selection = selection,
                    onCopy = { list -> copied += list.map { it.id }.joinToString(",") },
                    youtubeLinks = true,
                )
            }
        }
        rule.waitForIdle()
        assertEquals(0, count("selection_bar"))
        rule.runOnIdle { selection.start(s1, SelectScope().apply { songs = listOf(s1, s2) }) }
        rule.waitForIdle()
        rule.onNodeWithTag("selection_bar").assertExists()
        rule.onNodeWithTag("selection_copy").performClick()
        rule.waitForIdle()
        assertEquals(listOf("s1"), copied)
        // Only the wired action appears: no play next/queue/playlist/tag/like/download/remove.
        assertEquals(0, count("selection_play_next"))
        assertEquals(0, count("selection_add_queue"))
        assertEquals(0, count("selection_like"))
        assertEquals(0, count("selection_download"))
    }

    @Test
    fun downloadedCollectionsCardsNavigateAndPlayAndHideWhenEmpty() {
        Strings.withLanguage("en") {
            val nat = "Nobody Real"
            val s1 = Song("d1", "One", listOf(com.prism.music.data.model.ArtistRef(nat)), album = AlbumRef("Made-up Album", "alb1"), durationSec = 100)
            val s2 = Song("d2", "Two", listOf(com.prism.music.data.model.ArtistRef(nat)), album = AlbumRef("Made-up Album", "alb1"), durationSec = 100)
            val data = tmp.newFolder("dlcoll")
            val folder = File(data, "downloads").apply { mkdirs() }
            val index = DownloadIndex(File(data, "downloads.json"))
            listOf(s1, s2).forEach { song ->
                val file = File(folder, "${song.id}.webm").apply { writeBytes(ByteArray(100)) }
                index.put(DownloadEntry(song.id, song, DownloadState.DONE, file = file.path, length = 100, bytes = 100))
            }
            val downloads = DesktopDownloads(
                data,
                FileFetcher(OkHttpClient(), SongSource { _, _ -> error("no network") }, retryPausesMs = listOf(10)),
                scope,
                known = { id -> listOf(s1, s2).firstOrNull { it.id == id } },
            ).also { opened += it }
            downloads.holdOffline(true)
            val net = DesktopNetwork(scope, probe = { false }, initialOffline = true)
            val offline = Offline(downloads, net, OfflineCovers(File(data, "covers"), OkHttpClient()), dataDir = data).also { opened += it }
            offline.pages.savePage("PLkept", playlistPage("PLkept", "Kept list", listOf(s1, s2)))
            var navigated: Route? = null
            val played = ArrayList<List<String>>()
            var query by mutableStateOf("")
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    CompositionLocalProvider(LocalOffline provides offline) {
                        DownloadedCollections(
                            visible = if (query.isBlank()) listOf(s1, s2) else emptyList(),
                            query = query,
                            filtered = query.isNotBlank(),
                            onNavigate = { navigated = it },
                            onPlay = { list -> played += list.map { it.id } },
                        )
                    }
                }
            }
            rule.waitUntil(5_000) { count("downloads_collections") > 0 }
            rule.waitUntil(5_000) { count("downloads_collections_albums_header") > 0 && count("downloads_collections_playlists_header") > 0 }
            rule.onNodeWithTag("downloads_collections_albums_header").assertExists()
            rule.onNodeWithTag("downloads_collections_playlists_header").assertExists()
            rule.onNodeWithTag("downloads_collection_album_alb1").assertExists()
            rule.onNodeWithTag("downloads_collection_playlist_PLkept").assertExists()

            rule.onNodeWithTag("downloads_collection_album_alb1").performClick()
            rule.waitForIdle()
            assertEquals(Route.Album("alb1", "Made-up Album"), navigated)
            rule.onNodeWithTag("downloads_collection_playlist_PLkept").performClick()
            rule.waitForIdle()
            assertEquals(Route.PlaylistPage("PLkept", "Kept list"), navigated)

            // Card Play actions menu plays the album's songs.
            rule.onNodeWithTag("downloads_collection_album_menu_alb1").performClick()
            rule.onNodeWithTag("collection_menu_play").performClick()
            rule.waitForIdle()
            assertEquals(listOf(listOf("d1", "d2")), played)

            // A query that matches nothing hides the whole section.
            rule.runOnIdle { query = "zzz-no-match" }
            rule.waitForIdle()
            assertEquals(0, count("downloads_collections"))
        }
    }

    @Test
    fun smartPlaylistPlainRearrangesPersistsAndUndoes() {
        Strings.withLanguage("en") {
            val s1 = testSong("s1", "One")
            val s2 = testSong("s2", "Two")
            val own = OwnLibrary.none(tmp.newFolder("own"))
            own.playlists.syncLists(mapOf("prism:test" to com.prism.music.data.PrismList("prism:test", "Prism list", createdAt = 1, updatedAt = 2)))
            own.playlists.syncSongs(mapOf("prism:test" to listOf(s1, s2)))
            rule.setContent {
                PrismDesktopTheme(settings = AppSettings()) {
                    SmartPlaylistScreen(
                        listId = "prism:test",
                        initialTitle = "Prism list",
                        own = own,
                        currentSongId = null,
                        songActions = SongActions(enabled = true, signedIn = true),
                        onPlaySongs = { _, _ -> },
                        onNavigate = {},
                        onBack = {},
                        prefs = InMemoryCollectionPrefs(),
                    )
                }
            }
            rule.waitUntil(5_000) { count("smart_song_s1") > 0 }
            rule.onNodeWithTag("smart_menu").performClick()
            rule.onNodeWithTag("collection_menu_rearrange").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("rearrange_bar").assertExists()
            rule.onNodeWithTag("rearrange_down_s1").performClick()
            rule.waitForIdle()
            assertEquals(listOf("s2", "s1"), own.playlists.list("prism:test")?.songs?.map { it.id })
            rule.onNodeWithTag("rearrange_undo").performClick()
            rule.waitForIdle()
            assertEquals(listOf("s1", "s2"), own.playlists.list("prism:test")?.songs?.map { it.id })
            rule.onNodeWithTag("rearrange_done").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("rearrange_bar").assertDoesNotExist()
        }
    }
}
