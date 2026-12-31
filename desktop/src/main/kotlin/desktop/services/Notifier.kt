package desktop.services

import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr

/**
 * The kinds of Prism's own notifications, as the phone's channels (data/Notifications.kt) split them. Each is shown
 * only while its switch in Settings is on, the phone's switch for it ([allowedBy]).
 */
enum class NoticeKind {
    /** New music from artists you follow (Release Radar): Settings' "New releases" switch. */
    NEW_RELEASES,
    /** The year's Rewind is ready: the Rewind notification switch. */
    REWIND,
    /** The monthly recap (Replay): its own switch, off unless turned on. */
    RECAP,
    /** A listening milestone (Replay): its own switch, off unless turned on. */
    MILESTONE,
    /** Songs recognized after being offline. */
    RECOGNITION,
    /** A pairing code another device is waiting for. */
    CONNECT,
    /** "Time for a fresh download?" for history imports. */
    IMPORT_REMINDERS,
    ;

    /** Whether [s] lets this kind show: the phone's switch for it (the kinds without one always may). */
    fun allowedBy(s: AppSettings): Boolean = when (this) {
        NEW_RELEASES -> s.releaseNotifications
        REWIND -> s.rewindNotification
        RECAP -> s.behavior.recapNotify
        MILESTONE -> s.behavior.milestoneNotify
        RECOGNITION, CONNECT, IMPORT_REMINDERS -> true
    }
}

/**
 * What other features call to tell the listener something outside Prism's window: a Windows notification under
 * Prism's name and icon (through Prism's tray icon). Replay's milestones and recap, Rewind, new releases and the like
 * call [notify]; it says whether the notification was shown.
 */
fun interface Notifier {
    /**
     * Shows [title] and [text] as a [kind] notification. [link] is where Prism should open when it's clicked (the
     * phone's deep link, e.g. "prism://replay"); [DesktopNotifier.takeLink] hands it to the window. False when it
     * wasn't shown: its switch is off, there's no tray to show it from, or the same one was just shown.
     */
    fun notify(kind: NoticeKind, title: String, text: String, link: String?): Boolean

    fun notify(kind: NoticeKind, title: String, text: String): Boolean = notify(kind, title, text, null)
}

/**
 * The desktop's [Notifier]: checks the kind's switch in [settings] (and the optional desktop-only switch, [enabled]
 * or [desktopSwitch]), then hands the notification to [show] (the tray's notification; set once the tray is up, null
 * without one). The same notification again within [repeatWindowMs] is left out, as the phone's notification ids
 * replace one with the same instead of stacking them. [now]: the clock.
 *
 * Notifications produced before the tray is up (or from a background thread) wait in a bounded queue and go out when
 * [flushPending] runs (the [show] setter flushes it too). Every method is thread-safe; the tray sink is never called
 * while holding the notifier's lock, and [dispatch] (set by Main to run on the UI thread, if wanted) lets callers on
 * IO threads hand it over without blocking. A sink failure is swallowed and reported as false.
 */
class DesktopNotifier(
    private val settings: () -> AppSettings,
    private val now: () -> Long = System::currentTimeMillis,
    private val repeatWindowMs: Long = 10 * 60_000L,
    /** Extra desktop-only switch (for example "Show Windows notifications"); true allows. */
    private val enabled: () -> Boolean = { true },
) : Notifier {
    private data class Pending(val kind: NoticeKind, val title: String, val text: String, val link: String?)

    @Volatile private var sink: ((title: String, text: String) -> Unit)? = null

    /** Optional extra switch checked at notify/flush time (e.g. a desktop notifications setting); overrides [enabled]. */
    @Volatile var desktopSwitch: (() -> Boolean)? = null

    /** Optional hand-off to another thread (e.g. `SwingUtilities::invokeLater`); null shows on the calling thread. */
    @Volatile var dispatch: ((() -> Unit) -> Unit)? = null

    /**
     * Shows one notification ([title], [text]) on Windows; the tray sets it. Assigning a sink flushes anything that
     * waited in the pending queue.
     */
    var show: ((title: String, text: String) -> Unit)?
        get() = sink
        set(value) {
            sink = value
            if (value != null) flushPending()
        }

    private val lastShown = HashMap<String, Long>()
    private val pending = ArrayDeque<Pending>()
    private var link: Pair<String, Long>? = null

    private fun allows(kind: NoticeKind): Boolean =
        runCatching { kind.allowedBy(settings()) }.getOrDefault(false) &&
            runCatching { (desktopSwitch ?: enabled).invoke() }.getOrDefault(true)

    override fun notify(kind: NoticeKind, title: String, text: String, link: String?): Boolean {
        if (!allows(kind)) return false
        val key = "$kind|$title|$text"
        val t = now()
        synchronized(this) {
            val before = lastShown[key]
            if (before != null && t - before in 0 until repeatWindowMs) return false
            lastShown[key] = t
            if (lastShown.size > 64) lastShown.entries.removeAll { t - it.value >= repeatWindowMs }
            if (sink == null) {
                if (pending.size >= MAX_PENDING) pending.removeFirst()
                pending.addLast(Pending(kind, title, text, link))
                return false
            }
        }
        return deliver(title, text, link, t)
    }

    /**
     * Shows the notifications waiting for a tray sink (in order, skipping any whose switch is now off). Returns how
     * many were handed over. Safe to call from any thread; does nothing without a sink.
     */
    fun flushPending(): Int {
        if (sink == null) return 0
        val items: List<Pending> = synchronized(this) {
            if (pending.isEmpty()) return 0
            val list = pending.toList()
            pending.clear()
            list
        }
        var shown = 0
        for (p in items) {
            if (!allows(p.kind)) continue
            if (deliver(p.title, p.text, p.link, now())) shown++
        }
        return shown
    }

    private fun deliver(title: String, text: String, link: String?, at: Long): Boolean {
        val s = sink ?: return false
        val action = {
            synchronized(this) { this.link = link?.let { it to at } }
            runCatching { s(title, text) }.isSuccess
        }
        val d = dispatch
        if (d == null) return action()
        return runCatching { d { action() }; true }.getOrDefault(false)
    }

    /** How many notifications wait for a tray sink (tests/wiring). */
    fun pendingCount(): Int = synchronized(this) { pending.size }

    /** Drops the notifications waiting for a tray sink. */
    fun clearPending() = synchronized(this) { pending.clear() }

    /**
     * The link of the notification shown last, if it was shown within [withinMs] (a click on a Windows notification
     * reaches Prism as a click on its tray icon), taken once.
     */
    @Synchronized
    fun takeLink(withinMs: Long = 5 * 60_000L): String? {
        val (l, at) = link ?: return null
        link = null
        return l.takeIf { now() - at in 0 until withinMs }
    }

    companion object {
        /** Most notifications kept while there's no tray; the oldest is dropped first. */
        const val MAX_PENDING = 32
    }
}

/**
 * Where the phone's deep link [link] opens in the desktop's window: Replay for the recap, milestones and Rewind, New
 * Releases for release notices, Accounts & sharing for imports; null for a link the desktop has no page for (Prism just
 * comes forward).
 */
fun routeOf(link: String): desktop.ui.state.Route? {
    val target = desktop.app.LaunchLinks.parseLink(link)
    if (target is desktop.app.LaunchTarget.PrismRoute) {
        if (target.recognize || target.recognizeHistory) return null
        target.route?.let { return it }
    }
    return when (link.substringAfter("prism://").substringBefore('?').substringBefore('/')) {
        "replay", "rewind", "recap" -> desktop.ui.state.Route.Replay
        "releases" -> desktop.ui.state.Route.NewReleases
        "bring", "import" -> desktop.ui.state.Route.Settings(desktop.ui.settings.SettingsPage.ACCOUNTS_SHARING.key)
        "downloads" -> desktop.ui.state.Route.Downloads
        else -> null
    }
}

/** Which notification a Replay notice is, by where it opens: a year's Rewind, a month's recap, else a milestone. */
fun replayNoticeKind(link: String): NoticeKind = when {
    link.startsWith("prism://rewind/") -> NoticeKind.REWIND
    link.startsWith("prism://recap/") -> NoticeKind.RECAP
    else -> NoticeKind.MILESTONE
}

/** Replay's notices (desktop.replay) as Windows notifications through [notifier], each under its own switch. */
fun replayNotices(notifier: Notifier) = desktop.replay.ReplayNotices { title, text, link ->
    notifier.notify(replayNoticeKind(link), title, text, link)
}

// ---------------------------------------------------------------- Producer helpers

/** The title of a new-releases notice, the phone's ReleaseRadar.notify wording. */
fun newReleasesTitle(artistNames: List<String>): String {
    val names = artistNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return when (names.size) {
        0 -> tr(R.string.new_releases)
        1 -> tr(R.string.new_from, names[0])
        2 -> tr(R.string.new_from_and, names[0], names[1])
        else -> tr(R.string.new_from_and_more, names[0], names[1], names.size - 2)
    }
}

/** The text of a new-releases notice: up to four "Title (kind)" lines, the phone's way. */
fun newReleasesText(releases: List<Pair<String, String>>): String =
    releases.take(4).joinToString(" · ") { (title, kind) -> "$title (${kind.lowercase()})" }

/** A recognized song's notice (the phone's RecognitionWorker wording and link). */
fun notifyRecognition(notifier: Notifier, title: String, artist: String, videoId: String?): Boolean =
    notifier.notify(
        NoticeKind.RECOGNITION,
        tr(R.string.found_it_2, title),
        artist,
        videoId?.takeIf { it.isNotBlank() }?.let { "https://music.youtube.com/watch?v=$it" } ?: "prism://recognized",
    )

/** A pairing code another device is waiting for (the phone's Handoff.showCode wording). */
fun notifyPairingCode(notifier: Notifier, code: String, from: String): Boolean {
    val digits = code.filter { it.isDigit() }
    return notifier.notify(
        NoticeKind.CONNECT,
        tr(R.string.pairing_code_2, digits.take(3), digits.drop(3)),
        tr(R.string.wants_to_play_music_on_this, from, from),
        "prism://connect",
    )
}

/** The launch target a notification link names (YouTube/YouTube Music or `prism://`), or null when it names none. */
fun notificationLinkTarget(link: String): desktop.app.LaunchTarget? = desktop.app.LaunchLinks.parseLink(link)

/** Whether a notification link should be handed to the window as launch arguments (recognize links and media links). */
fun isWindowNotificationLink(link: String): Boolean = desktop.app.LaunchLinks.notificationLinkHandledByWindow(link)
