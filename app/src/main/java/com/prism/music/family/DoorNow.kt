package com.prism.music.family

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.media3.common.Player
import com.prism.family.FamilyDoor
import com.prism.music.AppContainer
import com.prism.music.PrismActivity
import com.prism.music.R
import com.prism.music.data.PlaylistCovers
import com.prism.music.data.RewindCalendar
import com.prism.music.data.SongVersions
import com.prism.music.data.StoryParts
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.hiRes
import com.prism.music.data.model.Song
import com.prism.music.playback.ArtworkProvider
import com.prism.music.playback.lyricShiftOf
import com.prism.music.playback.savedResumption
import com.prism.music.playback.videoModeId
import com.prism.music.tr
import com.prism.music.ui.components.ArtPalette
import com.prism.music.ui.floating.FloatingLyricsRules
import com.prism.music.ui.theme.readableOn
import com.prism.music.widget.WidgetActionReceiver
import com.prism.music.widget.Widgets
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** What's playing and what's new, for the family door ([MusicDoor]). */
object DoorNow {
    /** The song as the playback service last had it, values only. Null: not known (leave it out). */
    internal data class Playing(
        val song: Song,
        val playing: Boolean,
        val liked: Boolean?,
        val shuffle: Boolean?,
        val repeat: Int?,
        val positionMs: Long?,
        val durationMs: Long?,
        /** `SystemClock.elapsedRealtime` when [positionMs] was read. */
        val atTime: Long,
        val speed: Float = 1f,
        /** The video playing in the song's place, which moves its lyrics. */
        val videoId: String? = null,
    )

    @Volatile private var current: Playing? = null
    /** What callers were last told about: a change is measured from this, so a slow drift adds up to one. */
    @Volatile private var told: Playing? = null

    /** The song whose lyrics were last looked up for the door: once a song, however often it's asked about. */
    private val lookedUp = AtomicReference<String?>(null)

    /** Lyrics for a song with none on the phone, saved there as they're found (tests put their own in). */
    @Volatile internal var findLyrics: suspend (AppContainer, Song) -> Lyrics? = { c, song -> c.lyrics.auto(song) }

    /** The song whose whole lyrics someone asked for, and what the last answer said of them (null: that there are none). */
    private class Shown(val songId: String, val words: DoorWords?)
    @Volatile private var shown: Shown? = null
    private val showing = Any()

    /** A cover's page colors, on a dark and on a light page. */
    private data class PageColors(val dark: Int, val light: Int)

    /** Page colors the app has worked out, by cover address. */
    private val colors = object : LinkedHashMap<String, PageColors>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, PageColors>) = size > 48
    }

    /** Set on the door's buttons, so the widgets' receiver acts on the song the door showed. */
    const val FROM_DOOR = "com.prism.music.family.FROM_DOOR"

    // ------------------------------------------------------------------ told by the app

    /** The playback service's state, read on the player's thread. Cheap: it runs for everyone, widget or not. */
    fun seen(context: Context, player: Player, song: Song?, playing: Boolean, liked: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (song == null) {
            // The queue was cleared (or isn't restored yet): the last song stays, standing still.
            current?.takeIf { it.playing }?.let { report(context, it.copy(playing = false, positionMs = positionAt(it, now), atTime = now)) }
            return
        }
        // Loading: still on, but the place stands still.
        val speed = if (playing && !player.isPlaying) 0f else player.playbackParameters.speed
        report(
            context,
            Playing(
                song, playing, liked, player.shuffleModeEnabled, player.repeatMode, player.currentPosition.coerceAtLeast(0),
                player.duration.takeIf { it > 0 }, now, speed, player.currentMediaItem?.videoModeId,
            ),
        )
    }

    internal fun report(context: Context, now: Playing) {
        current = now
        DoorLoop.seen(now)
        val last = told
        if (last != null && !differs(last, now)) return
        told = now
        FamilyDoor.changed(context, FamilyDoor.NOW)
    }

    /** A like pressed with Prism not running: there's no service to report it. */
    fun liked(context: Context, songId: String, liked: Boolean) {
        current?.takeIf { it.song.id == songId }?.let { report(context, it.copy(liked = liked)) }
            ?: FamilyDoor.changed(context, FamilyDoor.NOW)
    }

    /** A cover's colors were just worked out for a screen: kept for [now], and told if it's the song's cover. */
    fun palette(context: Context, url: String, palette: ArtPalette) {
        // The page's own color, as ArtworkAccent has it. A grey cover has none.
        val color = PageColors(
            dark = palette.accent(dark = true)?.let { readableOn(it, Color.Black).toArgb() } ?: return,
            light = palette.accent(dark = false)?.let { readableOn(it, Color.White).toArgb() } ?: return,
        )
        val before = synchronized(colors) { colors.put(url, color) }
        if (before != color && current?.let { PlaylistCovers.artOf(it.song) } == url) FamilyDoor.changed(context, FamilyDoor.NOW)
    }

    private fun differs(a: Playing, b: Playing): Boolean =
        a.copy(positionMs = null, atTime = 0) != b.copy(positionMs = null, atTime = 0) ||
            PlaylistCovers.artOf(a.song) != PlaylistCovers.artOf(b.song) ||
            abs((positionAt(a, b.atTime) ?: 0) - (b.positionMs ?: 0)) > SEEK_MS

    private fun positionAt(p: Playing, time: Long): Long? = p.positionMs?.let {
        val at = if (p.playing) it + ((time - p.atTime) * p.speed).toLong() else it
        at.coerceIn(0, p.durationMs ?: Long.MAX_VALUE)
    }

    /** The song the door shows: the one reported, else the saved queue's, else the widgets'. */
    fun lastSong(context: Context): Song? = current?.song ?: saved(context)?.song

    /** Nothing has played since the process started: what's on disk, standing still. */
    private fun saved(context: Context): Playing? {
        val now = SystemClock.elapsedRealtime()
        savedResumption(context)?.let { r ->
            val song = r.songs[r.index]
            return Playing(song, false, null, null, null, r.positionMs, (song.durationSec * 1000L).takeIf { it > 0 }, now)
        }
        return Widgets.lastSong(context)?.let { Playing(it, false, null, null, null, null, (it.durationSec * 1000L).takeIf { d -> d > 0 }, now) }
    }

    // ------------------------------------------------------------------ now

    fun now(c: AppContainer, arg: String?): Bundle? {
        val p = current ?: saved(c.app) ?: return Bundle()
        val song = SongVersions.shownOf(p.song)
        val art = PlaylistCovers.artOf(p.song)
        return Bundle().apply {
            putString(FamilyDoor.TITLE, song.title)
            song.artistText.takeIf { it.isNotBlank() }?.let { putString(FamilyDoor.SUBTITLE, it) }
            picture(art)?.let { putString(FamilyDoor.PICTURE, it) }
            art?.let { synchronized(colors) { colors[it] } }?.let {
                putInt(FamilyDoor.COLOR, it.dark)
                putInt(FamilyDoor.COLOR_LIGHT, it.light)
            }
            putBoolean(FamilyDoor.ACTIVE, p.playing)
            putLong(FamilyDoor.START, 0)
            // A live stream has no end.
            if (!p.song.isLive) p.durationMs?.let { putLong(FamilyDoor.END, it) }
            p.positionMs?.let {
                putLong(FamilyDoor.AT, it)
                putLong(FamilyDoor.AT_TIME, p.atTime)
                putFloat(FamilyDoor.SPEED, p.speed)
            }
            stopsAt(c.player.sleepAt.value)?.let { putLong(FamilyDoor.STOPS_AT, it) }
            putParcelable(FamilyDoor.TAP, openTap(c.app, PLAYER_LINK, CODE_PLAYER))
            val liked = p.liked ?: isLiked(c, p.song.id)
            putParcelableArrayList(FamilyDoor.BUTTONS, buttons(c.app, p, liked))
            putParcelableArrayList(FamilyDoor.MORE, more(c.app, p))
            val line = FamilyDoor.asks(arg, FamilyDoor.ARG_LINE)
            val lines = FamilyDoor.asks(arg, FamilyDoor.ARG_LINES)
            if (line || lines) lyrics(c, p, line, lines, this)
            if (FamilyDoor.asks(arg, FamilyDoor.ARG_LOOP)) DoorLoop.put(c, p, this)
        }
    }

    /** The sleep timer's end, kept by the clock on the wall, on the clock the door goes by. Null: off, or over. */
    private fun stopsAt(wall: Long): Long? =
        (wall - System.currentTimeMillis()).takeIf { wall > 0 && it > 0 }?.let { SystemClock.elapsedRealtime() + it }

    /** What [report] can't see changing: the sleep timer, and the lyrics someone shows whole. Once a process ([DoorLists.tell]). */
    @OptIn(FlowPreview::class)
    internal fun watch(c: AppContainer) {
        DoorLoop.watch(c)
        c.scope.launch(Dispatchers.IO) { c.player.sleepAt.drop(1).collect { FamilyDoor.changed(c.app, FamilyDoor.NOW) } }
        c.scope.launch(Dispatchers.IO) {
            merge(
                c.player.lyricShift.drop(1).map { }, c.lyrics.picks.drop(1).map { }, c.db.invalidationTracker.createFlow("lyrics", emitInitialState = false).map { },
            ).debounce(SETTLE_MS).collect { again(c) }
        }
    }

    private fun buttons(context: Context, p: Playing, liked: Boolean?) = arrayListOf(
        button(
            "play", tr(if (p.playing) R.string.widget_pause else R.string.widget_play), if (p.playing) "pause" else "play",
            pressTap(context, Widgets.ACTION_PLAY, CODE_PLAY), p.playing,
        ),
        button("next", tr(R.string.widget_next), "next", pressTap(context, Widgets.ACTION_NEXT, CODE_NEXT)),
        button(
            "like", tr(if (liked == true) R.string.remove_from_liked else R.string.like), if (liked == true) "liked" else "like",
            pressTap(context, Widgets.ACTION_LIKE, CODE_LIKE), liked,
        ),
    )

    private fun more(context: Context, p: Playing): ArrayList<Bundle> {
        val one = p.repeat == Player.REPEAT_MODE_ONE
        val repeatTitle = when (p.repeat) {
            Player.REPEAT_MODE_ONE -> R.string.repeat_one
            Player.REPEAT_MODE_OFF -> R.string.repeat_off
            else -> R.string.repeat
        }
        return listOfNotNull(
            button("previous", tr(R.string.widget_previous), "previous", pressTap(context, Widgets.ACTION_PREVIOUS, CODE_PREVIOUS)),
            button("shuffle", tr(R.string.shuffle), "shuffle", pressTap(context, Widgets.ACTION_SHUFFLE, CODE_SHUFFLE), p.shuffle),
            button(
                "repeat", tr(repeatTitle), if (one) "repeat_one" else "repeat", pressTap(context, Widgets.ACTION_REPEAT, CODE_REPEAT),
                p.repeat?.let { it != Player.REPEAT_MODE_OFF },
            ),
            button("radio", tr(R.string.start_radio), "radio", pressTap(context, Widgets.ACTION_RADIO, CODE_RADIO))
                .takeUnless { p.song.isEpisode || p.song.isLive },
            button("queue", tr(R.string.queue), "queue", openTap(context, "$PLAYER_LINK?open=queue", CODE_QUEUE)),
            button("lyrics", tr(R.string.lyrics), "lyrics", openTap(context, "$PLAYER_LINK?open=lyrics", CODE_LYRICS))
                .takeUnless { p.song.isEpisode },
            button("timer", tr(R.string.sleep_timer), "timer", openTap(context, "$PLAYER_LINK?open=timer", CODE_TIMER)),
        ).let(::ArrayList)
    }

    private fun button(id: String, title: String, icon: String, tap: PendingIntent, on: Boolean? = null) = Bundle().apply {
        putString(FamilyDoor.ID, id)
        putString(FamilyDoor.TITLE, title)
        putString(FamilyDoor.ICON, icon)
        on?.let { putBoolean(FamilyDoor.ON, it) }
        putParcelable(FamilyDoor.TAP, tap)
    }

    /** The lyrics already on the phone: the line being sung, all of them, or both. With none there, they're looked up for the next time it's asked. */
    private fun lyrics(c: AppContainer, p: Playing, line: Boolean, lines: Boolean, out: Bundle) {
        val id = p.song.id
        if (lines) synchronized(showing) { if (shown?.songId != id) shown = Shown(id, null) }
        val job = start(c) { c.lyrics.savedOnly(p.song) }
        val read = await(job, WAIT_MS)
        if (read == null) {
            if (!lines) return
            // Not in time: what was last said of them, and told once they're read, if they aren't that.
            shown?.takeIf { it.songId == id }?.words?.let { put(it, out) }
            c.scope.launch(Dispatchers.IO) { if (job.await() != null) again(c) }
            return
        }
        if (read.value?.synced != true) lookUp(c, p)
        if (lines) {
            val words = read.value?.let { DoorWords.of(it, shiftOf(c, p)) }
            synchronized(showing) { if (shown?.songId == id) shown = Shown(id, words) }
            words?.let { put(it, out) }
        }
        if (line) read.value?.let { line(it, p, shiftOf(c, p), out) }
    }

    private fun put(words: DoorWords, out: Bundle) {
        out.putStringArray(FamilyDoor.LINES, words.lines.toTypedArray())
        words.times?.let { out.putLongArray(FamilyDoor.LINE_TIMES, it.toLongArray()) }
    }

    /** The whole lyrics someone shows aren't what they were last told: says so. Never for "still none", so it can't go round. */
    private suspend fun again(c: AppContainer): Boolean {
        val id = shown?.songId ?: return false
        val p = (current ?: saved(c.app))?.takeIf { it.song.id == id } ?: return false
        val lyrics = runCatching { c.lyrics.savedOnly(p.song) }.getOrElse { return false }
        val words = lyrics?.let { DoorWords.of(it, shiftOf(c, p)) }
        synchronized(showing) {
            if (shown?.songId != id || shown?.words == words) return false
            shown = Shown(id, words)
        }
        FamilyDoor.changed(c.app, FamilyDoor.NOW)
        return true
    }

    /** Added to the place in the song to get the lyrics' time. */
    private fun shiftOf(c: AppContainer, p: Playing): Long {
        val video = p.videoId
        val offset = c.lyricOffsets.getLong(p.song.id + if (video != null) ":video" else "", 0L)
        val lag = video?.takeIf { it != p.song.id }?.let { c.videoSync.cached(p.song.id, it) } ?: 0L
        return lyricShiftOf(offset, c.settings.current.behavior.lyricsOffsetMs, lag)
    }

    private fun line(lyrics: Lyrics, p: Playing, shift: Long, out: Bundle) {
        val at = positionAt(p, SystemClock.elapsedRealtime()) ?: return
        if (!lyrics.synced || !FloatingLyricsRules.follows(lyrics.lines)) return
        val t = at + shift
        FloatingLyricsRules.shownAt(lyrics.lines, t)?.line?.takeIf { it != FloatingLyricsRules.BREAK }?.let { out.putString(FamilyDoor.LINE, it) }
        // In the position's own scale, not the lyrics'.
        FloatingLyricsRules.nextChangeIn(lyrics.lines, t)?.let { out.putLong(FamilyDoor.NEXT_LINE_AT, at + it) }
    }

    /**
     * Lyrics were only looked up by Prism's own player on screen, so a song started from a widget never had a line.
     * The door doesn't wait for this: it says there's something new once they're in. Mobile data as the player has it (#95).
     */
    private fun lookUp(c: AppContainer, p: Playing) {
        val song = p.song
        if (!p.playing || song.isEpisode || song.isLive || !c.network.isOnline()) return
        if (c.network.metered.value && !c.settings.current.lyrics.onMobileData) return
        if (lookedUp.getAndSet(song.id) == song.id) return
        c.scope.launch(Dispatchers.IO) {
            val found = runCatching { findLyrics(c, song) }.getOrNull()
            // The connection went while looking: another try the next time it's asked.
            if (found == null && !c.network.isOnline()) lookedUp.compareAndSet(song.id, null)
            // Lyrics without times are news only to someone who shows them whole.
            if (!again(c) && found?.synced == true && current?.song?.id == song.id) FamilyDoor.changed(c.app, FamilyDoor.NOW)
        }
    }

    private fun isLiked(c: AppContainer, id: String): Boolean? {
        if (id in c.library.likedIds.value) return true
        // Just started, the list may not be read yet.
        return within(c, WAIT_MS) { c.db.songs().likedIdsFlow().first() }?.let { id in it.value }
    }

    // ------------------------------------------------------------------ news

    fun news(c: AppContainer): Bundle? {
        val deadline = SystemClock.uptimeMillis() + WAIT_MS
        val releases = start(c) { releases(c) }
        val rewind = start(c) { rewind(c) }
        fun left() = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)
        // Neither half is made up: not read in time is "ask again", not "nothing new".
        val a = await(releases, left()) ?: return null
        val b = await(rewind, left()) ?: return null
        return Bundle().apply { putParcelableArrayList(FamilyDoor.ITEMS, ArrayList(listOfNotNull(a.value, b.value))) }
    }

    /** New releases by artists the listener follows that the New releases page hasn't shown yet. */
    private suspend fun releases(c: AppContainer): Bundle? {
        val followed = (c.artistPrefs.favorites.value.map { it.id } + c.library.keptArtists().map { it.id }).toSet()
        if (followed.isEmpty()) return null
        val seen = c.releaseRadar.pageSeenAt
        val new = c.releaseRadar.fresh(NEWS_DAYS).filter { it.artistId in followed && it.firstSeenAt > seen }
        if (new.isEmpty()) return null
        val names = new.map { it.artistName }.distinct()
        val title = when (names.size) {
            1 -> tr(R.string.new_from, names[0])
            2 -> tr(R.string.new_from_and, names[0], names[1])
            else -> tr(R.string.new_from_and_more, names[0], names[1], names.size - 2)
        }
        return Bundle().apply {
            putString(FamilyDoor.ID, "releases")
            putString(FamilyDoor.TITLE, title)
            putString(FamilyDoor.SUBTITLE, new.take(4).joinToString(" · ") { it.title })
            picture(new.firstNotNullOfOrNull { it.thumbnail })?.let { putString(FamilyDoor.PICTURE, it) }
            putParcelable(FamilyDoor.TAP, openTap(c.app, "prism://releases", CODE_RELEASES))
        }
    }

    /** This year's Rewind, open and not watched yet. */
    private suspend fun rewind(c: AppContainer): Bundle? {
        val year = RewindCalendar.yearOf(System.currentTimeMillis())
        if (!c.rewind.isOpen(year) || c.rewind.openedYear >= year) return null
        val (from, to) = RewindCalendar.bounds(year)
        // As the 1 December notice: a year with next to nothing in it has no Rewind to speak of.
        if (c.imports.replay().totalMs(from, to) <= StoryParts.LIGHT_MS) return null
        return Bundle().apply {
            putString(FamilyDoor.ID, "rewind")
            putString(FamilyDoor.TITLE, tr(R.string.your_rewind_is_ready_2, year))
            putParcelable(FamilyDoor.TAP, openTap(c.app, "prism://rewind/$year", CODE_REWIND))
        }
    }

    // ------------------------------------------------------------------ shared

    private fun picture(url: String?): String? {
        val u = hiRes(url, 544) ?: return null
        // Only addresses that open as a picture for another app.
        return if (u.startsWith("android.resource:")) null else ArtworkProvider.contentUri(u).toString()
    }

    private fun pressTap(context: Context, action: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
        context, code, Intent(context, WidgetActionReceiver::class.java).setAction(action).putExtra(FROM_DOOR, true),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openTap(context: Context, link: String, code: Int): PendingIntent = PendingIntent.getActivity(
        context, code,
        Intent(context, PrismActivity::class.java).setData(Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** A read that answered, with what it said (which may be nothing). */
    private class Got<T>(val value: T)

    private fun <T> start(c: AppContainer, read: suspend () -> T): Deferred<Got<T>?> =
        c.scope.async(Dispatchers.IO) { runCatching { Got(read()) }.getOrNull() }

    /** Waits on the door's binder thread, never longer than [ms]; a blocking read is left to finish on its own. */
    private fun <T> await(job: Deferred<Got<T>?>, ms: Long): Got<T>? = runBlocking { withTimeoutOrNull(ms) { job.await() } }

    private fun <T> within(c: AppContainer, ms: Long, read: suspend () -> T): Got<T>? = await(start(c, read), ms)

    internal fun forget() {
        current = null
        told = null
        lookedUp.set(null)
        shown = null
        DoorLoop.forget()
        findLyrics = { c, song -> c.lyrics.auto(song) }
        synchronized(colors) { colors.clear() }
    }

    private const val PLAYER_LINK = "prism://player"
    private const val WAIT_MS = 350L
    private const val SEEK_MS = 2_000L
    private const val SETTLE_MS = 300L
    private const val NEWS_DAYS = 14

    // The widgets use 1 to 5.
    private const val CODE_PLAY = 101
    private const val CODE_NEXT = 102
    private const val CODE_LIKE = 103
    private const val CODE_PREVIOUS = 104
    private const val CODE_SHUFFLE = 105
    private const val CODE_REPEAT = 106
    private const val CODE_RADIO = 107
    private const val CODE_PLAYER = 110
    private const val CODE_QUEUE = 111
    private const val CODE_LYRICS = 112
    private const val CODE_TIMER = 113
    private const val CODE_RELEASES = 120
    private const val CODE_REWIND = 121
}
