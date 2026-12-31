package desktop.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.Tray
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.prism.music.data.prefs.SettingsRepository
import desktop.player.PlayerState
import desktop.ui.about.AboutStrings
import kotlinx.coroutines.runBlocking
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities
import javax.swing.Timer

/** What a single or double left-click on the system tray icon does. */
enum class TrayClickAction(val label: String) {
    ShowWindow("Show window"),
    ShowHideWindow("Show / hide window"),
    PlayPause("Play / pause"),
    Next("Next track"),
    DoNothing("Do nothing"),
    ;

    companion object {
        fun parse(raw: String?, default: TrayClickAction): TrayClickAction =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: default
    }
}

/** Persistence helpers for tray click actions in [SettingsRepository] (`desktop_` keys, ignored by Android). */
object TrayClickPrefs {
    val singleClickKey = stringPreferencesKey("desktop_tray_single_click")
    val doubleClickKey = stringPreferencesKey("desktop_tray_double_click")

    val DEFAULT_SINGLE_CLICK = TrayClickAction.DoNothing
    val DEFAULT_DOUBLE_CLICK = TrayClickAction.ShowWindow

    fun singleClick(prefs: Preferences): TrayClickAction =
        TrayClickAction.parse(prefs[singleClickKey], DEFAULT_SINGLE_CLICK)

    fun doubleClick(prefs: Preferences): TrayClickAction =
        TrayClickAction.parse(prefs[doubleClickKey], DEFAULT_DOUBLE_CLICK)

    fun setSingleClick(repo: SettingsRepository, action: TrayClickAction) =
        runBlocking { repo.editNow { it[singleClickKey] = action.name } }

    fun setDoubleClick(repo: SettingsRepository, action: TrayClickAction) =
        runBlocking { repo.editNow { it[doubleClickKey] = action.name } }
}

/**
 * Turns tray left-button presses into single-click vs double-click [TrayClickAction]s (matching pc-bridge's
 * `TrayClickDispatcher`). When [doubleClick] is active, a single click waits [doubleClickMs] so a second press cancels
 * it into [doubleClick]; when [doubleClick] is [TrayClickAction.DoNothing], [singleClick] fires immediately.
 */
internal class TrayClickDispatcher(
    val doubleClickMs: Int,
    private val onFire: (TrayClickAction) -> Unit,
) {
    var singleClick: TrayClickAction = TrayClickPrefs.DEFAULT_SINGLE_CLICK
    var doubleClick: TrayClickAction = TrayClickPrefs.DEFAULT_DOUBLE_CLICK

    private var lastPressMs: Long? = null
    private var pendingDueMs: Long? = null

    val pendingDue: Long? get() = pendingDueMs

    fun press(nowMs: Long) {
        val last = lastPressMs
        if (last != null && nowMs - last <= doubleClickMs) {
            lastPressMs = null
            doubleClickAt(nowMs)
            return
        }
        lastPressMs = nowMs
        click(nowMs)
    }

    fun click(nowMs: Long) {
        if (singleClick == TrayClickAction.DoNothing) return
        if (doubleClick == TrayClickAction.DoNothing) {
            onFire(singleClick)
            return
        }
        pendingDueMs = nowMs + doubleClickMs
    }

    fun doubleClickAt(nowMs: Long) {
        pendingDueMs = null
        if (doubleClick != TrayClickAction.DoNothing) onFire(doubleClick)
    }

    fun tick(nowMs: Long) {
        val due = pendingDueMs ?: return
        if (nowMs < due) return
        pendingDueMs = null
        onFire(singleClick)
    }
}

/** Where a clicked notification link goes: Replay's story, the shell's link handler (incomingArgs), a route, or nothing. */
enum class NotificationLinkAction { REPLAY, WINDOW, ROUTE, NONE }

/**
 * How Main should dispatch a notification link clicked in the tray. Replay links open their story on Replay; every
 * other link the shell handles (media links, prism://releases, account, recognize…) goes through incomingArgs; the rest
 * falls back to `routeOf`.
 */
fun notificationLinkAction(link: String): NotificationLinkAction = when {
    LaunchLinks.isReplayNotificationLink(link) -> NotificationLinkAction.REPLAY
    LaunchLinks.notificationLinkHandledByWindow(link) -> NotificationLinkAction.WINDOW
    desktop.services.routeOf(link) != null -> NotificationLinkAction.ROUTE
    else -> NotificationLinkAction.NONE
}

@Composable
fun ApplicationScope.DesktopTray(
    state: PlayerState,
    /** Prism's notifications are shown from the tray icon (Windows shows them under Prism's name); null: none. */
    notifier: desktop.services.DesktopNotifier? = null,
    liked: Boolean = false,
    singleClickAction: TrayClickAction = TrayClickPrefs.DEFAULT_SINGLE_CLICK,
    doubleClickAction: TrayClickAction = TrayClickPrefs.DEFAULT_DOUBLE_CLICK,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onToggleLike: () -> Unit = {},
    onOpenMain: () -> Unit,
    onToggleMain: () -> Unit = onOpenMain,
    onToggleMiniPlayer: () -> Unit,
    onOpenAbout: () -> Unit,
    onQuit: () -> Unit,
    // Wave 5 tray menu items (all optional; older callers keep the old menu).
    onPrevious: (() -> Unit)? = null,
    onAmbient: (() -> Unit)? = null,
    onRecognize: (() -> Unit)? = null,
    onReplay: (() -> Unit)? = null,
    onSavedWhilePlaying: (() -> Unit)? = null,
    /**
     * A notification balloon was clicked and [notifier] had a link for it. Main wires this to dispatch non-Replay links
     * to incomingArgs (LaunchTarget) and Replay links to replay.open; null keeps the old open-main behavior.
     */
    onNotificationLink: ((String) -> Unit)? = null,
) {
    if (!runCatching { SystemTray.isSupported() }.getOrDefault(false)) return
    val icon = AppIcon.painter
    val header = state.current?.let { "${it.title} · ${it.artistText}" } ?: "Prism"
    val hasTrack = state.current != null
    val likeLabel = when {
        liked -> com.prism.music.tr(com.prism.music.R.string.unlike)
        else -> com.prism.music.tr(com.prism.music.R.string.widget_like)
    }

    val currentSingle by rememberUpdatedState(singleClickAction)
    val currentDouble by rememberUpdatedState(doubleClickAction)
    val currentOpenMain by rememberUpdatedState(onOpenMain)
    val currentToggleMain by rememberUpdatedState(onToggleMain)
    val currentTogglePlay by rememberUpdatedState(onTogglePlay)
    val currentNext by rememberUpdatedState(onNext)
    val currentPrevious by rememberUpdatedState(onPrevious)
    val currentOnNotificationLink by rememberUpdatedState(onNotificationLink)

    fun runAction(action: TrayClickAction) {
        when (action) {
            TrayClickAction.ShowWindow -> currentOpenMain()
            TrayClickAction.ShowHideWindow -> currentToggleMain()
            TrayClickAction.PlayPause -> currentTogglePlay()
            TrayClickAction.Next -> currentNext()
            TrayClickAction.DoNothing -> Unit
        }
    }

    val doubleClickMs = remember {
        runCatching { Toolkit.getDefaultToolkit().getDesktopProperty("awt.multiClickInterval") as? Int }
            .getOrNull()?.coerceIn(150, 1000) ?: 450
    }
    val lastMousePressRef = remember { java.util.concurrent.atomic.AtomicLong(0L) }

    val trayState = androidx.compose.ui.window.rememberTrayState()
    if (notifier != null) DisposableEffect(notifier, trayState) {
        notifier.show = { title, text -> trayState.sendNotification(androidx.compose.ui.window.Notification(title, text, androidx.compose.ui.window.Notification.Type.None)) }
        // The show setter flushes pending notifications; call explicitly too for a sink that was already assigned.
        notifier.flushPending()
        onDispose { notifier.show = null }
    }
    Tray(
        state = trayState,
        icon = icon,
        tooltip = header,
        onAction = {
            // AWT fires ActionEvent both on balloon notification clicks and on tray double-click.
            // If a left mouse press just occurred on the TrayIcon, our MouseListener handles single/double click;
            // otherwise (e.g. clicking a notification balloon, or if MouseListener wasn't attached), open main.
            val sincePress = System.currentTimeMillis() - lastMousePressRef.get()
            if (sincePress > doubleClickMs + 150L) {
                val link = if (currentOnNotificationLink != null) notifier?.takeLink() else null
                if (link != null) currentOnNotificationLink?.invoke(link) else currentOpenMain()
            }
        },
        menu = {
            Item(header, enabled = false, onClick = {})
            Separator()
            val previousAction = onPrevious
            if (previousAction != null) {
                Item(com.prism.music.tr(com.prism.music.R.string.widget_previous), enabled = hasTrack, onClick = previousAction)
            }
            Item(if (state.playing) com.prism.music.tr(com.prism.music.R.string.widget_pause) else com.prism.music.tr(com.prism.music.R.string.widget_play), onClick = onTogglePlay)
            Item(com.prism.music.tr(com.prism.music.R.string.widget_next), onClick = onNext)
            Item(likeLabel, enabled = hasTrack, onClick = onToggleLike)
            if (onAmbient != null || onRecognize != null || onReplay != null || onSavedWhilePlaying != null) {
                Separator()
                val ambientAction = onAmbient
                if (ambientAction != null) Item(com.prism.music.tr(com.prism.music.R.string.tv_ambient_screen), onClick = ambientAction)
                val recognizeAction = onRecognize
                if (recognizeAction != null) Item(com.prism.music.tr(com.prism.music.R.string.song_recognition), onClick = recognizeAction)
                val replayAction = onReplay
                if (replayAction != null) Item(com.prism.music.tr(com.prism.music.R.string.replay_2), onClick = replayAction)
                val savedAction = onSavedWhilePlaying
                if (savedAction != null) Item(com.prism.music.tr(com.prism.music.R.string.saved_while_playing), onClick = savedAction)
            }
            Separator()
            Item(com.prism.music.tr(com.prism.music.R.string.d_open_prism), onClick = onOpenMain)
            Item(com.prism.music.tr(com.prism.music.R.string.d_mini_player), onClick = onToggleMiniPlayer)
            Item(AboutStrings.ABOUT_PRISM, onClick = onOpenAbout)
            Separator()
            Item(com.prism.music.tr(com.prism.music.R.string.d_quit), onClick = onQuit)
        },
    )

    // Attach a MouseListener to Compose's AWT TrayIcon so single-click and double-click are both configurable.
    DisposableEffect(trayState) {
        var attachedIcon: TrayIcon? = null
        var timer: Timer? = null
        val dispatcher = TrayClickDispatcher(doubleClickMs) { action ->
            SwingUtilities.invokeLater { runAction(action) }
        }
        val listener = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val now = System.currentTimeMillis()
                lastMousePressRef.set(now)
                dispatcher.singleClick = currentSingle
                dispatcher.doubleClick = currentDouble
                timer?.stop()
                timer = null
                dispatcher.press(now)
                val due = dispatcher.pendingDue
                if (due != null) {
                    val delayMs = (due - now).coerceAtLeast(1L).toInt()
                    timer = Timer(delayMs) {
                        dispatcher.tick(System.currentTimeMillis())
                    }.apply {
                        isRepeats = false
                        start()
                    }
                }
            }
        }
        SwingUtilities.invokeLater {
            val icons = runCatching { SystemTray.getSystemTray().trayIcons }.getOrNull().orEmpty()
            val target = icons.lastOrNull()
            if (target != null) {
                target.addMouseListener(listener)
                attachedIcon = target
            }
        }
        onDispose {
            SwingUtilities.invokeLater {
                timer?.stop()
                timer = null
                attachedIcon?.removeMouseListener(listener)
                attachedIcon = null
            }
        }
    }
}
