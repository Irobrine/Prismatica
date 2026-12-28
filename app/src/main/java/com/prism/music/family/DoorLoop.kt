package com.prism.music.family

import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import com.prism.family.FamilyDoor
import com.prism.music.AppContainer
import com.prism.music.data.canvas.CanvasArtwork
import com.prism.music.data.canvas.ClipGate
import com.prism.music.data.canvas.LoopWriter
import com.prism.music.data.canvas.WholeClip
import com.prism.music.data.canvas.canvasCoverWanted
import com.prism.music.data.canvas.canvasNetworkAllowed
import com.prism.music.data.canvas.canvasWant
import com.prism.music.data.canvas.playerCanvas
import com.prism.music.data.canvas.playerLoopFirst
import com.prism.music.data.canvas.spotifyBeforeVideo
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.CanvasPrefs
import com.prism.music.playback.AudioDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The moving cover of the song playing, for another Prism app that shows it ([FamilyDoor.LOOP], 1.9.2): the picture the full
 * player would show for the song, by the same switches and in the same order, as one file that is nothing but the loop.
 *
 * Nothing happens until someone asks with [FamilyDoor.ARG_LOOP]. The answer comes from memory. The first question looks for
 * the loop on the phone; one asked when the song has been on for [ON_MS] also has it fetched, once for each time the song
 * comes up, whatever came of it (the other app asks again at every lyric line). Whoever watches is told only when a loop is
 * there or gone, never that none was found, or question and answer would go round without end.
 */
internal object DoorLoop {
    /** What decides which picture shows. When it changes, the loop made by the old one goes. */
    private data class Choice(
        val canvas: CanvasPrefs, val coverHidden: Boolean, val loopHidden: Boolean, val spotifyHidden: Boolean, val spotify: Boolean, val changes: Int,
    )

    private class Loop(val name: String, val file: File, val box: FloatArray?, val x: Float?)

    /** One song's turn, from the first question about it to the next song. */
    private class Turn(val songId: String, val choice: Choice) {
        var looked = false
        var mayFetch = false
        var fetched = false
        var job: Job? = null
        var loop: Loop? = null
    }

    private val lock = Any()
    private var turn: Turn? = null
    /** The song on now, and since when it has been playing. */
    private var songId: String? = null
    private var since: Long? = null

    /** Finds and makes the loop (tests put their own in): the clip and how it sits, or null. */
    @Volatile internal var make: suspend (c: AppContainer, song: Song, net: Boolean, into: File) -> Made? = ::makeLoop

    internal class Made(val box: FloatArray?, val x: Float?, val what: String)

    /** Each report of the player ([DoorNow.report]): another song ends the one before's turn. */
    fun seen(now: DoorNow.Playing) = synchronized(lock) {
        if (now.song.id != songId) {
            songId = now.song.id
            since = null
            if (turn?.songId != now.song.id) end()
        }
        if (now.playing && since == null) since = SystemClock.elapsedRealtime()
    }

    /** Puts the loop in the answer if there is one, and otherwise sees to it that it's looked for. */
    fun put(c: AppContainer, p: DoorNow.Playing, out: Bundle) {
        // The player shows the video itself then, or never has a moving cover.
        if (p.videoId != null || c.isTv || !ClipGate.isSong(p.song)) return
        val choice = choice(c, p.song.id)
        synchronized(lock) {
            val t = turn?.takeIf { it.songId == p.song.id && it.choice == choice } ?: Turn(p.song.id, choice).also { end(); turn = it }
            t.loop?.let {
                out.putString(FamilyDoor.LOOP, FamilyDoor.uri(c.app.packageName, FamilyDoor.LOOP).buildUpon().appendPath(it.name).build().toString())
                it.box?.let { b -> out.putFloatArray(FamilyDoor.LOOP_BOX, b) }
                it.x?.let { x -> out.putFloat(FamilyDoor.LOOP_X, x) }
                return
            }
            if (!choice.canvas.enabled && !choice.spotify) return
            if (p.playing && since?.let { SystemClock.elapsedRealtime() - it >= ON_MS } == true && netAllowed(c)) t.mayFetch = true
            if (t.job == null && (!t.looked || (t.mayFetch && !t.fetched))) t.job = c.scope.launch(Dispatchers.IO) { find(c, p.song, t) }
        }
    }

    private suspend fun find(c: AppContainer, song: Song, t: Turn) {
        while (true) {
            val net = synchronized(lock) {
                when {
                    turn !== t -> return
                    !t.looked -> { t.looked = true; false }
                    t.mayFetch && !t.fetched -> { t.fetched = true; true }
                    else -> { t.job = null; return }
                }
            }
            val name = UUID.randomUUID().toString().replace("-", "")
            val file = File(c.canvasStore.doorLoops.apply { mkdirs() }, "$name.mp4")
            val began = SystemClock.elapsedRealtime()
            val made = try {
                make(c, song, net, file)
            } catch (e: CancellationException) {
                file.delete()
                throw e
            } catch (e: Exception) {
                AudioDiagnostics.log("door", "moving cover of ${song.id} (${if (net) "fetched" else "on the phone"}): ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}")
                null
            }
            if (made == null) { file.delete(); continue }
            val up = synchronized(lock) {
                (turn === t).also { if (it) { t.loop = Loop(name, file, made.box, made.x); t.job = null } }
            }
            if (!up) { file.delete(); return }
            AudioDiagnostics.log("door", "moving cover of ${song.id}: ${made.what}, ${file.length() / 1024} KB, ${if (net) "fetched" else "on the phone"}, ${SystemClock.elapsedRealtime() - began} ms")
            FamilyDoor.changed(c.app, FamilyDoor.NOW)
            return
        }
    }

    /** The file behind an address given out before, while its song is still the one on. */
    fun file(name: String): File? = synchronized(lock) {
        val loop = turn?.loop?.takeIf { it.name == name } ?: return null
        // "Clear cache", or Android short of room, took it: the next question starts over.
        if (loop.file.isFile) loop.file else { end(); null }
    }

    /** A switch that decides about the picture was changed: whoever shows it is told, so it's asked for again. Once a process. */
    fun watch(c: AppContainer) {
        // Left by a Prism that was closed in the middle.
        val old = c.canvasStore.doorLoops
        synchronized(lock) { if (turn == null) old.listFiles()?.forEach { it.delete() } }
        c.scope.launch(Dispatchers.IO) {
            merge(
                c.settings.flow.map { it.behavior.canvas }.distinctUntilChanged().map { }, c.canvas.hidden.map { }, c.canvas.hiddenLoops.map { },
                c.canvas.hiddenSpotify.map { }, c.canvasClips.changes.map { },
            ).collect { check(c) }
        }
    }

    /** Also called when Spotify is disconnected: its loops are never kept past that. */
    fun check(c: AppContainer) {
        synchronized(lock) {
            val t = turn ?: return
            if (t.choice == choice(c, t.songId)) return
            end()
        }
        FamilyDoor.changed(c.app, FamilyDoor.NOW)
    }

    private fun end() {
        turn?.let { it.job?.cancel(); it.loop?.file?.delete() }
        turn = null
    }

    internal fun forget() = synchronized(lock) {
        end()
        songId = null
        since = null
        make = ::makeLoop
    }

    private fun choice(c: AppContainer, songId: String) = Choice(
        c.settings.current.behavior.canvas, songId in c.canvas.hidden.value, songId in c.canvas.hiddenLoops.value, songId in c.canvas.hiddenSpotify.value,
        c.canvas.spotifyAsked(), c.canvasClips.changes.value,
    )

    /**
     * Whether something may be fetched for this now: like the loops looked up ahead, only on Wi-Fi and never with Data saver or
     * battery saver; on mobile data only where the listener allowed loops there.
     */
    private fun netAllowed(c: AppContainer): Boolean {
        val s = c.settings.current
        return !s.dataSaver && c.network.isOnline() && canvasNetworkAllowed(s, c.network.metered.value) &&
            (c.app.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode != true
    }

    // ------------------------------------------------------------ Which picture, and its file

    private suspend fun makeLoop(c: AppContainer, song: Song, net: Boolean, into: File): Made? {
        val art = (if (net) asThePlayer(c, song) else onThePhone(c, song)) ?: return null
        val job = kotlinx.coroutines.currentCoroutineContext()
        return fileOf(c, art, net, into) { job.isActive && (!net || netAllowed(c)) }
    }

    /** [art] as one file that is nothing but the loop, in [into]; anything missing or broken is an IOException. */
    internal fun fileOf(c: AppContainer, art: CanvasArtwork, net: Boolean, into: File, going: () -> Boolean): Made {
        val clip = art.clip
        if (clip != null) {
            val source = File(art.url.removePrefix("file://").substringBeforeLast('#'))
            val from = clip.startMs - clip.fileStartMs
            LoopWriter.write(LoopWriter.read(source), from * 1000, (from + clip.lengthMs) * 1000, into)
            val box = clip.bars.takeIf { it.any }?.let { floatArrayOf(it.left, it.top, 1 - it.right, 1 - it.bottom) }
            return Made(box, clip.cropX, "from the music video, ${clip.height}")
        }
        val whole = File(into.path + ".whole")
        try {
            var why: IOException? = null
            for (url in listOfNotNull(art.url, art.fallbackUrl)) {
                try {
                    WholeClip(url, c.canvasStore.sources(url, net), going).write(whole, any = !net)
                    val video = LoopWriter.read(whole)
                    val made = LoopWriter.write(video, 0, Long.MAX_VALUE, into)
                    if (made.lengthUs > WholeClip.MAX_US) throw IOException("too long")
                    return Made(null, null, "${if (art.spotify) "Spotify's canvas" else "animated cover"}, ${video.width}x${video.height}")
                } catch (e: IOException) {
                    if (!going()) throw e
                    why = e
                }
            }
            throw why ?: IOException("no address")
        } finally {
            whole.delete()
        }
    }

    /** What the player would show of what is here already; nothing is asked of the network. */
    private suspend fun onThePhone(c: AppContainer, song: Song): CanvasArtwork? {
        val s = c.settings.current
        val metered = c.network.metered.value
        val coverHidden = song.id in c.canvas.hidden.value
        val spotifyHidden = song.id in c.canvas.hiddenSpotify.value
        val cover = if (!canvasCoverWanted(s, coverHidden, c.canvas.spotifyAsked(), spotifyHidden)) null
        else c.canvas.cached(song, spotifyOk = canvasNetworkAllowed(s, metered) && !spotifyHidden, prismOk = !coverHidden)
        val order = if (cover?.spotify == true) spotifyBeforeVideo(s) else s
        val want = canvasWant(order, metered, hasCover = cover != null, songChoice = c.canvasClips.choice(song.id), hidden = song.id in c.canvas.hiddenLoops.value, isSong = true)
        return (if (want.video) c.canvasClips.artworkFor(song, want.height, c.canvas.isSaved(song), allowed = { false }) else null) ?: cover
    }

    /** The full player's own search ([playerCanvas], as `NowPlaying` calls it), with nobody looking at the player. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun asThePlayer(c: AppContainer, song: Song): CanvasArtwork? = kotlinx.coroutines.withContext(Dispatchers.IO.limitedParallelism(1)) {
        val s = c.settings.current
        val metered = c.network.metered.value
        val loopHidden = song.id in c.canvas.hiddenLoops.value
        val spotifyHidden = song.id in c.canvas.hiddenSpotify.value
        val useVideos = s.behavior.canvas.enabled && s.behavior.canvas.useVideos
        val choice = if (useVideos) c.canvasClips.choice(song.id) else null
        val spotify = c.canvas.spotifyAsked() && !spotifyHidden
        var up: CanvasArtwork? = null
        playerCanvas(
            s, song, c.canvas, coverHidden = song.id in c.canvas.hidden.value, metered = metered, coverAllowed = true,
            loopFirst = useVideos && playerLoopFirst(s, metered, choice, loopHidden, isSong = true, spotifyTried = spotify),
            loop = { hasCover, spotifys ->
                val want = canvasWant(if (spotifys) spotifyBeforeVideo(s) else s, metered, hasCover, choice, loopHidden, isSong = true)
                if (useVideos && want.video) c.canvasClips.artworkFor(song, want.height, c.canvas.isSaved(song), allowed = { netAllowed(c) }) else null
            },
            shown = { up }, show = { up = it }, spotifyHidden = spotifyHidden,
        )
        up
    }

    /** How long a song has to be on before its loop is fetched: skipping through a queue fetches nothing. */
    private const val ON_MS = 3_000L
}
