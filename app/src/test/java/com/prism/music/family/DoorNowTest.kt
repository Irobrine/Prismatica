package com.prism.music.family

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.prism.family.FamilyDoor
import com.prism.music.AppContainer
import com.prism.music.closeAfterTest
import com.prism.music.data.RewindCalendar
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.ReleaseEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.ui.components.ArtPalette
import com.prism.music.playback.SavedQueue
import com.prism.music.playback.showsOn
import com.prism.music.widget.Widgets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.Calendar

/** What the family door says about the song, the lyric line and what's new ([DoorNow]). */
@RunWith(RobolectricTestRunner::class)
// The app's own database, read off the main thread as on a phone.
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DoorNowTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val made = lazyOf(AppContainer(app))
    private val c get() = made.value

    private val song = Song("abc12345678", "A Song", listOf(ArtistRef("An Artist", "UC1")), durationSec = 200, thumbnail = "https://example.com/cover.jpg")

    @Before fun clear() {
        DoorNow.forget()
        File(app.filesDir, "queue.json").delete()
        File(app.filesDir, "queue-place.json").delete()
    }

    @After fun close() {
        DoorNow.forget()
        made.closeAfterTest()
    }

    private fun playing(
        song: Song = this.song, playing: Boolean = true, position: Long = 10_000, atTime: Long = SystemClock.elapsedRealtime(),
        liked: Boolean? = false, shuffle: Boolean? = false, repeat: Int? = Player.REPEAT_MODE_OFF, speed: Float = 1f,
    ) = DoorNow.Playing(song, playing, liked, shuffle, repeat, position, song.durationSec * 1000L, atTime, speed)

    private fun answer(arg: String? = null) = DoorNow.now(c, arg)!!

    @Suppress("DEPRECATION")
    private fun Bundle.list(key: String): List<Bundle> = getParcelableArrayList<Bundle>(key).orEmpty()
    private fun Bundle.button(id: String, key: String = FamilyDoor.BUTTONS) = list(key).first { it.getString(FamilyDoor.ID) == id }

    @Suppress("DEPRECATION")
    private fun Bundle.tap() = shadowOf(getParcelable<PendingIntent>(FamilyDoor.TAP)!!)

    private fun changes() = shadowOf(app.contentResolver).notifiedUris.count { it.uri.lastPathSegment == FamilyDoor.NOW }

    @Test fun aPlayingSong() {
        DoorNow.report(app, playing(atTime = 1_000, liked = true, shuffle = true, repeat = Player.REPEAT_MODE_ONE))
        val now = answer()
        assertEquals("A Song", now.getString(FamilyDoor.TITLE))
        assertEquals("An Artist", now.getString(FamilyDoor.SUBTITLE))
        assertTrue(now.getString(FamilyDoor.PICTURE)!!.startsWith("content://"))
        assertTrue(now.getBoolean(FamilyDoor.ACTIVE))
        assertEquals(0, now.getLong(FamilyDoor.START))
        assertEquals(200_000, now.getLong(FamilyDoor.END))
        assertEquals(10_000, now.getLong(FamilyDoor.AT))
        assertEquals(1_000, now.getLong(FamilyDoor.AT_TIME))
        assertEquals(1f, now.getFloat(FamilyDoor.SPEED))
        assertFalse(now.containsKey(FamilyDoor.COLOR))
        assertFalse(now.containsKey(FamilyDoor.LINE))
        assertEquals(listOf("play", "next", "like"), now.list(FamilyDoor.BUTTONS).map { it.getString(FamilyDoor.ID) })
        assertEquals("pause", now.button("play").getString(FamilyDoor.ICON))
        assertTrue(now.button("play").getBoolean(FamilyDoor.ON))
        assertEquals("liked", now.button("like").getString(FamilyDoor.ICON))
        assertTrue(now.button("like").getBoolean(FamilyDoor.ON))
        assertEquals(
            listOf("previous", "shuffle", "repeat", "radio", "queue", "lyrics", "timer"),
            now.list(FamilyDoor.MORE).map { it.getString(FamilyDoor.ID) },
        )
        assertTrue(now.button("shuffle", FamilyDoor.MORE).getBoolean(FamilyDoor.ON))
        assertEquals("repeat_one", now.button("repeat", FamilyDoor.MORE).getString(FamilyDoor.ICON))
    }

    @Test fun pausedStandsStill() {
        DoorNow.report(app, playing(playing = false, atTime = 0))
        SystemClock.sleep(60_000)
        val now = answer()
        assertFalse(now.getBoolean(FamilyDoor.ACTIVE))
        assertEquals(10_000, now.getLong(FamilyDoor.AT))
        assertEquals("play", now.button("play").getString(FamilyDoor.ICON))
        assertFalse(now.button("play").getBoolean(FamilyDoor.ON))
    }

    @Test fun aLiveStreamHasNoEndAndNoRadio() {
        DoorNow.report(app, playing(song.copy(isLive = true, durationSec = 0)).copy(durationMs = 90_000))
        val now = answer()
        assertFalse(now.containsKey(FamilyDoor.END))
        assertFalse(now.list(FamilyDoor.MORE).any { it.getString(FamilyDoor.ID) == "radio" })
    }

    @Test fun anEpisodeHasNoRadioOrLyrics() {
        DoorNow.report(app, playing(song.copy(isEpisode = true)))
        assertEquals(listOf("previous", "shuffle", "repeat", "queue", "timer"), answer().list(FamilyDoor.MORE).map { it.getString(FamilyDoor.ID) })
    }

    @Test fun noSongEverIsAnAnswerWithoutATitle() {
        val now = DoorNow.now(c, null)
        assertTrue(now != null && now.isEmpty)
    }

    @Test fun aColdStartAnswersFromTheSavedQueue() {
        val queue = SavedQueue(listOf(song), 0, 42_000, "Queue")
        File(app.filesDir, "queue.json").writeText(com.prism.music.data.innertube.InnerTube.json.encodeToString(SavedQueue.serializer(), queue))
        runBlocking { c.db.songs().upsert(song.toEntity()); c.db.songs().setLiked(song.id, true, 1) }
        val now = answer()
        assertEquals("A Song", now.getString(FamilyDoor.TITLE))
        assertFalse(now.getBoolean(FamilyDoor.ACTIVE))
        assertEquals(42_000, now.getLong(FamilyDoor.AT))
        assertTrue(now.button("like").getBoolean(FamilyDoor.ON))
        // Shuffle and repeat aren't known before the player is there.
        assertFalse(now.button("shuffle", FamilyDoor.MORE).containsKey(FamilyDoor.ON))
    }

    @Test fun positionAloneSendsNothing() {
        DoorNow.report(app, playing(position = 10_000, atTime = 1_000))
        assertEquals(1, changes())
        DoorNow.report(app, playing(position = 25_000, atTime = 16_000))
        DoorNow.report(app, playing(position = 40_500, atTime = 31_000))
        assertEquals(1, changes())
        // A seek does.
        DoorNow.report(app, playing(position = 120_000, atTime = 32_000))
        assertEquals(2, changes())
    }

    @Test fun whatChangesIsTold() {
        var p = playing(atTime = 1_000)
        DoorNow.report(app, p)
        var expected = 1
        fun told(next: DoorNow.Playing) {
            p = next
            DoorNow.report(app, p)
            assertEquals(next.toString(), ++expected, changes())
        }
        told(p.copy(playing = false))
        told(p.copy(liked = true))
        told(p.copy(speed = 1.5f))
        told(p.copy(shuffle = true))
        told(p.copy(repeat = Player.REPEAT_MODE_ALL))
        told(p.copy(positionMs = 100_000))
        told(p.copy(song = song.copy(id = "other123456")))
        DoorNow.report(app, p)
        assertEquals(expected, changes())
    }

    private class OneSong(
        private val item: MediaItem, private val phase: Int = Player.STATE_READY,
        private val held: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE, private val wanted: Boolean = true,
    ) : SimpleBasePlayer(Looper.getMainLooper()) {
        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setPlaylist(listOf(MediaItemData.Builder("one").setMediaItem(item).setDurationUs(200_000_000).build()))
            .setContentPositionMs(5_000)
            .setShuffleModeEnabled(true)
            .setPlaybackState(phase)
            .setPlayWhenReady(wanted, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(held)
            .build()
    }

    /** I542: a song a call (or Android) holds back was told as loading, for as long as that lasted. */
    @Test fun aSongHeldBackIsPausedNotLoading() {
        val item = MediaItem.Builder().setMediaId(song.id).build()
        val call = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        fun told(player: Player, song: Song = this.song): Bundle { DoorNow.seen(app, player, song, player.showsOn, liked = false); return answer() }
        assertTrue("playing", told(OneSong(item)).getBoolean(FamilyDoor.ACTIVE))
        assertFalse("a call in between", told(OneSong(item, held = call)).getBoolean(FamilyDoor.ACTIVE))
        assertFalse("while it loads too", told(OneSong(item, Player.STATE_BUFFERING, call)).getBoolean(FamilyDoor.ACTIVE))
        val loading = told(OneSong(item, Player.STATE_BUFFERING))
        assertTrue("really loading", loading.getBoolean(FamilyDoor.ACTIVE))
        assertEquals(0f, loading.getFloat(FamilyDoor.SPEED), 0f)
        assertTrue("the finger on the bar", told(OneSong(item, held = Player.PLAYBACK_SUPPRESSION_REASON_SCRUBBING)).getBoolean(FamilyDoor.ACTIVE))
        assertFalse("over", told(OneSong(item, Player.STATE_ENDED)).getBoolean(FamilyDoor.ACTIVE))
        // Refused for good, Media3 pauses it. The song picked is shown all the same.
        val before = changes()
        val refused = told(OneSong(item, wanted = false), song.copy(id = "picked12345", title = "Picked"))
        assertFalse("refused", refused.getBoolean(FamilyDoor.ACTIVE))
        assertEquals("Picked", refused.getString(FamilyDoor.TITLE))
        assertEquals("told at once", before + 1, changes())
    }

    /** Audit B9: the launcher counts the place on by the speed, and ran ahead while the song was loading. */
    @Test fun thePlaceStandsStillWhileTheSongLoads() {
        val item = MediaItem.Builder().setMediaId(song.id).build()
        DoorNow.seen(app, OneSong(item, Player.STATE_BUFFERING), song, playing = true, liked = false)
        assertTrue("still on", answer().getBoolean(FamilyDoor.ACTIVE))
        assertEquals(0f, answer().getFloat(FamilyDoor.SPEED), 0f)
        DoorNow.seen(app, OneSong(item), song, playing = true, liked = false)
        assertEquals(1f, answer().getFloat(FamilyDoor.SPEED), 0f)
    }

    @Test fun thePlayerIsReadAndAClearedQueueKeepsTheSong() {
        val player = OneSong(MediaItem.Builder().setMediaId(song.id).build())
        DoorNow.seen(app, player, song, playing = true, liked = false)
        assertEquals(5_000, answer().getLong(FamilyDoor.AT))
        assertEquals(200_000, answer().getLong(FamilyDoor.END))
        assertTrue(answer().button("shuffle", FamilyDoor.MORE).getBoolean(FamilyDoor.ON))
        DoorNow.seen(app, player, null, playing = false, liked = false)
        assertEquals("A Song", answer().getString(FamilyDoor.TITLE))
        assertFalse(answer().getBoolean(FamilyDoor.ACTIVE))
    }

    @Test fun tapsAreImmutableAndDistinct() {
        DoorNow.report(app, playing())
        val now = answer()
        val taps = (listOf(now) + now.list(FamilyDoor.BUTTONS) + now.list(FamilyDoor.MORE)).map { it.tap() }
        assertTrue(taps.all { it.flags and PendingIntent.FLAG_IMMUTABLE != 0 })
        val codes = taps.map { it.requestCode }
        assertEquals(codes.size, codes.toSet().size)
        assertTrue(codes.all { it > 5 })
        assertTrue(taps.all { it.savedIntent.component != null })
        assertEquals("prism://player", now.tap().savedIntent.dataString)
        assertEquals("prism://player?open=lyrics", now.button("lyrics", FamilyDoor.MORE).tap().savedIntent.dataString)
        assertEquals(Widgets.ACTION_PLAY, now.button("play").tap().savedIntent.action)
    }

    @Test fun likeWithoutAServiceIsToldAtOnce() {
        DoorNow.report(app, playing())
        DoorNow.liked(app, song.id, true)
        assertTrue(answer().button("like").getBoolean(FamilyDoor.ON))
        assertEquals(2, changes())
    }

    @Test fun theReceiverKnowsTheDoorsActions() {
        // Each one the door sends must be handled: an action the receiver doesn't know does nothing.
        val receiver = File("src/main/java/com/prism/music/widget/Widgets.kt").readText()
        for (action in listOf("ACTION_SHUFFLE", "ACTION_REPEAT", "ACTION_RADIO")) assertTrue(action, "Widgets.$action ->" in receiver)
    }

    @Test fun theCoversPageColorOnceItIsWorkedOut() {
        DoorNow.report(app, playing())
        DoorNow.palette(app, "https://example.com/other.jpg", ArtPalette(Color.Red, Color.Red))
        assertFalse(answer().containsKey(FamilyDoor.COLOR))
        assertEquals(1, changes())
        assertFalse(answer().containsKey(FamilyDoor.COLOR_LIGHT))
        DoorNow.palette(app, song.thumbnail!!, ArtPalette(Color.Red, Color.Red))
        assertEquals(255, android.graphics.Color.alpha(answer().getInt(FamilyDoor.COLOR)))
        // Each readable on its own page, and not the same one.
        val (dark, light) = listOf(FamilyDoor.COLOR, FamilyDoor.COLOR_LIGHT).map { Color(answer().getInt(it)) }
        assertTrue(com.prism.music.ui.theme.contrastRatio(dark, Color.Black) >= 4.5f)
        assertTrue(com.prism.music.ui.theme.contrastRatio(light, Color.White) >= 4.5f)
        assertTrue(dark != light)
        assertEquals(2, changes())
        // The same cover worked out again says nothing new.
        DoorNow.palette(app, song.thumbnail!!, ArtPalette(Color.Red, Color.Red))
        assertEquals(2, changes())
    }

    private fun lyrics(lrc: String) = runBlocking { c.lyrics.saveUserLyrics(song, lrc) }

    private fun lineAt(position: Long): Bundle {
        DoorNow.report(app, playing(playing = false, position = position))
        return answer(FamilyDoor.ARG_LINE)
    }

    private val lrc = "[00:10.00]First line\n[00:20.00]Second line\n[00:30.00]Third line"

    @Test fun theLineBeingSung() {
        lyrics(lrc)
        val before = lineAt(4_000)
        assertNull(before.getString(FamilyDoor.LINE))
        assertEquals(10_000, before.getLong(FamilyDoor.NEXT_LINE_AT))
        val first = lineAt(10_000)
        assertEquals("First line", first.getString(FamilyDoor.LINE))
        assertEquals(20_000, first.getLong(FamilyDoor.NEXT_LINE_AT))
        val after = lineAt(31_000)
        assertEquals("Third line", after.getString(FamilyDoor.LINE))
        // Only asked for, only then.
        assertNull(answer().getString(FamilyDoor.LINE))
    }

    @Test fun theListenersOffsetMovesTheLine() {
        lyrics(lrc)
        c.lyricOffsets.edit().putLong(song.id, 2_000).commit()
        val early = lineAt(18_500)
        assertEquals("Second line", early.getString(FamilyDoor.LINE))
        // On the position's scale: the third line, at 30 s in the lyrics, is due at 28 s of the song.
        assertEquals(28_000, early.getLong(FamilyDoor.NEXT_LINE_AT))
    }

    @Test fun noSyncedLyricsNoLine() {
        val none = lineAt(15_000)
        assertFalse(none.containsKey(FamilyDoor.LINE))
        assertFalse(none.containsKey(FamilyDoor.NEXT_LINE_AT))
        lyrics("Just words\nwith no times")
        val plain = lineAt(15_000)
        assertFalse(plain.containsKey(FamilyDoor.LINE))
        assertFalse(plain.containsKey(FamilyDoor.NEXT_LINE_AT))
    }

    private fun Bundle.lines() = getStringArray(FamilyDoor.LINES)?.toList()
    private fun Bundle.times() = getLongArray(FamilyDoor.LINE_TIMES)?.toList()

    @Test fun allTheLinesWhenAskedForThem() {
        lyrics(lrc)
        c.lyricOffsets.edit().putLong(song.id, 2_000).commit()
        DoorNow.report(app, playing(position = 18_500))
        for (arg in listOf(null, FamilyDoor.ARG_LINE)) assertFalse(answer(arg).containsKey(FamilyDoor.LINES))
        val all = answer(FamilyDoor.ARG_LINES)
        // The break before the singing and the one after it are entries too.
        assertEquals(listOf("", "First line", "Second line", "Third line", ""), all.lines())
        // On the position's scale, as the line's next change is.
        assertEquals(listOf(-2_000L, 8_000L, 18_000L, 28_000L), all.times()!!.dropLast(1))
        assertFalse(all.containsKey(FamilyDoor.LINE))
        val both = answer("line lines")
        assertEquals("Second line", both.getString(FamilyDoor.LINE))
        assertEquals(all.lines(), both.lines())
    }

    @Test fun lyricsWithoutTimesHaveOnlyTheirLines() {
        DoorNow.report(app, playing())
        assertNull(answer(FamilyDoor.ARG_LINES).lines())
        lyrics("Just words\n\nwith no times")
        val plain = answer(FamilyDoor.ARG_LINES)
        assertEquals(listOf("Just words", "", "with no times"), plain.lines())
        assertNull(plain.times())
    }

    @Test fun lyricsWithoutTimesAreToldOnceToWhoShowsThemAll() {
        online()
        val services = Services("Just words\nwith no times")
        DoorNow.report(app, playing())
        assertNull(answer(FamilyDoor.ARG_LINES).lines())
        until("told") { changes() == 2 }
        // Asked again for being told: that's the end of it.
        repeat(3) { assertEquals(2, answer(FamilyDoor.ARG_LINES).lines()!!.size); Thread.sleep(30) }
        assertEquals(1, services.asked.size)
        assertEquals(2, changes())
    }

    @Test fun lyricsWithoutTimesAreNoNewsForTheLineAlone() {
        online()
        val services = Services("Just words\nwith no times")
        askedWhilePlaying()
        until("asked") { services.asked.size == 1 }
        Thread.sleep(300)
        assertEquals(1, changes())
    }

    @Test fun otherLyricsOrAnotherTimingAreToldToWhoShowsThemAll() {
        lyrics(lrc)
        DoorNow.watch(c)
        DoorNow.report(app, playing())
        // Nobody shows them: nothing to tell.
        lyrics(lrc.replace("Third", "Last"))
        Thread.sleep(700)
        assertEquals(1, changes())
        fun last() = answer(FamilyDoor.ARG_LINES).lines()!!.last { it.isNotEmpty() }
        assertEquals("Last line", last())
        lyrics(lrc)
        until("other words") { changes() == 2 }
        assertEquals("Third line", last())
        c.settings.setLyricsOffsetMs(500)
        until("another timing") { changes() == 3 }
        assertEquals(9_500L, answer(FamilyDoor.ARG_LINES).times()!![1])
        // The same again, or another song's: nothing new.
        lyrics(lrc)
        runBlocking { c.lyrics.saveUserLyrics(song.copy(id = "another1234"), lrc) }
        Thread.sleep(700)
        assertEquals(3, changes())
        // (The settings are shared with the other tests.)
        c.settings.setLyricsOffsetMs(0)
        until("as it was") { changes() == 4 }
    }

    @Test fun whenTheSleepTimerStopsTheMusic() {
        DoorNow.watch(c)
        DoorNow.report(app, playing())
        assertFalse(answer().containsKey(FamilyDoor.STOPS_AT))
        shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(100)
        c.player.setSleepTimer(10)
        until("set: told") { changes() == 2 }
        val left = answer().getLong(FamilyDoor.STOPS_AT) - SystemClock.elapsedRealtime()
        assertTrue("$left", left in 500_000..600_000)
        c.player.setSleepTimer(0)
        until("off: told") { changes() == 3 }
        assertFalse(answer().containsKey(FamilyDoor.STOPS_AT))
        // After a song there's no time to give.
        c.player.setSleepEndOfSong(true)
        assertFalse(answer().containsKey(FamilyDoor.STOPS_AT))
    }

    /** Lyrics found by asking the services, [delayed] until told: how often they were asked, and for what. */
    private inner class Services(private val lrc: String?, private val gate: CompletableDeferred<Unit> = CompletableDeferred(Unit)) {
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())

        init {
            DoorNow.findLyrics = { c, song ->
                asked += song.id
                gate.await()
                if (lrc != null) c.lyrics.saveUserLyrics(song, lrc)
                c.lyrics.savedOnly(song)
            }
        }
    }

    private fun until(what: String, met: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!met()) { if (System.currentTimeMillis() > end) throw AssertionError("Not in time: $what"); Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
    }

    private fun askedWhilePlaying(song: Song = this.song): Bundle {
        DoorNow.report(app, playing(song, position = 15_000))
        return answer(FamilyDoor.ARG_LINE)
    }

    private fun online(metered: Boolean = false) {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (!metered) shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        // The container is there already: told as Android tells it.
        shadowOf(cm).networkCallbacks.toList().forEach { it.onCapabilitiesChanged(cm.activeNetwork!!, caps) }
        assertTrue("online for the test", c.network.online.value)
        assertEquals(metered, c.network.metered.value)
    }

    @Test fun lyricsNotOnThePhoneAreLookedUpAndTold() {
        online()
        val gate = CompletableDeferred<Unit>()
        val services = Services(lrc, gate)
        // Answered at once, without a line.
        assertNull(askedWhilePlaying().getString(FamilyDoor.LINE))
        until("asked") { services.asked.size == 1 }
        // Asked about again while they're looked up: not a second time.
        repeat(3) { answer(FamilyDoor.ARG_LINE) }
        val before = changes()
        gate.complete(Unit)
        until("told") { changes() > before }
        assertEquals("First line", answer(FamilyDoor.ARG_LINE).getString(FamilyDoor.LINE))
        assertEquals(listOf(song.id), services.asked)
        // And the next song's.
        val next = song.copy(id = "next1234567", title = "Next")
        askedWhilePlaying(next)
        until("the next song asked") { services.asked.size == 2 }
        assertEquals(next.id, services.asked[1])
    }

    @Test fun aSongWithoutLyricsIsAskedAboutOnce() {
        online()
        val services = Services(null)
        askedWhilePlaying()
        until("asked") { services.asked.size == 1 }
        val before = changes()
        repeat(3) { answer(FamilyDoor.ARG_LINE); Thread.sleep(30) }
        assertEquals(1, services.asked.size)
        assertEquals("nothing new to tell", before, changes())
    }

    @Test fun lyricsAreNotLookedUpUnasked() {
        online()
        val services = Services(lrc)
        // The line wasn't asked for, the song stands still, or it's an episode or a live stream.
        DoorNow.report(app, playing()); answer()
        lineAt(15_000)
        askedWhilePlaying(song.copy(id = "episode1234", isEpisode = true))
        askedWhilePlaying(song.copy(id = "live1234567", isLive = true))
        // Already on the phone.
        lyrics(lrc)
        assertEquals("First line", askedWhilePlaying().getString(FamilyDoor.LINE))
        Thread.sleep(100)
        assertEquals(emptyList<String>(), services.asked.toList())
    }

    @Test fun onMobileDataLyricsKeepToTheSetting() {
        online(metered = true)
        val services = Services(lrc)
        c.settings.setLyricsOnMobileData(false)
        until("setting") { !c.settings.current.lyrics.onMobileData }
        askedWhilePlaying()
        Thread.sleep(100)
        assertEquals(0, services.asked.size)
        c.settings.setLyricsOnMobileData(true)
        until("setting") { c.settings.current.lyrics.onMobileData }
        answer(FamilyDoor.ARG_LINE)
        until("asked") { services.asked.size == 1 }
    }

    private fun items() = DoorNow.news(c)!!.list(FamilyDoor.ITEMS)

    private fun release(artistId: String, seenAt: Long = System.currentTimeMillis()): ReleaseEntity {
        val year = Calendar.getInstance().get(Calendar.YEAR)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        return ReleaseEntity("MPREb_$artistId", artistId, "An Artist", "New One", "Single", year, today, null, null, seenAt, false)
    }

    @Test fun nothingNewIsAnEmptyList() {
        assertTrue(items().isEmpty())
        // By an artist the listener doesn't follow.
        runBlocking { c.db.releases().insertAll(listOf(release("UC2"))) }
        assertTrue(items().isEmpty())
    }

    @Test fun aFollowedArtistsReleaseUntilThePageIsSeen() {
        c.artistPrefs.favorites.value = listOf(com.prism.music.data.FavoriteArtist("UC1", "An Artist"))
        runBlocking { c.db.releases().insertAll(listOf(release("UC1", System.currentTimeMillis() - 1_000))) }
        val item = items().single()
        assertEquals("releases", item.getString(FamilyDoor.ID))
        assertEquals("New One", item.getString(FamilyDoor.SUBTITLE))
        assertTrue(item.getString(FamilyDoor.TITLE)!!.contains("An Artist"))
        assertEquals("prism://releases", item.tap().savedIntent.dataString)
        assertTrue(item.tap().flags and PendingIntent.FLAG_IMMUTABLE != 0)
        c.releaseRadar.pageSeen()
        assertTrue(items().isEmpty())
    }

    @Test fun thisYearsRewindUntilItIsWatched() {
        val now = System.currentTimeMillis()
        val year = RewindCalendar.yearOf(now)
        val (from, _) = RewindCalendar.bounds(year)
        runBlocking {
            c.db.songs().upsert(song.toEntity())
            repeat(20) { c.db.plays().insert(PlayEventEntity(songId = song.id, timestamp = from + 3_600_000L * (it + 1), playedMs = 180_000)) }
        }
        // Debug builds open the Rewind early, which is what lets this run on any date.
        assertTrue(c.rewind.isOpen(year))
        val item = items().single()
        assertEquals("rewind", item.getString(FamilyDoor.ID))
        assertEquals("prism://rewind/$year", item.tap().savedIntent.dataString)
        c.rewind.opened(year)
        assertTrue(items().isEmpty())
    }
}
