package desktop.services

import com.prism.music.Strings
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The desktop notifier's pending queue, switch predicate, thread safety and producer/route helpers. */
class NotifierQueueTest {
    private fun notifier(settings: AppSettings = AppSettings(), clock: () -> Long = { 1_000L }) =
        DesktopNotifier({ settings }, clock)

    @Test fun notificationsWaitForTheTrayAndFlushInOrder() {
        val n = notifier()
        val shown = ArrayList<Pair<String, String>>()
        // No tray yet: accepted for later, reported false (nothing was shown).
        for (i in 1..DesktopNotifier.MAX_PENDING + 8) {
            assertFalse(n.notify(NoticeKind.CONNECT, "Title $i", "Text $i"))
        }
        assertEquals(DesktopNotifier.MAX_PENDING, n.pendingCount())
        n.show = { t, x -> shown += t to x }
        assertEquals(DesktopNotifier.MAX_PENDING, shown.size)
        // The oldest were dropped; the newest are shown in order.
        assertEquals("Title 9" to "Text 9", shown.first())
        assertEquals("Title ${DesktopNotifier.MAX_PENDING + 8}" to "Text ${DesktopNotifier.MAX_PENDING + 8}", shown.last())
        assertEquals(0, n.pendingCount())
    }

    @Test fun flushPendingSkipsNotificationsWhoseSwitchWasTurnedOff() {
        val s = AppSettings()
        val n = DesktopNotifier({ s }, { 1_000L })
        n.notify(NoticeKind.NEW_RELEASES, "New", "Song")
        n.notify(NoticeKind.CONNECT, "Code", "123 456")
        val shown = ArrayList<String>()
        n.show = { t, _ -> shown += t }
        // releaseNotifications is on by default in AppSettings: both go out; a new notifier with it off drops it.
        assertEquals(listOf("New", "Code"), shown)

        val off = AppSettings().copy(releaseNotifications = false)
        val n2 = DesktopNotifier({ off }, { 1_000L })
        n2.show = { _, _ -> }
        assertFalse(n2.notify(NoticeKind.NEW_RELEASES, "New", "Song"))
        assertEquals(0, n2.pendingCount())
        assertTrue(n2.notify(NoticeKind.CONNECT, "Code", "123 456"))
        assertEquals(0, n2.pendingCount())
    }

    @Test fun theDesktopSwitchPredicateGatesEveryKind() {
        var on = false
        val n = DesktopNotifier({ AppSettings() }, { 1_000L }, enabled = { on })
        val shown = ArrayList<String>()
        n.show = { t, _ -> shown += t }
        assertFalse(n.notify(NoticeKind.CONNECT, "A", "b"))
        assertTrue(shown.isEmpty())
        on = true
        assertTrue(n.notify(NoticeKind.CONNECT, "A", "b"))
        assertEquals(listOf("A"), shown)

        val n2 = DesktopNotifier({ AppSettings() }, { 1_000L })
        n2.desktopSwitch = { false }
        n2.show = { _, _ -> throw AssertionError("shown while off") }
        assertFalse(n2.notify(NoticeKind.CONNECT, "C", "d"))
    }

    @Test fun dispatchRunsTheSinkOffTheCallersThread() {
        val n = DesktopNotifier({ AppSettings() }, { 1_000L })
        val shown = ArrayList<String>()
        n.show = { t, _ -> shown += t }
        val dispatched = ArrayList<() -> Unit>()
        n.dispatch = { task -> dispatched += task }
        assertTrue(n.notify(NoticeKind.CONNECT, "Deferred", "x"))
        assertTrue("not shown before dispatch runs", shown.isEmpty())
        dispatched.single().invoke()
        assertEquals(listOf("Deferred"), shown)
    }

    @Test fun aPendingLinkIsTakenOnlyOnce() {
        var t = 1_000L
        val n = DesktopNotifier({ AppSettings() }, { t })
        n.notify(NoticeKind.CONNECT, "Pair", "code", "prism://connect")
        val shown = ArrayList<Pair<String, String>>()
        n.show = { title, text -> shown += title to text }
        assertEquals("prism://connect", n.takeLink())
        assertEquals(null, n.takeLink())
        assertEquals(listOf("Pair" to "code"), shown)
    }

    @Test fun producerAndRouteHelpers() {
        Strings.withLanguage("en") {
            assertEquals("New from A", newReleasesTitle(listOf("A")))
            assertEquals("New from A and B", newReleasesTitle(listOf("A", "B")))
            assertEquals("New from A, B and 3 more", newReleasesTitle(listOf("A", "B", "C", "D", "E")))
            assertEquals("New from A", newReleasesTitle(listOf("A", "A")))
            assertEquals("Song One (single) · Song Two (ep)", newReleasesText(listOf("Song One" to "Single", "Song Two" to "EP")))
            assertEquals("Found it: Song", tr(com.prism.music.R.string.found_it_2, "Song"))
        }
        val sent = ArrayList<Triple<NoticeKind, String, String?>>()
        val n = Notifier { kind, title, text, link -> sent += Triple(kind, title, link); true }
        assertTrue(notifyRecognition(n, "Song", "Artist", "yt1"))
        assertTrue(notifyRecognition(n, "Song", "Artist", null))
        assertTrue(notifyPairingCode(n, "123456", "Phone"))
        assertEquals("https://music.youtube.com/watch?v=yt1", sent[0].third)
        assertEquals("prism://recognized", sent[1].third)
        assertEquals("prism://connect", sent[2].third)
        assertEquals(NoticeKind.RECOGNITION, sent[0].first)
        assertEquals(NoticeKind.CONNECT, sent[2].first)

        assertTrue(isWindowNotificationLink("prism://recognized"))
        assertTrue(isWindowNotificationLink("https://music.youtube.com/watch?v=abc"))
        // Wave 5: prism://releases has its own route and is dispatched through the shell's link handler.
        assertTrue(isWindowNotificationLink("prism://releases"))
        assertEquals(desktop.ui.state.Route.NewReleases, notificationLinkTarget("prism://releases")?.let { (it as desktop.app.LaunchTarget.PrismRoute).route })
        // routeOf maps the link through the shared parser too (kept for older callers).
        assertEquals(desktop.ui.state.Route.NewReleases, routeOf("prism://releases"))
        assertEquals(null, routeOf("prism://recognized"))
    }
}
