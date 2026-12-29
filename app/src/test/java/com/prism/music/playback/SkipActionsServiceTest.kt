package com.prism.music.playback

import android.content.pm.PackageInfo
import android.media.session.PlaybackState
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.SessionButton
import kotlinx.coroutines.runBlocking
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
import java.io.File

/**
 * I513 (1.9.2): another app with music controls (a "Dynamic Island", a widget) could only jump 10 seconds, not songs.
 * With a watch's companion app on the phone, Prism pinned its own Previous and Next to the back and forward places, and
 * Media3 then took the standard skip actions off the phone's media session. The session offers them either way now.
 */
@RunWith(RobolectricTestRunner::class)
class SkipActionsServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private var service: ServiceController<PlaybackService>? = null
    private val songs = (0 until 3).map { Song("skip$it", "Skip $it", durationSec = 200) }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun clean() {
        File(app.filesDir, "queue.json").delete()
        File(app.filesDir, "queue-place.json").delete()
        runBlocking { app.container.settings.editNow { it.clear() } }
    }

    @Before fun setUp() = clean()

    @After fun tearDown() {
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        clean()
        idle()
    }

    private fun watchPaired() = shadowOf(app.packageManager).installPackage(
        PackageInfo().apply { packageName = "com.google.android.apps.wear.companion" },
    )

    /** The service on the middle one of three songs: there is one before and one after. */
    private fun started(): PlaybackService {
        val controller = Robolectric.buildService(PlaybackService::class.java).create()
        service = controller
        idle()
        val s = controller.get()
        s.player.setMediaItems(songs.map { it.toMediaItem() }, 1, 30_000)
        idle()
        return s
    }

    private fun PlaybackService.session(): MediaSession = onGetSession(
        MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.example.island", 3, 3, 0, 0, false, android.os.Bundle.EMPTY, true),
    )!!

    private fun Any.call(name: String): Any? {
        var type: Class<*>? = javaClass
        while (type != null) {
            type.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }
                ?.let { it.isAccessible = true; return it.invoke(this) }
            type = type.superclass
        }
        error("no $name in $javaClass")
    }

    private fun Any.field(name: String): Any? {
        var type: Class<*>? = javaClass
        while (type != null) {
            type.declaredFields.firstOrNull { it.name == name }?.let { it.isAccessible = true; return it.get(this) }
            type = type.superclass
        }
        error("no $name in $javaClass")
    }

    /** The actions on the phone's own media session, which other apps read. */
    private fun platformActions(s: PlaybackService): Long {
        val impl = (s.session() as Any).call("getImpl")!!
        val compat = impl.field("sessionLegacyStub")!!.call("getSessionCompat")!!
        return compat.field("impl")!!.call("getPlaybackState")!!.call("getActions") as Long
    }

    private fun assertSkips(s: PlaybackService) {
        val commands = s.session().player.availableCommands
        assertTrue("next command", commands.contains(Player.COMMAND_SEEK_TO_NEXT))
        assertTrue("previous command", commands.contains(Player.COMMAND_SEEK_TO_PREVIOUS))
        val actions = platformActions(s)
        assertEquals("skip to next in $actions", PlaybackState.ACTION_SKIP_TO_NEXT, actions and PlaybackState.ACTION_SKIP_TO_NEXT)
        assertEquals("skip to previous in $actions", PlaybackState.ACTION_SKIP_TO_PREVIOUS, actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS)
    }

    @Test fun otherAppsCanSkipSongsWithAWatchPaired() {
        watchPaired()
        assertSkips(started())
    }

    @Test fun otherAppsCanSkipSongsWithoutAWatch() = assertSkips(started())

    @Test fun ourOwnTenAndThirtySecondButtonsChangeNothingAboutSkippingSongs() {
        watchPaired()
        app.container.settings.setSessionButtons(listOf(SessionButton.BACK_10, SessionButton.AHEAD_30))
        idle()
        assertSkips(started())
    }
}
