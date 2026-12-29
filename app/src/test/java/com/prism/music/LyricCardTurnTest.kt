package com.prism.music

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.player.LyricVideoEncoder
import com.prism.music.ui.player.NowPlayingScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalWindowLayout
import com.prism.music.ui.theme.PrismTheme
import com.prism.music.ui.theme.WindowLayout
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.9.2: the lyric card open on the player, and a video being made of it, outlast the phone turned on its side. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h892dp-xhdpi")
class LyricCardTurnTest {
    @get:Rule val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private val song = Song("turn0000001", "Turned", listOf(ArtistRef("Someone")), durationSec = 200)

    /** Holds the video at its first picture until [go]. */
    private class Held : LyricVideoEncoder {
        val held = CountDownLatch(1)
        val go = CountDownLatch(1)
        val released = AtomicInteger()
        override fun start(file: File, width: Int, height: Int, fps: Int) = Unit
        override fun frame(picture: Bitmap, timeUs: Long) { held.countDown(); go.await(60, TimeUnit.SECONDS) }
        override fun finish() = Unit
        override fun release() { released.incrementAndGet() }
    }

    private val encoder = Held()

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        // Canvas asks its one question over the player otherwise.
        c.settings.setCanvasUseVideos(false)
        runBlocking { kotlinx.coroutines.withTimeout(10_000) { while (!c.settings.canvasVideosAnswered) kotlinx.coroutines.delay(10) } }
        c.userLyrics.put(song.id, "[00:00.00]<00:00.00>Turn <00:01.00>around<00:02.00>\n[00:10.00]<00:10.00>Again <00:11.00>now<00:12.00>")
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        c.player.playQueue(listOf(song), 0, QueueSource(QueueKind.LIBRARY, "Songs"))
        c.player.refreshForTest()
    }

    @After fun tearDown() {
        encoder.go.countDown()
        c.userLyrics.put(song.id, "")
        c.player.testPlayer = null
        player.release()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    private fun there(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    private fun until(text: String) = compose.waitUntil(20_000) { there(text) }

    @Test fun turningThePhoneKeepsTheCardAndTheVideoBeingMade() {
        var window by mutableStateOf(WindowLayout(412, 892, false))
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav, LocalWindowLayout provides window) {
                    NowPlayingScreen(onCollapse = {}, cardEncoder = { encoder })
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodes(hasContentDescription(app.getString(R.string.lyrics)))[0].performClick()
        until("around")
        compose.onNode(hasText("around", substring = true)).performTouchInput { longClick() }
        until(app.getString(R.string.lyric_share_button))
        compose.onNodeWithText(app.getString(R.string.lyric_share_button)).performClick()
        until(app.getString(R.string.lyric_share_video))
        compose.onNodeWithText(app.getString(R.string.lyric_share_video)).performClick()
        compose.waitUntil(30_000) { encoder.held.count == 0L }
        val making = app.getString(R.string.lyric_share_video_making, 0).substringBefore("0")
        until(making)

        window = WindowLayout(892, 412, true)
        compose.waitForIdle()
        until(making)
        assertEquals("still being made", 0, encoder.released.get())
        window = WindowLayout(412, 892, false)
        compose.waitForIdle()
        until(making)
        assertEquals(0, encoder.released.get())
        // Canceled by hand, so it ends here and not under the next test.
        compose.onNodeWithText(app.getString(R.string.lyric_share_cancel)).performClick()
        encoder.go.countDown()
        compose.waitUntil(20_000) { encoder.released.get() == 1 }
    }
}
