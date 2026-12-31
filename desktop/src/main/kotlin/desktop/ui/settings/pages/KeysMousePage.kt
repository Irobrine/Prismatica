package desktop.ui.settings.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.PipMode
import com.prism.music.data.prefs.PlayerGesture
import com.prism.music.data.prefs.SessionButton
import com.prism.music.tr
import com.prism.music.ui.screens.settings.ChoiceRow
import com.prism.music.ui.screens.settings.PickListRow
import com.prism.music.ui.screens.settings.SliderRow
import com.prism.music.ui.screens.settings.SwitchRow
import desktop.app.ScreensaverRegistration
import desktop.app.TrayClickAction
import desktop.app.TrayClickPrefs
import desktop.app.WindowsRegistration
import desktop.os.JumpList
import desktop.ui.settings.DesktopWords
import desktop.ui.settings.Group
import desktop.ui.settings.OrderRow
import desktop.ui.settings.PageContext
import desktop.ui.settings.PageSpec
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsPageFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Desktop-only shell behaviour stored under `desktop_*` names in the same settings file (the phone ignores them, and
 * phone backups preserve them). Main reads these keys at startup / on change: global hotkeys, Ambient idle, Windows
 * screensaver, Jump List and taskbar progress. Kept out of PageSpec.keys because they aren't phone settings.
 */
object DesktopShellSettings {
    const val HOTKEYS = "desktop_hotkeys"
    const val AMBIENT_IDLE_MINUTES = "desktop_ambient_idle_minutes"
    const val SCREENSAVER = "desktop_screensaver"
    /** The SCRNSAVE.EXE value read before Prism set itself as the screensaver; restored when switched back off. */
    const val SCREENSAVER_PREVIOUS = "desktop_screensaver_previous"
    const val JUMPLIST = "desktop_jumplist"
    const val TASKBAR_PROGRESS = "desktop_taskbar_progress"

    val hotkeys = booleanPreferencesKey(HOTKEYS)
    val ambientIdleMinutes = intPreferencesKey(AMBIENT_IDLE_MINUTES)
    val screensaver = booleanPreferencesKey(SCREENSAVER)
    val screensaverPrevious = stringPreferencesKey(SCREENSAVER_PREVIOUS)
    val jumplist = booleanPreferencesKey(JUMPLIST)
    val taskbarProgress = booleanPreferencesKey(TASKBAR_PROGRESS)

    const val DEFAULT_HOTKEYS = false
    const val DEFAULT_AMBIENT_IDLE_MINUTES = 0
    const val DEFAULT_SCREENSAVER = false
    const val DEFAULT_JUMPLIST = true
    const val DEFAULT_TASKBAR_PROGRESS = true

    val AMBIENT_IDLE_CHOICES = listOf(0, 1, 3, 5, 10, 15, 30)
}

/** One of the gesture menus: its row's [title], the stored [key], what it does [now] and as Prism comes, and its [choices]. */
private class MouseMenu(val title: String, val key: String, val now: PlayerGesture, val default: PlayerGesture, val choices: List<PlayerGesture>, val info: String? = null)

/** The steps a double click on the cover's side may seek, in seconds (the phone's DOUBLE_TAP_STEPS). */
private val DOUBLE_CLICK_STEPS = listOf(3, 5, 10, 15)

/**
 * Settings → Keys & mouse: the phone's Gestures & buttons for a mouse. The cover's tap, double tap and long press are a
 * click, a double-click and a right-click; its swipes are a scroll; the mini player's swipes are scrolls on the player
 * bar. The same stored keys as the phone (a phone backup's gestures come along). The buttons outside Prism are the
 * tray's and the mini player's. Haptics, tab swipes, portrait lock and picture in picture are phone-only.
 */
object KeysMousePage : PageSpec {
    override val keys = listOf(
        "cover_tap", "cover_swipe_left", "cover_swipe_right", "cover_swipe_up", "cover_double_tap", "double_tap_seek_seconds", "cover_long_press",
        "mini_swipe_left", "mini_swipe_right", "mini_swipe_up", "mini_swipe_down",
        "player_gestures_everywhere", "hold_seek_seconds", "row_swipes", "lyrics_cover_plays",
        "pip_mode",
    )

    override fun value(s: AppSettings): String = DesktopWords.COVER_CLICK + ": " + s.gestures.coverTap.label

    @Composable
    override fun Content(ctx: PageContext) {
        val s = ctx.s
        val d = ctx.d
        val prefs = ctx.prefs
        val g = s.gestures
        val dg = d.gestures
        val seconds: (Int) -> String = { "$it s" }
        val holdText: (Int) -> String = { if (it == 0) tr(R.string.off) else seconds(it) }
        val cover = listOf(
            MouseMenu(DesktopWords.COVER_CLICK, "cover_tap", g.coverTap, dg.coverTap, PlayerGesture.choices(), info = tr(R.string.d_override_cover_click_info)),
            MouseMenu(DesktopWords.COVER_DOUBLE_CLICK, "cover_double_tap", g.coverDoubleTap, dg.coverDoubleTap, PlayerGesture.choices(double = true)),
            MouseMenu(DesktopWords.COVER_RIGHT_CLICK, "cover_long_press", g.coverLongPress, dg.coverLongPress, PlayerGesture.choices()),
            MouseMenu(DesktopWords.SIDE_SCROLL_LEFT, "cover_swipe_left", g.coverSwipeLeft, dg.coverSwipeLeft, PlayerGesture.choices()),
            MouseMenu(DesktopWords.SIDE_SCROLL_RIGHT, "cover_swipe_right", g.coverSwipeRight, dg.coverSwipeRight, PlayerGesture.choices()),
            MouseMenu(DesktopWords.SCROLL_ON_COVER, "cover_swipe_up", g.coverSwipeUp, dg.coverSwipeUp, PlayerGesture.choices()),
        )
        val bar = listOf(
            MouseMenu(DesktopWords.BAR_SCROLL_LEFT, "mini_swipe_left", g.miniSwipeLeft, dg.miniSwipeLeft, PlayerGesture.choices(mini = true)),
            MouseMenu(DesktopWords.BAR_SCROLL_RIGHT, "mini_swipe_right", g.miniSwipeRight, dg.miniSwipeRight, PlayerGesture.choices(mini = true)),
            MouseMenu(DesktopWords.BAR_SCROLL_UP, "mini_swipe_up", g.miniSwipeUp, dg.miniSwipeUp, PlayerGesture.choices(mini = true)),
            MouseMenu(DesktopWords.BAR_SCROLL_DOWN, "mini_swipe_down", g.miniSwipeDown, dg.miniSwipeDown, PlayerGesture.choices(mini = true)),
        )
        SettingsPageFrame(SettingsPage.KEYS_MOUSE, ctx, keys) {
            Group(tr(R.string.gb_on_the_cover)) {
                cover.forEach { m ->
                    PickListRow(m.title, m.choices, m.now, { it.label }, info = m.info, changed = m.now != m.default) {
                        prefs.setGesture(m.key, it)
                        if (it == PlayerGesture.SEEK_SIDES && s.doubleTapSeekSeconds <= 0) prefs.setDoubleTapSeekSeconds(10)
                    }
                    if (m.key == "cover_double_tap" && g.coverDoubleTap == PlayerGesture.SEEK_SIDES) ChoiceRow(
                        tr(R.string.d_override_double_click_seeks), DOUBLE_CLICK_STEPS, s.doubleTapSeekSeconds.coerceAtLeast(DOUBLE_CLICK_STEPS.first()), seconds,
                        changed = s.doubleTapSeekSeconds != d.doubleTapSeekSeconds,
                    ) { prefs.setDoubleTapSeekSeconds(it) }
                }
                SwitchRow(
                    DesktopWords.WHOLE_PLAYER, s.behavior.gesturesEverywhere, info = tr(R.string.d_override_mouse_actions_work_info),
                    changed = s.behavior.gesturesEverywhere != d.behavior.gesturesEverywhere,
                ) { prefs.setGesturesEverywhere(it) }
            }
            Group(DesktopWords.PLAYER_BAR) {
                bar.forEach { m ->
                    PickListRow(m.title, m.choices, m.now, { it.label }, changed = m.now != m.default) { prefs.setGesture(m.key, it) }
                }
                SliderRow(
                    tr(R.string.hold_previous_next_to_seek), s.holdSeekSeconds.toFloat(), 0f..20f, { holdText(it.roundToInt()) }, steps = 19,
                    info = tr(R.string.d_override_click_still_changes), changed = s.holdSeekSeconds != d.holdSeekSeconds,
                ) { prefs.setHoldSeekSeconds(it.roundToInt()) }
            }
            Group(tr(R.string.d_override_mouse_and_scroll)) {
                SwitchRow(
                    DesktopWords.HOVER_ADD, s.behavior.rowSwipes, info = tr(R.string.d_override_hover_add_info),
                    changed = s.behavior.rowSwipes != d.behavior.rowSwipes,
                ) { prefs.setRowSwipes(it) }
                SwitchRow(
                    DesktopWords.COVER_BESIDE_LYRICS, s.behavior.lyricsCoverPlays, info = tr(R.string.d_override_lyrics_cover_plays_info),
                    changed = s.behavior.lyricsCoverPlays != d.behavior.lyricsCoverPlays,
                ) { prefs.setLyricsCoverPlays(it) }
            }
            // desktop/pip (AutoPip): the phone's picture-in-picture choice shapes how a floating music video behaves here.
            Group(tr(R.string.picture_in_picture)) {
                ChoiceRow(
                    tr(R.string.picture_in_picture), PipMode.entries, s.behavior.pip, { it.label },
                    info = tr(R.string.when_a_playing_music_video_floats),
                    changed = s.behavior.pip != d.behavior.pip,
                ) { prefs.setPipMode(it) }
            }
            // Windows media controls use the standard previous/play/next set; session_buttons doesn't control them,
            // so the row is left out on desktop (the stored key still round-trips through sync/backup).
            Group("Windows & shell") {
                val raw by prefs.prefsNow.collectAsState()
                val scope = rememberCoroutineScope()
                fun <T> setDesktop(key: Preferences.Key<T>, value: T) {
                    scope.launch { prefs.editNow { it[key] = value } }
                }
                val singleClick = TrayClickPrefs.singleClick(raw)
                val doubleClick = TrayClickPrefs.doubleClick(raw)
                if (WindowsRegistration.isWindows()) {
                    val canRegister = remember { WindowsRegistration.canStartWithWindows() }
                    var startWithWindows by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        startWithWindows = withContext(Dispatchers.IO) { WindowsRegistration.isStartWithWindowsEnabled() }
                    }
                    SwitchRow(
                        title = "Start with Windows",
                        checked = startWithWindows,
                        info = if (canRegister) {
                            "Launch Prism minimized in the system tray when you sign in to Windows"
                        } else {
                            "Available when Prism is installed"
                        },
                        changed = startWithWindows,
                        enabled = canRegister,
                    ) { on ->
                        startWithWindows = on
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { WindowsRegistration.setStartWithWindows(on) }
                            if (!ok) startWithWindows = withContext(Dispatchers.IO) { WindowsRegistration.isStartWithWindowsEnabled() }
                        }
                    }
                }
                PickListRow(
                    title = "Tray icon single click",
                    options = TrayClickAction.entries,
                    selected = singleClick,
                    label = { it.label },
                    changed = singleClick != TrayClickPrefs.DEFAULT_SINGLE_CLICK,
                ) { TrayClickPrefs.setSingleClick(prefs, it) }
                PickListRow(
                    title = "Tray icon double click",
                    options = TrayClickAction.entries,
                    selected = doubleClick,
                    label = { it.label },
                    changed = doubleClick != TrayClickPrefs.DEFAULT_DOUBLE_CLICK,
                ) { TrayClickPrefs.setDoubleClick(prefs, it) }

                // Desktop-only shell settings (stored as desktop_* keys; Main reads them).
                val hotkeysOn = raw[DesktopShellSettings.hotkeys] ?: DesktopShellSettings.DEFAULT_HOTKEYS
                SwitchRow(
                    title = "Global hotkeys",
                    checked = hotkeysOn,
                    info = "Media keys and shortcuts work from other windows (Ctrl+Alt based; off until turned on).",
                    changed = hotkeysOn != DesktopShellSettings.DEFAULT_HOTKEYS,
                ) { setDesktop(DesktopShellSettings.hotkeys, it) }

                val idleMinutes = raw[DesktopShellSettings.ambientIdleMinutes]
                    ?.takeIf { it in DesktopShellSettings.AMBIENT_IDLE_CHOICES }
                    ?: DesktopShellSettings.DEFAULT_AMBIENT_IDLE_MINUTES
                ChoiceRow(
                    tr(R.string.tv_ambient_screen),
                    DesktopShellSettings.AMBIENT_IDLE_CHOICES,
                    idleMinutes,
                    { m -> if (m == 0) tr(R.string.never) else tr(R.string.min, m) },
                    info = "Open the Ambient screen after this many minutes without input while music is playing.",
                    changed = idleMinutes != DesktopShellSettings.DEFAULT_AMBIENT_IDLE_MINUTES,
                ) { setDesktop(DesktopShellSettings.ambientIdleMinutes, it) }

                val screensaverOn = raw[DesktopShellSettings.screensaver] ?: DesktopShellSettings.DEFAULT_SCREENSAVER
                SwitchRow(
                    title = "Use Prism as the Windows screensaver",
                    checked = screensaverOn,
                    info = "Points Windows' screensaver at Prism when installed. Windows' own on/off and wait stay as they are.",
                    changed = screensaverOn != DesktopShellSettings.DEFAULT_SCREENSAVER,
                ) { on ->
                    val previous = prefs.prefsNow.value[DesktopShellSettings.screensaverPrevious]?.takeIf { it.isNotBlank() }
                    setDesktop(DesktopShellSettings.screensaver, on)
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            if (on) {
                                if (previous == null) {
                                    val old = ScreensaverRegistration.current().orEmpty()
                                    prefs.editNow { it[DesktopShellSettings.screensaverPrevious] = old }
                                }
                                ScreensaverRegistration.register()
                            } else {
                                ScreensaverRegistration.restore(previous)
                                prefs.editNow { it.remove(DesktopShellSettings.screensaverPrevious) }
                            }
                        }
                    }
                }

                val jumpListOn = raw[DesktopShellSettings.jumplist] ?: DesktopShellSettings.DEFAULT_JUMPLIST
                SwitchRow(
                    title = "Tasks in the Windows Jump List",
                    checked = jumpListOn,
                    info = "Play/Pause, Next, Previous, Ambient and Recognize on Prism's taskbar icon (installed copy).",
                    changed = jumpListOn != DesktopShellSettings.DEFAULT_JUMPLIST,
                ) { on ->
                    setDesktop(DesktopShellSettings.jumplist, on)
                    if (on) scope.launch(Dispatchers.IO) { runCatching { JumpList.applyIfInstalled() } }
                }

                val taskbarOn = raw[DesktopShellSettings.taskbarProgress] ?: DesktopShellSettings.DEFAULT_TASKBAR_PROGRESS
                SwitchRow(
                    title = "Progress on the taskbar button",
                    checked = taskbarOn,
                    info = "Shows downloads and scans in progress on the Windows taskbar button.",
                    changed = taskbarOn != DesktopShellSettings.DEFAULT_TASKBAR_PROGRESS,
                ) { setDesktop(DesktopShellSettings.taskbarProgress, it) }
            }
        }
    }
}
