package com.prism.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What the screens do while nobody is looking: a paused player lets the phone sleep, the clocks and polls stop with the
 * screen, and the searches for speakers, TVs and sessions only run while Prism is on screen. Read from the sources, since
 * each is a lifecycle or a wake lock that a Robolectric run can't show draining anything.
 */
class UiIdleBatteryTest {
    private fun source(path: String) = File("src/main/java/com/prism/music/$path").readText().replace("\r\n", "\n")

    @Test fun aPausedPlayerLetsTheScreenSleep() {
        val nowPlaying = source("ui/player/NowPlaying.kt")
        assertTrue("lyrics and videos keep it on only while playing", "KeepScreenOnWhile((isPlaying || buffering) && (lyricsInView || videoMode))" in nowPlaying)
        assertTrue("it lets go a while after the music stops", "kotlinx.coroutines.delay(SCREEN_ON_LINGER_MS); view.keepScreenOn = false" in nowPlaying)
        val immersive = source("ui/player/ImmersivePlayer.kt")
        assertTrue("immersive keeps screen on via KeepScreenOnWhile", "KeepScreenOnWhile(true, \"immersive\")" in immersive)
        assertFalse("never kept on for good", "view.keepScreenOn = true" in immersive)
    }

    @Test fun thePlayheadTicksOnlyWhilePlaying() {
        val nowPlaying = source("ui/player/NowPlaying.kt")
        assertTrue("seeks and song changes still refresh it", "combine(pc.isPlaying, pc.jumps, pc.currentSong" in nowPlaying)
        assertTrue("if (playing) lifecycle.tickWhileShown(" in nowPlaying)
        assertTrue("the mini player holds under the full player", "hold = com.prism.music.ui.components.LocalHiddenByPlayer.current()" in source("ui/player/MiniPlayer.kt"))
    }

    @Test fun theVisualizerRunsOnlyWhereItsStyleIsDrawn() {
        val nowPlaying = source("ui/player/NowPlaying.kt")
        assertTrue("&& vizDrawn &&" in nowPlaying)
    }

    @Test fun aMoveCancelledEarlyStillLetsGoOfTheFastMode() {
        // A job cancelled before its first dispatch skips its finally, and with it FastRefresh.drop.
        val morph = source("ui/player/PlayerMorph.kt")
        assertEquals(2, Regex("""FastRefresh\.hold\(rateToken\)""").findAll(morph).count())
        assertEquals(2, Regex("""scope\.launch\(start = kotlinx\.coroutines\.CoroutineStart\.UNDISPATCHED\)""").findAll(morph).count())
    }

    @Test fun searchesAndPollsStopWithTheScreen() {
        val controls = source("ui/player/PlayerControls.kt")
        val together = source("ui/screens/TogetherScreen.kt")
        for ((name, text) in listOf("output picker" to controls, "Together" to together)) {
            assertFalse("$name: no search tied to the composition alone", Regex("""DisposableEffect\(Unit\) \{\s*\S+\.startDiscovery\(\)""").containsMatchIn(text))
        }
        assertEquals(2, Regex("""LifecycleStartEffect\(Unit\) \{\s*(handoff|cast)\.startDiscovery\(\)\s*onStopOrDispose \{ \1\.stopDiscovery\(\) \}""").findAll(controls).count())
        assertTrue(Regex("""LifecycleStartEffect\(Unit\) \{\s*c\.together\.startDiscovery\(\)\s*onStopOrDispose \{ c\.together\.stopDiscovery\(\) \}""").containsMatchIn(together))
        assertTrue("the TV remote asks only while shown", "lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED)" in source("ui/components/TvRemote.kt"))
        val car = source("ui/screens/settings/CarPage.kt")
        assertTrue("the car lyrics example ticks only while shown", "lifecycle.tickWhileShown(300)" in car)
        assertFalse("while (true)" in car)
    }
}
