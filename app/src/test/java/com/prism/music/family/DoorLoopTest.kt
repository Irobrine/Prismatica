package com.prism.music.family

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.media3.common.Player
import com.prism.family.FamilyDoor
import com.prism.music.AppContainer
import com.prism.music.closeAfterTest
import com.prism.music.data.canvas.Bars
import com.prism.music.data.canvas.CanvasArtwork
import com.prism.music.data.canvas.LoopWriter
import com.prism.music.data.canvas.VideoClip
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** When the family door looks for the playing song's moving cover, when it fetches one, and when it's gone again ([DoorLoop]). */
@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DoorLoopTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val made = lazyOf(AppContainer(app))
    private val c get() = made.value
    private val a = Song("abc12345678", "A Song", listOf(ArtistRef("An Artist", "UC1")), durationSec = 200)
    private val b = a.copy(id = "def12345678", title = "Another")

    /** Each search: the song and whether the network might be used. What it finds: [onPhone], [onNet]. */
    private val searches = CopyOnWriteArrayList<Pair<String, Boolean>>()
    @Volatile private var onPhone: DoorLoop.Made? = null
    @Volatile private var onNet: DoorLoop.Made? = null
    @Volatile private var fails = false
    @Volatile private var gate = CountDownLatch(0)
    private val found = DoorLoop.Made(floatArrayOf(0f, 0.125f, 1f, 0.875f), 0.3f, "test")

    @Before fun set() {
        DoorNow.forget()
        DoorLoop.make = { _, song, net, into ->
            searches += song.id to net
            gate.await()
            if (fails) error("no")
            (if (net) onNet else onPhone)?.also { into.writeText("loop of ${song.id}") }
        }
        online()
        c.settings.setCanvasEnabled(true)
        until("canvas on") { c.settings.current.behavior.canvas.enabled }
    }

    @After fun close() {
        gate.countDown()
        listOf<() -> Unit>({ c.settings.setPerformanceMode(false) }, { c.settings.setDataSaver(false) }, { c.settings.setCanvasEnabled(true) }).forEach { it() }
        until("settings back") { c.settings.current.let { !it.performanceMode && !it.dataSaver && it.behavior.canvas.enabled } }
        c.canvas.setHidden(a.id, false)
        DoorNow.forget()
        made.closeAfterTest()
    }

    private fun until(what: String, met: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!met()) { if (System.currentTimeMillis() > end) throw AssertionError("Not in time: $what"); Thread.sleep(5); shadowOf(Looper.getMainLooper()).idle() }
    }

    /** Long enough for a search that shouldn't be there to show up. */
    private fun quiet() { Thread.sleep(150); shadowOf(Looper.getMainLooper()).idle() }

    private fun online(metered: Boolean = false) {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (!metered) shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(cm).networkCallbacks.toList().forEach { it.onCapabilitiesChanged(cm.activeNetwork!!, caps) }
        assertEquals(metered, c.network.metered.value)
    }

    private fun play(song: Song = a, playing: Boolean = true, video: String? = null) = DoorNow.report(
        app, DoorNow.Playing(song, playing, false, false, Player.REPEAT_MODE_OFF, 10_000, 200_000, SystemClock.elapsedRealtime(), 1f, video),
    )

    private fun pass(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
    private fun ask(arg: String? = "line loop"): Bundle = DoorNow.now(c, arg)!!
    private fun Bundle.loop() = getString(FamilyDoor.LOOP)
    private fun changes() = shadowOf(app.contentResolver).notifiedUris.count { it.uri.lastPathSegment == FamilyDoor.NOW }
    private fun files() = c.canvasStore.doorLoops.listFiles()?.toList().orEmpty()

    /** The song on for ten seconds and its loop fetched. */
    private fun fetched(): String {
        onNet = found
        play(); pass(10_000)
        assertNull(ask().loop())
        until("a loop") { ask().loop() != null }
        return ask().loop()!!
    }

    @Test fun onlyTheWordLoopStartsAnything() {
        onPhone = found; onNet = found
        play(); pass(10_000)
        for (arg in listOf(null, "", "line", "lines", "line lines", "loops")) assertNull(ask(arg).loop())
        quiet()
        assertEquals(emptyList<Pair<String, Boolean>>(), searches.toList())
        ask()
        until("a loop") { ask().loop() != null }
        // And only an answer asked with it has the names.
        for (key in listOf(FamilyDoor.LOOP, FamilyDoor.LOOP_BOX, FamilyDoor.LOOP_X)) assertFalse(key, ask("line").containsKey(key))
    }

    @Test fun whatIsOnThePhoneIsGivenAndToldOnceWithoutTheNetwork() {
        onPhone = found
        play(); pass(500)
        val before = changes()
        assertNull("the first answer doesn't wait", ask().loop())
        until("told") { changes() > before }
        val answer = ask()
        assertTrue(answer.loop()!!.startsWith("content://${app.packageName}.family/loop/"))
        assertEquals(listOf(0f, 0.125f, 1f, 0.875f), answer.getFloatArray(FamilyDoor.LOOP_BOX)!!.toList())
        assertEquals(0.3f, answer.getFloat(FamilyDoor.LOOP_X), 0f)
        assertEquals("loop of ${a.id}", DoorLoop.file(answer.loop()!!.substringAfterLast('/'))!!.readText())
        pass(10_000)
        repeat(5) { assertEquals(answer.loop(), ask().loop()) }
        quiet()
        assertEquals(listOf(a.id to false), searches.toList())
        assertEquals("told once", before + 1, changes())
    }

    @Test fun aCoverWithoutBarsHasNoBox() {
        onPhone = DoorLoop.Made(null, null, "test")
        play(); ask()
        until("a loop") { ask().loop() != null }
        assertFalse(ask().containsKey(FamilyDoor.LOOP_BOX))
        assertFalse(ask().containsKey(FamilyDoor.LOOP_X))
    }

    @Test fun oneIsFetchedOnlyOnceTheSongHasBeenOnForThreeSeconds() {
        onNet = found
        play(); ask()
        until("looked on the phone") { searches.size == 1 }
        pass(2_000); ask(); quiet()
        assertEquals(listOf(a.id to false), searches.toList())
        pass(1_500); ask()
        until("a loop") { ask().loop() != null }
        assertEquals(listOf(a.id to false, a.id to true), searches.toList())
    }

    @Test fun nothingFoundOrAFailureIsRememberedAndNotTold() {
        for (failing in listOf(false, true)) {
            fails = failing; searches.clear()
            val song = if (failing) b else a
            play(song); pass(10_000)
            val before = changes()
            ask()
            until("both searches") { searches.size == 2 }
            repeat(20) { ask(); Thread.sleep(5) }
            quiet()
            assertEquals("failing: $failing", listOf(song.id to false, song.id to true), searches.toList())
            assertEquals("never told of nothing", before, changes())
            assertEquals(emptyList<File>(), files())
        }
    }

    @Test fun aSongThatComesUpAgainIsTriedAgain() {
        play(a); pass(10_000); ask(); until("a") { searches.size == 2 }
        play(b); pass(10_000); ask(); until("b") { searches.size == 4 }
        play(a); pass(1_000); ask(); until("a, looked at") { searches.size == 5 }
        pass(3_000); ask(); until("a, fetched") { searches.size == 6 }
        assertEquals(listOf(a.id, a.id, b.id, b.id, a.id, a.id), searches.map { it.first })
    }

    @Test fun nothingIsFetchedWhilePausedOrWhereItMayNot() {
        val power = shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        play(playing = false); pass(10_000); ask()
        until("looked on the phone") { searches.size == 1 }
        play(); pass(10_000)
        power.setIsPowerSaveMode(true); ask(); quiet()
        power.setIsPowerSaveMode(false); online(metered = true); ask(); quiet()
        online(); c.settings.setDataSaver(true); until("saver") { c.settings.current.dataSaver }; ask(); quiet()
        assertEquals(listOf(a.id to false), searches.toList())
        // None of that was the one try: it's fetched once it may be.
        c.settings.setDataSaver(false); until("saver off") { !c.settings.current.dataSaver }; ask()
        until("fetched") { searches.size == 2 }
        assertEquals(a.id to true, searches.last())
    }

    @Test fun mobileDataOnlyWhereLoopsAreAllowedThere() {
        online(metered = true)
        c.settings.setCanvasVideosOnCellular(true); until("allowed") { c.settings.current.behavior.canvas.videosOnCellular }
        try {
            fetched()
        } finally {
            c.settings.setCanvasVideosOnCellular(false); until("back") { !c.settings.current.behavior.canvas.videosOnCellular }
        }
    }

    @Test fun noLoopWithCanvasOffPerformanceModeOrAVideoOrSomethingThatIsNoSong() {
        onPhone = found; onNet = found
        for ((what, on, off) in listOf(
            Triple("Canvas off", { c.settings.setCanvasEnabled(false) }, { c.settings.setCanvasEnabled(true) }),
            Triple("Performance mode", { c.settings.setPerformanceMode(true) }, { c.settings.setPerformanceMode(false) }),
        )) {
            on(); until(what) { !c.settings.current.behavior.canvas.enabled }
            play(); pass(10_000); assertNull(what, ask().loop()); quiet(); assertNull(what, ask().loop())
            off(); until("$what, back") { c.settings.current.behavior.canvas.enabled }
        }
        play(video = "video123456"); pass(10_000); ask(); quiet()
        play(b.copy(isEpisode = true)); pass(10_000); ask(); quiet()
        assertEquals(emptyList<Pair<String, Boolean>>(), searches.toList())
    }

    @Test fun theNextSongTakesItAwayWithItsFile() {
        val address = fetched()
        val name = address.substringAfterLast('/')
        assertNotNull(DoorLoop.file(name))
        play(b)
        assertNull("the old address opens nothing", DoorLoop.file(name))
        assertEquals(emptyList<File>(), files())
        pass(5_000)
        ask(); until("a loop for the next") { ask().loop() != null }
        assertNotEquals("no address twice", address, ask().loop())
        assertEquals(1, files().size)
    }

    @Test fun aSwitchTakesItAwayAndSaysSo() {
        DoorLoop.watch(c)
        val name = fetched().substringAfterLast('/')
        val before = changes()
        c.canvas.setHidden(a.id, true)
        until("told") { changes() > before }
        assertNull(DoorLoop.file(name))
        assertEquals(emptyList<File>(), files())
        // Another choice is another look.
        until("a loop again") { ask().loop() != null }
        assertNotEquals(name, ask().loop()!!.substringAfterLast('/'))
    }

    @Test fun aSongSkippedWhileSearchingLeavesNothingBehind() {
        gate = CountDownLatch(1); onPhone = found
        play(); ask()
        until("searching") { searches.size == 1 }
        val asked = System.nanoTime()
        ask()
        assertTrue("an answer never waits for a search", System.nanoTime() - asked < 1_000_000_000)
        play(b)
        val before = changes()
        gate.countDown(); quiet()
        assertEquals("nothing told of the old song's", before, changes())
        assertEquals(emptyList<File>(), files())
    }

    @Test fun aClearedCacheStartsOver() {
        val name = fetched().substringAfterLast('/')
        c.canvasStore.clearRecent()
        assertNull(DoorLoop.file(name))
        ask(); until("again") { ask().loop() != null }
        assertNotEquals(name, ask().loop()!!.substringAfterLast('/'))
    }

    /** The seconds of a kept Prism Canvas file that are its loop: 60 frames of 40 ms, a key frame every 20. */
    @Test fun aKeptClipIsCutToItsLoop() {
        val kept = File(javaClass.classLoader!!.getResource("canvas-loops/plain.mp4")!!.toURI())
        val into = File.createTempFile("loop", ".mp4").apply { deleteOnExit() }
        val clip = VideoClip("video123456", startMs = 60_800, endMs = 61_600, height = 720, cropX = 0.25f, bars = Bars(top = 0.1f, bottom = 0.2f), fileStartMs = 60_000)
        val got = DoorLoop.fileOf(c, CanvasArtwork("file://${kept.path}#60800-61600", clip = clip), net = false, into) { true }
        assertEquals(listOf(0f, 0.1f, 1f, 0.8f), got.box!!.toList())
        assertEquals(0.25f, got.x!!, 0f)
        val loop = LoopWriter.read(into)
        assertEquals("starts at its key frame, and is listed for ten minutes", 0L, loop.samples.first().pts)
        assertTrue("${loop.samples.size}", loop.us(loop.samples.last().pts) in 598_000_000L..600_000_000L)
        // Without bars the whole frame counts.
        assertNull(DoorLoop.fileOf(c, CanvasArtwork("file://${kept.path}#0-2400", clip = clip.copy(startMs = 60_000, endMs = 62_400, bars = Bars.NONE)), net = false, into) { true }.box)
    }

    @Test fun aCoverThatIsNotOnThePhoneIsNoLoopWithoutTheNetwork() {
        val into = File.createTempFile("loop", ".mp4").apply { deleteOnExit() }
        assertThrows(java.io.IOException::class.java) {
            DoorLoop.fileOf(c, CanvasArtwork("https://covers.example/a.mp4", fallbackUrl = "https://covers.example/a.m3u8"), net = false, into) { true }
        }
        assertFalse(File(into.path + ".whole").exists())
    }

    @Test fun filesLeftBehindGoAtTheStart() {
        val left = File(c.canvasStore.doorLoops.apply { mkdirs() }, "old.mp4").apply { writeText("x") }
        DoorLoop.watch(c)
        assertFalse(left.exists())
        assertNull(DoorLoop.file("old"))
    }
}
