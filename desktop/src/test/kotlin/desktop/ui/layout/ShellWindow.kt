package desktop.ui.layout

import android.content.FilePrefs
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.prism.music.data.blend.CodeArtist
import com.prism.music.data.blend.CodeSong
import com.prism.music.data.looks.LookStore
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.tr
import com.prism.music.R
import desktop.blend.DesktopBlends
import desktop.blend.InMemoryBlendStorage
import desktop.test.TestSettings
import desktop.ui.PrismDesktopShell
import desktop.ui.debug.FakePlayer
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsScreen
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.Route
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.tour.DesktopTourStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/** The window's content as Prism shows it: the app window's size less its own title bar (36 dp). */
internal const val TITLE_BAR = 36

internal fun blends() = DesktopBlends(
    storage = InMemoryBlendStorage(),
    prefs = FilePrefs(File(TestSettings.newDir(), "blend.json")),
    defaultDisplayName = { "Alex" },
    tasteLoader = {
        DesktopBlends.TasteSnapshot(
            artists = listOf(CodeArtist("UCartist00000000000001", "Made-up Band", 90)),
            songs = listOf(CodeSong("madeUpSong1", "Made-up Song", "Made-up Band", "UCartist00000000000001", 95)),
            genres = mapOf("Indie" to 100),
        )
    },
)

private val dark = AppSettings().copy(themeMode = ThemeMode.DARK, reduceMotion = true)

internal fun shellWindow(width: Int, height: Int, route: Route = Route.Home, tour: DesktopTourStore? = null): Drawn {
    val blends = blends()
    val player = FakePlayer.withDemoQueue().apply { setVolume(0f) }
    val repo = TestSettings.fresh()
    val looks = LookStore(android.content.FilePrefsContext(TestSettings.newDir()), repo, CoroutineScope(SupervisorJob() + Dispatchers.Default))
    val navigator = DesktopNavigator(route)
    return Drawn(width, height - TITLE_BAR) {
        PrismDesktopTheme(settings = dark, systemDark = true) {
            PrismDesktopShell(
                player = player, searchSource = SearchSource { SearchSections() }, navigator = navigator, darkTheme = true,
                blends = blends, tourStore = tour,
                settingsContent = { _, _ ->
                    val s by repo.flow.collectAsState()
                    PrismDesktopTheme(settings = s.copy(themeMode = ThemeMode.DARK), systemDark = true) { SettingsScreen(repo, SettingsPage.LOOKS, {}, looks) }
                },
            )
        }
    }
}
