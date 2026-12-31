package desktop.ui.homelib

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.QuickPicksSource
import com.prism.music.data.prefs.SoundProofPrefs
import com.prism.music.data.soundproof.LocalOverride
import desktop.soundproof.SoundProofRepository
import desktop.ui.components.LocalSoundProofPrefs
import desktop.ui.components.LocalSoundProofRepository
import desktop.ui.screens.HomeScreen
import desktop.ui.theme.PrismDesktopTheme
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Home's Quick picks leave out "Not for me" songs and SoundProof-blocked artists (both pick sources). */
class HomeQuickPicksFilterUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private fun song(n: Int, artist: String = "Made-up Band", artistId: String = "UCband"): Song =
        HomeLibKit.song(n, artist = artist, artistId = artistId)

    private fun repo(prefs: SoundProofPrefs): SoundProofRepository {
        val dir = File(tmp.root, "soundproof").also { it.mkdirs() }
        return SoundProofRepository(OkHttpClient(), dir, settings = { prefs }, online = { false })
    }

    private fun exists(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).assertExists()
    private fun gone(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).assertDoesNotExist()

    @Test
    fun quickPicksHideDislikedSongsAndSoundProofBlockedArtistsForBothSources() {
        val prefs = SoundProofPrefs(enabled = true, blockQuickPicks = true, showBadge = true)
        val repo = repo(prefs)
        repo.setOverride("Blocked Band", LocalOverride.BLACKLIST)
        val picks = listOf(
            song(1),
            song(2),
            song(3, artist = "Blocked Band", artistId = "UCblocked"),
            song(4),
        )
        val shelf = Shelf("Quick picks", items = picks.map(::SongItem))
        var settings by mutableStateOf(AppSettings())
        rule.setContent {
            PrismDesktopTheme(settings = settings, systemDark = false) {
                CompositionLocalProvider(
                    LocalSoundProofRepository provides repo,
                    LocalSoundProofPrefs provides prefs,
                ) {
                    HomeScreen(
                        musicSource = FakeSource(shelves = listOf(shelf)),
                        onPlaySongs = { _, _ -> },
                        onNavigate = {},
                        listening = FakeListening(),
                        dislikedIds = setOf("s2"),
                    )
                }
            }
        }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("home_pick_s1").fetchSemanticsNodes().isNotEmpty() }
        exists("home_quick_picks")
        exists("home_pick_s1"); exists("home_pick_s4")
        gone("home_pick_s2"); gone("home_pick_s3")

        settings = settings.copy(behavior = settings.behavior.copy(quickPicksSource = QuickPicksSource.YOUTUBE))
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("home_quick_picks_youtube").fetchSemanticsNodes().isNotEmpty() }
        exists("home_pick_s1"); exists("home_pick_s4")
        gone("home_pick_s2"); gone("home_pick_s3")
    }

    @Test
    fun quickPicksRecomposeWhenSoundProofStatusOrOverridesChange() {
        val prefs = SoundProofPrefs(enabled = true, blockQuickPicks = true, showBadge = true)
        val repo = repo(prefs)
        val picks = listOf(song(1), song(3, artist = "Blocked Band", artistId = "UCblocked"))
        val shelf = Shelf("Quick picks", items = picks.map(::SongItem))
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings(), systemDark = false) {
                CompositionLocalProvider(
                    LocalSoundProofRepository provides repo,
                    LocalSoundProofPrefs provides prefs,
                ) {
                    HomeScreen(
                        musicSource = FakeSource(shelves = listOf(shelf)),
                        onPlaySongs = { _, _ -> },
                        onNavigate = {},
                        listening = FakeListening(),
                    )
                }
            }
        }
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("home_pick_s3").fetchSemanticsNodes().isNotEmpty() }
        exists("home_pick_s1"); exists("home_pick_s3")

        repo.setOverride("Blocked Band", LocalOverride.BLACKLIST)
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("home_pick_s3").fetchSemanticsNodes().isEmpty() }
        exists("home_pick_s1")
    }
}
