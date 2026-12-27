package com.prism.music.playback

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.meta.PairSource
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File

/**
 * I511 (1.9.2): music videos kept playing although "Songs everywhere" had been switched on. A queue made before the
 * switch kept its videos until the songs moved on: the next one is swapped for its song at once now.
 */
@RunWith(RobolectricTestRunner::class)
class SongsEverywhereQueueServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var service: ServiceController<PlaybackService>? = null

    private val playing = Song("sevplaying1", "Playing", durationSec = 200)
    private val video = Song("sevvideo001", "A video", durationSec = 200, isVideo = true)
    private val song = Song("sevsong0001", "Its song", durationSec = 200)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun clean() {
        File(app.filesDir, "queue.json").delete()
        File(app.filesDir, "queue-place.json").delete()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    /** The test phone has a network: offline, a video isn't swapped for a song that would have to stream. */
    private fun online() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        c.network
        shadowOf(cm).networkCallbacks.toList().forEach { it.onCapabilitiesChanged(cm.activeNetwork!!, caps) }
        idle()
        assertTrue(c.network.online.value)
    }

    @Before fun setUp() { clean(); online() }

    @After fun tearDown() {
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        clean()
        idle()
    }

    private fun started(vararg items: androidx.media3.common.MediaItem): PlaybackService {
        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        service = controller
        idle()
        val s = controller.get()
        s.player.setMediaItems(items.toList(), 0, 30_000)
        idle()
        return s
    }

    private fun songsEverywhere() {
        c.settings.setRadioSongsOnly(true)
        c.settings.setSongsEverywhere(true)
        runBlocking { withTimeout(10_000) { c.settings.flow.first { it.radioSongsOnly && it.songsEverywhere } } }
    }

    private fun waitFor(done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done() && System.currentTimeMillis() < until) { idle(); Thread.sleep(20) }
    }

    @Test fun aVideoAlreadyNextComesAsItsSongOnceSwitchedOn() {
        c.plays.learn(video.id, song, PairSource.PLAYLIST)
        val s = started(playing.toMediaItem(), video.toMediaItem())
        assertEquals(video.id, s.player.getMediaItemAt(1).mediaId)
        songsEverywhere()
        waitFor { s.player.getMediaItemAt(1).mediaId == song.id }
        assertEquals(song.id, s.player.getMediaItemAt(1).mediaId)
        assertEquals("the one playing isn't touched", playing.id, s.player.currentMediaItem?.mediaId)
        assertEquals(30_000L, s.player.currentPosition)
    }

    @Test fun aVideoLinedUpOnPurposeStaysAVideo() {
        c.plays.learn(video.id, song, PairSource.PLAYLIST)
        val s = started(playing.toMediaItem(), video.toMediaItem(video.id))
        songsEverywhere()
        repeat(20) { idle(); Thread.sleep(10) }
        assertEquals(video.id, s.player.getMediaItemAt(1).mediaId)
    }
}
