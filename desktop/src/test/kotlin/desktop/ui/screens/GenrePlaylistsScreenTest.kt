package desktop.ui.screens

import android.content.MemoryPrefs
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.foryou.Mix
import com.prism.music.data.meta.Genres
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.foryou.CustomGenreLogic
import desktop.foryou.CustomGenrePlaylist
import desktop.foryou.CustomGenrePlaylists
import desktop.foryou.GenreCatalog
import desktop.foryou.GenreCatalogLogic
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The desktop Genre playlists page: pure labels/titles, the list with mix state, and the editor flow. */
class GenrePlaylistsScreenTest {
    @get:Rule val rule = createComposeRule()

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitForTag(tag: String) = rule.waitUntil(5_000) { exists(tag) }

    // ------------------------------------------------------------------ Pure helpers

    @Test fun balanceLabelsFollowFreshShareThresholds() {
        assertEquals(R.string.genre_playlists_balance_library, genreBalanceLabelRes(0.0))
        assertEquals(R.string.genre_playlists_balance_library, genreBalanceLabelRes(0.05))
        assertEquals(R.string.genre_playlists_balance_balanced, genreBalanceLabelRes(0.5))
        assertEquals(R.string.genre_playlists_balance_balanced, genreBalanceLabelRes(0.69))
        assertEquals(R.string.genre_playlists_balance_discovery, genreBalanceLabelRes(0.7))
        assertEquals(R.string.genre_playlists_balance_discovery, genreBalanceLabelRes(0.85))
    }

    @Test fun automaticTitlesUseGenreNamesAndCustomNamesWin() {
        Strings.withLanguage("en") {
            val single = CustomGenrePlaylist(genres = listOf("Jazz"))
            val two = CustomGenrePlaylist(genres = listOf("Jazz", "Rock"))
            val three = CustomGenrePlaylist(genres = listOf("Jazz", "Rock", "Pop"))
            val named = CustomGenrePlaylist(genres = listOf("Jazz"), title = "  Late Night  ")
            assertEquals(tr(R.string.genre_mix_default, Genres.shown("Jazz")), genrePlaylistTitle(single))
            assertEquals("Jazz & Rock", genrePlaylistTitle(two))
            assertEquals("Jazz, Rock +1", genrePlaylistTitle(three))
            assertEquals("Late Night", genrePlaylistTitle(named))
        }
    }

    // ------------------------------------------------------------------ List + editor

    @Test fun createEditAndDeleteInTheEditor() {
        Strings.withLanguage("en") {
            val store = CustomGenrePlaylists(MemoryPrefs())
            rule.setContent { PrismDesktopTheme { GenrePlaylistsScreen(prefs = store) } }
            rule.waitForIdle()

            rule.onNodeWithTag(GenrePlaylistsTags.SCREEN).assertIsDisplayed()
            waitForTag(GenrePlaylistsTags.EMPTY)
            assertFalse("no rows yet", exists(GenrePlaylistsTags.row("anything")))

            rule.onNodeWithTag(GenrePlaylistsTags.EMPTY_ADD).performClick()
            waitForTag(GenrePlaylistsTags.EDITOR)

            rule.onNodeWithTag(GenrePlaylistsTags.EDITOR_NAME).performTextInput("Late Night")
            rule.onNodeWithTag(GenrePlaylistsTags.EDITOR_QUERY).performTextInput("Chillwave Test")
            waitForTag(GenrePlaylistsTags.ADD_CUSTOM)
            rule.onNodeWithTag(GenrePlaylistsTags.ADD_CUSTOM).performClick()
            waitForTag(GenrePlaylistsTags.selectedGenre("Chillwave Test"))

            rule.onNodeWithTag(GenrePlaylistsTags.BALANCE_LIBRARY).performScrollTo().performClick()
            rule.onNodeWithTag(GenrePlaylistsTags.color(2)).performSemanticsAction(SemanticsActions.OnClick)
            rule.onNodeWithTag(GenrePlaylistsTags.EDITOR_DONE).performSemanticsAction(SemanticsActions.OnClick)

            rule.waitUntil(5_000) { store.playlists.value.size == 1 }
            rule.waitForIdle()
            val saved = store.playlists.value.single()
            assertEquals("Late Night", saved.title)
            assertEquals(listOf("Chillwave Test"), saved.genres)
            assertEquals(0.0, saved.freshShare, 0.0001)
            assertEquals(CustomGenreLogic.PALETTE[2], saved.color)
            assertTrue(exists(GenrePlaylistsTags.row(saved.id)))
            assertFalse("the empty panel is gone", exists(GenrePlaylistsTags.EMPTY))

            // The editor's Delete removes the playlist too.
            rule.onNodeWithTag(GenrePlaylistsTags.edit(saved.id)).performClick()
            waitForTag(GenrePlaylistsTags.EDITOR)
            rule.onNodeWithTag(GenrePlaylistsTags.EDITOR_DELETE).performClick()
            rule.waitUntil(5_000) { store.playlists.value.isEmpty() }
            rule.waitForIdle()
            assertTrue(exists(GenrePlaylistsTags.EMPTY))
        }
    }

    @Test fun rowsShowMixStateRefreshDeleteAndOpenCallbacks() {
        Strings.withLanguage("en") {
            val jazz = CustomGenrePlaylist(id = "g1", genres = listOf("Jazz"), title = "Night Jazz", freshShare = 0.5)
            val rock = CustomGenrePlaylist(id = "g2", genres = listOf("Rock"), title = "Loud", freshShare = 0.85)
            val song = Song("s1", "Song", listOf(ArtistRef("A", "ar1")), durationSec = 200)
            val mix = Mix(jazz.mixId, "Night Jazz", "", listOf("A"), 0xFF000000.toInt(), 0L, listOf(song))
            var refreshed: String? = null
            var deleted: String? = null
            var opened: Mix? = null
            var backs = 0

            rule.setContent {
                PrismDesktopTheme {
                    GenrePlaylistsScreenContent(
                        playlists = listOf(jazz, rock),
                        mixes = listOf(mix),
                        building = setOf("g2"),
                        catalog = GenreCatalog.State(GenreCatalogLogic.BUILTIN_GENRES, fromMusicBrainz = false),
                        onSave = {},
                        onRefresh = { refreshed = it.id },
                        onDelete = { deleted = it.id },
                        onReloadCatalog = {},
                        onOpenMix = { opened = it },
                        onBack = { backs++ },
                    )
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag(GenrePlaylistsTags.row("g1")).assertIsDisplayed()
            rule.onNodeWithTag(GenrePlaylistsTags.row("g2")).assertIsDisplayed()
            assertTrue("the building row shows its spinner", exists(GenrePlaylistsTags.building("g2")))
            assertFalse("the ready row has no spinner", exists(GenrePlaylistsTags.building("g1")))
            rule.onNodeWithTag(GenrePlaylistsTags.cover("g1"), useUnmergedTree = true).assertIsDisplayed()

            rule.onNodeWithTag(GenrePlaylistsTags.row("g1")).performClick()
            assertEquals(mix, opened)

            rule.onNodeWithTag(GenrePlaylistsTags.refresh("g1")).performClick()
            rule.waitForIdle()
            assertEquals("g1", refreshed)

            rule.onNodeWithTag(GenrePlaylistsTags.delete("g2")).performClick()
            rule.waitForIdle()
            assertEquals("g2", deleted)

            rule.onNodeWithTag(GenrePlaylistsTags.BACK).performClick()
            assertEquals(1, backs)
        }
    }

    @Test fun editorShowsCatalogLoadingErrorAndSourceLabels() {
        Strings.withLanguage("en") {
            val catalog = mutableStateOf(
                GenreCatalog.State(
                    genres = listOf("Jazz", "Rock"),
                    fromMusicBrainz = false,
                    loading = true,
                    failed = false,
                ),
            )
            var reloads = 0
            rule.setContent {
                PrismDesktopTheme {
                    GenrePlaylistsScreenContent(
                        playlists = emptyList(),
                        mixes = emptyList(),
                        building = emptySet(),
                        catalog = catalog.value,
                        onSave = {},
                        onRefresh = {},
                        onDelete = {},
                        onReloadCatalog = { reloads++ },
                        onOpenMix = {},
                    )
                }
            }
            rule.waitForIdle()
            rule.onNodeWithTag(GenrePlaylistsTags.ADD).performClick()
            waitForTag(GenrePlaylistsTags.EDITOR)
            assertTrue(exists(GenrePlaylistsTags.CATALOG_LOADING))
            rule.onNodeWithTag(GenrePlaylistsTags.CATALOG_SOURCE)
                .assertTextEquals(tr(R.string.genre_playlists_catalog_loading))

            catalog.value = GenreCatalog.State(
                genres = listOf("Jazz", "Rock"),
                fromMusicBrainz = false,
                loading = false,
                failed = true,
            )
            rule.waitForIdle()
            assertFalse(exists(GenrePlaylistsTags.CATALOG_LOADING))
            rule.onNodeWithTag(GenrePlaylistsTags.CATALOG_SOURCE)
                .assertTextEquals(tr(R.string.genre_playlists_catalog_builtin, 2))
            rule.onNodeWithTag(GenrePlaylistsTags.CATALOG_ERROR).assertIsDisplayed()
            rule.onNodeWithTag(GenrePlaylistsTags.CATALOG_RETRY).performClick()
            assertEquals(1, reloads)

            catalog.value = GenreCatalog.State(
                genres = listOf("Jazz", "Rock", "Shoegaze"),
                fromMusicBrainz = true,
                loading = false,
                failed = false,
            )
            rule.waitForIdle()
            assertFalse(exists(GenrePlaylistsTags.CATALOG_ERROR))
            rule.onNodeWithTag(GenrePlaylistsTags.CATALOG_SOURCE)
                .assertTextEquals(tr(R.string.genre_playlists_catalog_mb, 3))
        }
    }
}
