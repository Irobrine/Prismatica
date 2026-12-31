package desktop.ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SoundProofPrefs
import desktop.soundproof.SoundProofRepository
import desktop.ui.theme.PrismDesktopTheme
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The song menu's "Not for me" and SoundProof vote actions, wired only when their stores are on. */
class SongMenuParityTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val song = Song(id = "s1", title = "Made-up song", artists = listOf(ArtistRef("Lumen Bay", "UC1")), durationSec = 200)

    private fun show(
        target: Song = song,
        actions: SongActions = SongActions(enabled = true),
        prefs: SoundProofPrefs? = null,
        repo: SoundProofRepository? = null,
    ) {
        rule.setContent {
            CompositionLocalProvider(
                LocalSoundProofRepository provides repo,
                LocalSoundProofPrefs provides prefs,
            ) {
                PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                    SongMenuButton(target, actions, expanded = true, onExpandedChange = {})
                }
            }
        }
        rule.waitForIdle()
    }

    private fun enabledRepo(prefs: SoundProofPrefs): SoundProofRepository {
        val dir = File(tmp.root, "soundproof").also { it.mkdirs() }
        return SoundProofRepository(OkHttpClient(), dir, settings = { prefs }, online = { false })
    }

    @Test
    fun notForMeCallsTheDislikeToggleAndClosesTheMenu() {
        val toggled = mutableListOf<Song>()
        val expanded = mutableListOf<Boolean>()
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                SongMenuButton(
                    song,
                    SongActions(enabled = true, dislikedIds = setOf("s1"), onToggleDislike = { toggled += it }),
                    expanded = true,
                    onExpandedChange = { expanded += it },
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("song_menu_not_for_me").assertIsDisplayed().performClick()
        assertEquals(listOf(song), toggled)
        assertTrue("menu closed before toggling", false in expanded)
    }

    @Test
    fun notForMeIsHiddenForPodcastEpisodes() {
        show(target = song.copy(id = "e1", title = "Episode 1", isEpisode = true), actions = SongActions(enabled = true, onToggleDislike = {}))
        rule.onNodeWithTag("song_menu_not_for_me").assertDoesNotExist()
    }

    @Test
    fun soundProofItemOpensTheVoteSheetOnlyWhenEnabled() {
        val prefs = SoundProofPrefs(enabled = true, showBadge = true)
        show(actions = SongActions(enabled = true), prefs = prefs, repo = enabledRepo(prefs))
        rule.onNodeWithTag("song_menu_soundproof").assertIsDisplayed().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithTag("soundproof_sheet").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag("soundproof_sheet").assertIsDisplayed()
    }

    @Test
    fun soundProofItemIsHiddenWhenSwitchedOffOrMissing() {
        val off = SoundProofPrefs(enabled = false)
        show(actions = SongActions(enabled = true), prefs = off, repo = enabledRepo(off))
        rule.onNodeWithTag("song_menu_soundproof").assertDoesNotExist()
    }

    @Test
    fun soundProofItemIsHiddenWithoutARepository() {
        show(actions = SongActions(enabled = true), prefs = SoundProofPrefs(enabled = true))
        rule.onNodeWithTag("song_menu_soundproof").assertDoesNotExist()
    }
}
