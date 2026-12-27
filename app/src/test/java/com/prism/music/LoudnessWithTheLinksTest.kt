package com.prism.music

import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.Song
import com.prism.music.playback.PlaybackService
import com.prism.music.playback.PlaybackServices
import com.prism.music.playback.toMediaItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * #904: "the first second plays at its normal volume, then it adjusts". A song never played before had its loudness from a
 * request of its own, which came back after its sound had started. The answer with its links has the figure too.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class LoudnessWithTheLinksTest {
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container
    private var running: ServiceController<PlaybackService>? = null
    private var yt: StreamFakeYouTube? = null

    private fun pass(ms: Long = 20) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms)); Thread.sleep(2) }
    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.nanoTime() + 30_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what" }; pass() }
    }

    @After fun tearDown() {
        yt?.close()
        running?.let { runCatching { it.destroy() } }; running = null
        PlaybackServices.running = null
        pass()
        c.loudness.edit().clear().commit()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    @Test fun theLinksAnswerTellsIt() {
        val fake = StreamFakeYouTube(ApplicationProvider.getApplicationContext(), account = false).also { yt = it }
        fake.loudnessDb = 5.25f
        val told = ArrayList<Pair<String, Float>>()
        fake.streams.heardLoudness = { id, db -> told += id to db }
        fake.streams.resolve("loudsong001")
        assertEquals(listOf("loudsong001" to 5.25f), told)
    }

    @Test fun anAnswerWithoutOneTellsNothing() {
        val fake = StreamFakeYouTube(ApplicationProvider.getApplicationContext(), account = false).also { yt = it }
        val told = ArrayList<String>()
        fake.streams.heardLoudness = { id, _ -> told += id }
        fake.streams.resolve("plainsong01")
        assertEquals(emptyList<String>(), told)
    }

    /** The playing song's own gain changes at once, before any sound; another song's figure is only kept. */
    @Test fun theSongAboutToSoundTakesIt() {
        c.settings.setNormalize(true)
        soon("the setting") { c.settings.current.normalize }
        val s = Robolectric.buildService(PlaybackService::class.java).create().also { running = it }.get()
        pass()
        val song = Song("local:first904", "Never played", durationSec = 200)
        s.player.setMediaItem(song.toMediaItem().buildUpon().setUri("file:///not/here/first904.m4a").build())
        s.player.prepare()
        repeat(10) { pass() }
        assertEquals("nothing known yet", 0f, c.nerdStats.value.normalizationGainDb, 0f)
        c.noteLoudness("local:other904", 9f)
        repeat(5) { pass() }
        assertEquals("another song's isn't its own", 0f, c.nerdStats.value.normalizationGainDb, 0f)
        c.noteLoudness(song.id, 5f)
        soon("the gain") { c.nerdStats.value.normalizationGainDb == -5f }
        assertEquals(5f, c.loudness.getFloat(song.id, 0f))
    }
}
