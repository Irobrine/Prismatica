package desktop.ui.player

import android.content.FilePrefsContext
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.prism.music.Strings
import com.prism.music.data.MoreFrom
import com.prism.music.data.SongMetadata
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.MenuAction
import com.prism.music.data.prefs.PlayerButton
import com.prism.music.data.prefs.ThemeMode
import desktop.player.NerdStats
import desktop.player.PlayerState
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.state.FullPlayerTab
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The full player's ⋯ menu extras: hooks, labels/values/active, More from…, related playlists, Not for me, metadata, stats. */
@OptIn(ExperimentalTestApi::class)
class PlayerExtrasUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val songA = PlayerTestKit.songA.copy(
        album = AlbumRef("Made-up Album", "MPREb_album"), artists = listOf(ArtistRef("One Made-up", "UC1")),
    )
    private val songB = PlayerTestKit.songB

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun state(musicSpeed: Float = 1f, musicPitch: Int = 0, format: String? = null) = PlayerState(
        queue = listOf(songA, songB), index = 0, playing = false, positionMs = 0, durationMs = 200_000L,
        musicSpeed = musicSpeed, musicPitch = musicPitch, format = format,
    )

    private fun show(
        s: AppSettings = AppSettings().copy(themeMode = ThemeMode.DARK),
        st: PlayerState = state(),
        extras: PlayerExtras? = null,
        onMessage: (String) -> Unit = {},
        onNext: () -> Unit = {},
        onDjMode: ((Boolean) -> Unit)? = null,
        outputDevice: (() -> String?)? = null,
    ) {
        rule.setContent {
            CompositionLocalProvider(LocalDesktopImageLoader provides PlayerTestKit.imageLoader()) {
                PrismDesktopTheme(settings = s, systemDark = true) {
                    FullPlayerView(
                        state = st, liked = false, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {},
                        onToggleLike = {}, onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = onNext,
                        onSeek = {}, onSkipTo = {}, onRemoveAt = {}, onMove = { _, _ -> },
                        onAddToPlaylist = {}, onDjMode = onDjMode, outputDevice = outputDevice, onMessage = onMessage,
                        playerExtras = extras,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun openMenu() {
        rule.onNodeWithTag("full_player_menu", useUnmergedTree = true).performClick()
        rule.waitForIdle()
    }

    @Test
    fun hooksAreRegisteredWithLabelsValuesActiveAndCallbacks() {
        Strings.withLanguage("en") {
            val log = mutableListOf<String>()
            var dj: Boolean? = null
            val hooks = PlayerMenuHooks(
                tags = { log += "tags" },
                lyricsSource = { log += "source" },
                lyricsTiming = { log += "timing" },
                translate = { log += "translate" },
                romanize = { log += "romanize" },
                enhance = { log += "enhance" },
                lyricsAgain = { log += "again" },
                lyricsIntoFile = { log += "intoFile" },
                lyricsOnVideos = { log += "onVideos" },
                vocabMining = { log += "vocab" },
                soundProfile = { log += "profile" },
                videoDownload = { log += "videoDownload" },
                entries = mapOf(MenuAction.TAGS to PlayerMenuEntry({ log += "tagged" }, label = "Tagged", value = "2 tags", active = true)),
            )
            val extras = PlayerExtras(
                hooks = hooks,
                speed = PlayerSpeedActions({}, {}, {}),
                onEqualizer = { log += "eq" },
                onListenTogether = { log += "together" },
                listenTogetherOn = { true },
                onVideoMode = { log += "video $it" },
                videoMode = false, videoAvailable = true,
            )
            val s = AppSettings().copy(themeMode = ThemeMode.DARK, showVideoSwitch = true).let {
                it.copy(player = it.player.copy(buttons = listOf(PlayerButton.DJ, PlayerButton.EQUALIZER, PlayerButton.LYRICS, PlayerButton.QUEUE)))
            }
            show(s = s, st = state(musicSpeed = 1.25f, musicPitch = 4), extras = extras, onDjMode = { dj = it })
            openMenu()
            listOf(
                "player_menu_tags", "player_menu_lyrics_source", "player_menu_lyrics_timing", "player_menu_translate",
                "player_menu_romanize", "player_menu_enhance", "player_menu_lyrics_again", "player_menu_lyrics_into_file",
                "player_menu_lyrics_on_videos", "player_menu_vocab_mining", "player_menu_sound_profile",
                "player_menu_video_download", "player_menu_dj", "player_menu_equalizer", "player_menu_listen_together",
                "player_menu_video_switch", "player_menu_speed_pitch",
            ).forEach { assertTrue("missing $it", exists(it)) }
            rule.onNodeWithTag("player_menu_tags_value", useUnmergedTree = true).assertTextContains("2 tags")
            rule.onNodeWithTag("player_menu_tags").assertIsSelected()
            rule.onNodeWithTag("player_menu_tags").assertTextContains("Tagged")
            rule.onNodeWithTag("player_menu_speed_pitch_value", useUnmergedTree = true).assertTextContains("1.25× · +4")
            rule.onNodeWithTag("player_menu_listen_together_value", useUnmergedTree = true).assertTextEquals("On")
            rule.onNodeWithTag("player_menu_tags").performClick()
            rule.waitForIdle()
            assertEquals(listOf("tagged"), log)

            openMenu()
            rule.onNodeWithTag("player_menu_equalizer").performScrollTo().performClick()
            rule.waitForIdle()
            openMenu()
            rule.onNodeWithTag("player_menu_listen_together").performScrollTo().performClick()
            rule.waitForIdle()
            openMenu()
            rule.onNodeWithTag("player_menu_dj").performScrollTo().performClick()
            rule.waitForIdle()
            openMenu()
            rule.onNodeWithTag("player_menu_video_switch").performScrollTo().performClick()
            rule.waitForIdle()
            assertEquals(listOf("tagged", "eq", "together", "video true"), log)
            assertEquals(true, dj)
        }
    }

    @Test
    fun moreFromSecondaryOpensCountDialogAndTheRowPlaysNext() {
        Strings.withLanguage("en") {
            val added = mutableListOf<List<Song>>()
            val counts = mutableListOf<Int>()
            var message: String? = null
            val service = DesktopMoreFrom(
                online = { _, from -> if (from == MoreFrom.ARTIST) listOf(songB) else emptyList() },
                device = { emptyList() }, isOnline = { true },
            )
            val extras = PlayerExtras(
                moreFrom = service, moreFromCount = 2, onMoreFromCountChange = { counts += it },
                playNext = { added += it },
            )
            show(extras = extras, onMessage = { message = it })
            openMenu()
            rule.onNodeWithTag("player_menu_more_from_artist_value", useUnmergedTree = true).assertTextEquals(songCount(2))
            rule.onNodeWithTag("player_menu_more_from_artist_secondary", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertTrue("count dialog open", exists(MoreFromCountTags.DIALOG))
            rule.onNodeWithTag(MoreFromCountTags.PLUS).performClick()
            rule.waitForIdle()
            assertEquals(listOf(3), counts)
            rule.onNodeWithTag(MoreFromCountTags.COUNT).assertTextEquals("3")
            rule.onNodeWithTag(MoreFromCountTags.DONE).performClick()
            rule.waitForIdle()
            assertFalse(exists(MoreFromCountTags.DIALOG))

            openMenu()
            rule.onNodeWithTag("player_menu_more_from_artist").performClick()
            rule.waitUntil(5_000) { added.isNotEmpty() }
            assertEquals(listOf(listOf(songB)), added)
            assertTrue("message: $message", message?.contains("added to Up next") == true)
        }
    }

    @Test
    fun relatedPlaylistsDialogListsAndOpensAPlaylist() {
        Strings.withLanguage("en") {
            val playlist = PlaylistItem("VLpl1", "Made-up mix", "12 songs", null)
            val opened = mutableListOf<PlaylistItem>()
            val extras = PlayerExtras(relatedPlaylists = { listOf(playlist) }, onOpenPlaylist = { opened += it })
            show(extras = extras)
            openMenu()
            rule.onNodeWithTag("player_menu_playlists_with_song").performClick()
            rule.waitForIdle()
            rule.waitUntil(5_000) { exists(RelatedPlaylistsTags.row("VLpl1")) }
            assertTrue(exists(RelatedPlaylistsTags.DIALOG))
            rule.onNodeWithTag(RelatedPlaylistsTags.row("VLpl1"), useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertEquals(listOf(playlist), opened)
            assertFalse("dialog closes after opening", exists(RelatedPlaylistsTags.DIALOG))
        }
    }

    @Test
    fun metadataEditorSavesResetsAndShowsActive() {
        Strings.withLanguage("en") {
            val metadata = SongMetadata(FilePrefsContext.shared(tmp.newFolder("prefs")))
            val messages = mutableListOf<String>()
            var genresAsked = false
            val extras = PlayerExtras(
                metadata = metadata,
                genres = { _, onBatch -> genresAsked = true; onBatch(mapOf(songA.id to "Dream pop")) },
            )
            show(extras = extras, onMessage = { messages += it })
            openMenu()
            rule.onNodeWithTag("player_menu_edit_metadata").performClick()
            rule.waitForIdle()
            assertTrue(exists(MetadataEditorTags.DIALOG))
            rule.waitUntil(5_000) { genresAsked }
            rule.waitUntil(5_000) {
                runCatching { rule.onNodeWithTag(MetadataEditorTags.GENRE).assertTextContains("Dream pop") }.isSuccess
            }
            rule.waitForIdle()
            rule.onNodeWithTag(MetadataEditorTags.TITLE).performTextReplacement("Retitled Song")
            rule.waitForIdle()
            rule.onNodeWithTag(MetadataEditorTags.SAVE).performClick()
            rule.waitForIdle()
            assertEquals("Retitled Song", metadata.of(songA.id)?.title)
            assertTrue(messages.contains("Metadata saved"))
            assertFalse(exists(MetadataEditorTags.DIALOG))

            openMenu()
            rule.onNodeWithTag("player_menu_edit_metadata").assertIsSelected()
            rule.onNodeWithTag("player_menu_edit_metadata").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(MetadataEditorTags.RESET).performClick()
            rule.waitForIdle()
            assertNull(metadata.of(songA.id))
            assertTrue(messages.contains("Metadata reset"))
        }
    }

    @Test
    fun notForMeUsesTheHookAndGoesToTheNextSongOnlyWhenMarked() {
        Strings.withLanguage("en") {
            val disliked = mutableSetOf<String>()
            val messages = mutableListOf<String>()
            var nextCalls = 0
            val hook = NotForMeHook(
                isDisliked = { it.id in disliked },
                setDisliked = { s, d -> if (d) disliked += s.id else disliked -= s.id },
            )
            show(extras = PlayerExtras(notForMe = hook), onMessage = { messages += it }, onNext = { nextCalls++ })
            openMenu()
            rule.onNodeWithTag("player_menu_not_for_me").performClick()
            rule.waitForIdle()
            assertTrue(songA.id in disliked)
            assertEquals(1, nextCalls)
            assertTrue(messages.any { it.contains("steer clear") })
            openMenu()
            rule.onNodeWithTag("player_menu_not_for_me").assertIsSelected()
            rule.onNodeWithTag("player_menu_not_for_me").performClick()
            rule.waitForIdle()
            assertFalse(songA.id in disliked)
            assertEquals("unmarking doesn't skip", 1, nextCalls)
        }
    }

    @Test
    fun nerdStatsOpensFromQualityAndMenuAndShowsRowsAndEmptyState() {
        Strings.withLanguage("en") {
            val stats = NerdStats(
                videoId = songA.id, source = "Streaming", codec = "opus", streamBitrateKbps = 160,
                sampleRate = 44100, channels = 2, loudnessDb = -8.0, loudnessMeasured = true,
                normalizationGainDb = -6.0f, outputDevice = "Speakers", spatializer = "Prism Spatial · 50%",
                effects = "EQ", bufferMs = 5_000, bandwidthKbps = 128, underruns = 0,
            )
            val extras = PlayerExtras(
                nerdStats = { stats },
                sleepScore = { if (it == songA.id) 73 else null },
                speed = PlayerSpeedActions({}, {}, {}),
            )
            show(st = state(format = "itag 251 opus 160 kbps 48 kHz"), extras = extras, outputDevice = { "Test output" })
            rule.onNodeWithTag("full_player_quality", useUnmergedTree = true).performClick()
            rule.waitForIdle()
            assertTrue(exists(NerdStatsTags.DIALOG))
            rule.waitUntil(5_000) {
                rule.onAllNodesWithText("73 out of 100", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            listOf(
                NerdStatsTags.CODEC, NerdStatsTags.BITRATE, NerdStatsTags.SAMPLE_RATE, NerdStatsTags.SOURCE,
                NerdStatsTags.LOUDNESS, NerdStatsTags.GAIN, NerdStatsTags.SLEEP, NerdStatsTags.DEVICE,
            ).forEach { assertTrue("missing stat $it", exists(it)) }
            rule.onNodeWithTag(NerdStatsTags.CODEC).assertTextContains("Opus")
            rule.onNodeWithTag(NerdStatsTags.SAMPLE_RATE).assertTextContains("44.1 kHz")
            assertFalse(exists(NerdStatsTags.EMPTY))
        }
    }

    @Test
    fun nerdStatsEmptyStateAndStatsMenuAction() {
        Strings.withLanguage("en") {
            val extras = PlayerExtras(nerdStats = { NerdStats() })
            show(extras = extras)
            openMenu()
            rule.onNodeWithTag("player_menu_stats").performClick()
            rule.waitForIdle()
            assertTrue(exists(NerdStatsTags.DIALOG))
            assertTrue("empty state when nothing played", exists(NerdStatsTags.EMPTY))
            assertFalse(exists(NerdStatsTags.CODEC))
        }
    }
}
