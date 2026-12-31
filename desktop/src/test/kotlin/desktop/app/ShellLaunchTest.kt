package desktop.app

import desktop.ui.state.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Shell flags, screensaver commands, background single-instance handoff and notification links. */
class ShellLaunchTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun shellCommandsParse() {
        assertEquals(ShellLaunch(ShellCommand.AMBIENT), LaunchLinks.parseShell(listOf("--ambient")))
        assertEquals(ShellLaunch(ShellCommand.PLAY_PAUSE), LaunchLinks.parseShell(listOf("--play-pause")))
        assertEquals(ShellLaunch(ShellCommand.NEXT), LaunchLinks.parseShell(listOf("--next")))
        assertEquals(ShellLaunch(ShellCommand.PREVIOUS), LaunchLinks.parseShell(listOf("--previous")))
        assertEquals(ShellLaunch(ShellCommand.TOGGLE_LIKE), LaunchLinks.parseShell(listOf("--toggle-like")))
        assertEquals(ShellLaunch(ShellCommand.SCREENSAVER_START), LaunchLinks.parseShell(listOf("/s")))
        assertEquals(ShellLaunch(ShellCommand.SCREENSAVER_PREVIEW, 12345L), LaunchLinks.parseShell(listOf("/p", "12345")))
        assertEquals(ShellLaunch(ShellCommand.SCREENSAVER_PREVIEW, 0x1AL), LaunchLinks.parseShell(listOf("/p:0x1A")))
        assertEquals(ShellLaunch(ShellCommand.SCREENSAVER_CONFIG, null), LaunchLinks.parseShell(listOf("/c")))
        assertEquals(ShellLaunch(ShellCommand.SCREENSAVER_CONFIG, 77L), LaunchLinks.parseShell(listOf("/c:77")))
        assertNull(LaunchLinks.parseShell(listOf("prism://replay")))
        assertNull(LaunchLinks.parseShell(listOf("--minimized")))
    }

    @Test fun backgroundCommandsAreMarkedAndShellArgsAreNotLinksOrFiles() {
        assertTrue(LaunchLinks.isBackgroundLaunch(listOf("/s")))
        assertTrue(LaunchLinks.isBackgroundLaunch(listOf("/p", "123")))
        assertTrue(LaunchLinks.isBackgroundLaunch(listOf("--ambient")))
        assertTrue(LaunchLinks.isBackgroundLaunch(listOf("--play-pause")))
        assertFalse(LaunchLinks.isBackgroundLaunch(listOf("/c")))
        assertFalse(LaunchLinks.isBackgroundLaunch(listOf("prism://replay")))
        val targets = LaunchLinks.parseArgs(listOf("--ambient", "/s", "prism://releases"))
        assertEquals(listOf<LaunchTarget>(LaunchTarget.PrismRoute(Route.NewReleases)), targets)
    }

    @Test fun notificationLinksThatNeedTheWindowAreKnown() {
        assertTrue(LaunchLinks.notificationLinkHandledByWindow("prism://recognized"))
        assertTrue(LaunchLinks.notificationLinkHandledByWindow("prism://recognize"))
        assertTrue(LaunchLinks.notificationLinkHandledByWindow("prism://releases"))
        assertTrue(LaunchLinks.notificationLinkHandledByWindow("prism://account"))
        assertTrue(LaunchLinks.notificationLinkHandledByWindow("prism://feed"))
        assertTrue(LaunchLinks.notificationLinkHandledByWindow("https://music.youtube.com/watch?v=abc123XYZ01"))
        assertFalse(LaunchLinks.notificationLinkHandledByWindow("prism://replay"))
        assertFalse(LaunchLinks.notificationLinkHandledByWindow("prism://rewind/2026"))
        assertNull(LaunchLinks.parseLink("prism://nope"))
        assertTrue(LaunchLinks.isReplayNotificationLink("prism://replay"))
        assertTrue(LaunchLinks.isReplayNotificationLink("prism://rewind/2026"))
        assertFalse(LaunchLinks.isReplayNotificationLink("prism://releases"))
        assertEquals(NotificationLinkAction.WINDOW, notificationLinkAction("prism://releases"))
        assertEquals(NotificationLinkAction.WINDOW, notificationLinkAction("https://music.youtube.com/watch?v=abc123XYZ01"))
        assertEquals(NotificationLinkAction.REPLAY, notificationLinkAction("prism://rewind/2026"))
        assertEquals(NotificationLinkAction.WINDOW, notificationLinkAction("prism://recognized"))
        assertEquals(NotificationLinkAction.NONE, notificationLinkAction("prism://nope"))
    }

    @Test fun aBackgroundLaunchHandsArgsOverWithoutBringingPrismForward() {
        val dir = tmp.newFolder("instance-bg")
        val activated = CountDownLatch(1)
        val got = CountDownLatch(1)
        var received: List<String> = emptyList()
        val primary = SingleInstance.acquire(dir, emptyList(), onActivate = { activated.countDown() }, onArgs = { received = it; got.countDown() })
        primary as SingleInstance.AcquireResult.Primary
        try {
            val second = SingleInstance.acquire(dir, listOf("/s"), onActivate = {}, onArgs = {})
            assertTrue(second is SingleInstance.AcquireResult.Secondary)
            assertTrue(got.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("/s"), received)
            assertFalse("background launch must not activate the window", activated.await(200, TimeUnit.MILLISECONDS))
        } finally {
            primary.close()
        }
    }
}
