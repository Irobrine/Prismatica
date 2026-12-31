package desktop.replay.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.model.Song
import desktop.data.extras.OwnBestParts
import desktop.player.AudioEngine
import desktop.player.AudioOutput
import desktop.player.Decoder
import desktop.player.PcmChunk
import desktop.player.Track
import desktop.player.TrackOpener
import desktop.player.defaultAudioOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable

/**
 * A story's own sound (the phone's StoryAudio in ReplayStory.kt): each slide's song from around its best part, looped,
 * with mute, pause while off screen, and release when the story closes. The main player is not touched by this; the
 * factory's pauseMain/resumeMain hooks coordinate it.
 */
interface StoryAudio : Closeable {
    /** The song playing under the story now, or null. Compose state in the desktop implementation. */
    val current: Song?

    /** The story's own mute (a slide never starts on the speaker after headphones come out). */
    var muted: Boolean

    /** The headphones came out (or the output went away): the story goes mute. */
    var onNoisy: () -> Unit
        get() = {}
        set(value) {}

    /** Off the screen (the window hidden/minimized) the story is silent; back, it goes on. */
    fun onScreen(on: Boolean)

    /** Plays [song] from its best part, replacing the previous slide's song. */
    fun play(song: Song, scope: CoroutineScope)

    /** Stops and releases this story's engine. */
    fun release()

    override fun close() = release()
}

/**
 * Makes the story's own sound for one story and coordinates the main player with it: the story pauses the main player
 * when it opens if it was playing ([pauseMain]) and brings it back when the story closes ([resumeMain]) unless the
 * story's Play handed off to its own queue.
 */
interface StoryAudioFactory {
    fun create(): StoryAudio

    /** The story opened: pause the main player if it was playing; returns whether it was. */
    fun pauseMain(): Boolean = false

    /** The story closed: resume the main player if [pauseMain] had paused it and the story didn't hand off. */
    fun resumeMain(wasPlaying: Boolean) {}
}

/** Where a song's story audio starts: [best] (own best part, chorus or replay curve), else roughly 33% in for longer songs. */
internal fun replayStoryStartMs(song: Song, best: Long?): Long {
    best?.takeIf { it >= 0 }?.let { return it }
    return if (song.durationSec > 90) (song.durationSec * 0.33).toLong().coerceIn(30, 80) * 1000 else 0L
}

/**
 * The listener's own best part or the chorus in synced [lines] (the phone's BestParts.startMs without YouTube's replay
 * curve), ready for Main's wiring. Null when the song has neither.
 */
suspend fun storyBestPartStart(
    song: Song,
    bestParts: OwnBestParts?,
    lines: suspend (Song) -> List<LyricLine>? = { null },
): Long? {
    if (bestParts == null) return null
    val lyricLines = runCatching { lines(song) }.getOrNull()
    return runCatching { bestParts.startMs(song.id, lyricLines, song.durationSec * 1000L) }.getOrNull()
}

/**
 * The desktop's [StoryAudioFactory]: builds [DesktopStoryAudio] on its own engine per story (like TransitionPreview's
 * own engine, never the queue's) and pauses/resumes the main player through the injected hooks.
 */
class DesktopStoryAudioFactory(
    private val opener: TrackOpener,
    /** The sound output for each story (the computer's; a silent one in tests). */
    private val output: () -> AudioOutput = { defaultAudioOutput() },
    /** The slide's best part (own best part / chorus / replay curve); null falls back to [replayStoryStartMs]. */
    private val bestStart: suspend (Song) -> Long? = { null },
    /** Whether the main player is playing now. */
    private val isMainPlaying: () -> Boolean = { false },
    /** Pauses the main player (called only when it was playing). */
    private val pauseMainPlayer: () -> Unit = {},
    /** Plays the main player again (called on close unless handed off). */
    private val resumeMainPlayer: () -> Unit = {},
    /** Each story engine as it's made (tests listen to it). */
    private val onEngine: (AudioEngine) -> Unit = {},
) : StoryAudioFactory {
    override fun create(): StoryAudio = DesktopStoryAudio(opener, output, bestStart, onEngine)

    override fun pauseMain(): Boolean {
        val was = runCatching { isMainPlaying() }.getOrDefault(false)
        if (was) runCatching { pauseMainPlayer() }
        return was
    }

    override fun resumeMain(wasPlaying: Boolean) {
        if (wasPlaying) runCatching { resumeMainPlayer() }
    }
}

/**
 * One story's sound: an [AudioEngine] of its own, one deck, opened with [TrackOpener] and looped from the slide song's
 * best part by [LoopDecoder]. Volume ramps in; mute silences it; off screen pauses and back resumes; release closes the
 * engine and output. No Android pieces.
 */
internal class DesktopStoryAudio(
    private val opener: TrackOpener,
    private val output: () -> AudioOutput,
    private val bestStart: suspend (Song) -> Long? = { null },
    private val onEngine: (AudioEngine) -> Unit = {},
) : StoryAudio {
    private var currentState by mutableStateOf<Song?>(null)
    override val current: Song? get() = currentState

    private var mutedState by mutableStateOf(false)
    override var muted: Boolean
        get() = mutedState
        set(value) {
            val was = mutedState
            if (was == value) return
            mutedState = value
            val e = engine ?: return
            volumeJob?.cancel()
            if (value) {
                e.volume = 0f
            } else {
                val sc = playScope
                if (sc != null) volumeJob = sc.launch { ramp(e, 1f, 300) } else e.volume = 1f
                if (was) startIfNeeded(e)
            }
        }

    override var onNoisy: () -> Unit = {}

    @Volatile private var engine: AudioEngine? = null
    @Volatile private var away = false
    @Volatile private var resume = false
    @Volatile private var playScope: CoroutineScope? = null
    private var job: Job? = null
    private var volumeJob: Job? = null
    private val lock = Any()
    private var run = 0L

    /** The engine playing now (tests check volume/pause). */
    internal val engineForTest: AudioEngine? get() = engine

    override fun onScreen(on: Boolean) {
        if (on == !away) return
        away = !on
        val e = engine ?: return
        if (on) {
            if (resume) {
                resume = false
                runCatching { e.play() }
            }
        } else {
            resume = e.isPlaying
            runCatching { e.pause() }
        }
    }

    private fun startIfNeeded(e: AudioEngine) {
        if (away) resume = true else runCatching { e.play() }
    }

    override fun play(song: Song, scope: CoroutineScope) {
        if (song.id == currentState?.id) return
        currentState = song
        playScope = scope
        val my = synchronized(lock) {
            run++
            val id = run
            job?.cancel()
            volumeJob?.cancel()
            engine?.let { e -> runCatching { e.close() } }
            engine = null
            id
        }
        job = scope.launch(Dispatchers.IO) {
            try {
                val best = withTimeoutOrNull(2_500) { runCatching { bestStart(song) }.getOrNull() }
                val start = replayStoryStartMs(song, best)
                val key = 1L
                val raw = opener.open(song, start, key)
                if (!isActive || synchronized(lock) { my != run }) {
                    raw.close()
                    return@launch
                }
                val loopFrame = start * raw.decoder.sampleRate / 1000
                val loop = LoopDecoder(raw.decoder, loopFrame)
                val track = Track(raw.key, loop, raw.format) { raw.close() }
                val e = AudioEngine(output())
                runCatching { onEngine(e) }
                e.volume = 0f
                synchronized(lock) {
                    if (my != run || !isActive) {
                        e.close()
                        track.close()
                        return@launch
                    }
                    engine = e
                }
                e.flush(key, start * 1000.0)
                e.decks[0].load(track)
                if (!mutedState) startIfNeeded(e) else if (away) resume = true
                if (!mutedState) ramp(e, 1f, 300)
                while (isActive && synchronized(lock) { my == run }) delay(100)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // A song that can't be opened or decoded leaves the slide silent, as on the phone.
            } finally {
                synchronized(lock) {
                    if (my == run) {
                        engine?.let { e -> runCatching { e.close() } }
                        engine = null
                    }
                }
            }
        }
    }

    private suspend fun ramp(e: AudioEngine, target: Float, ms: Long) {
        val from = e.volume
        val steps = 28
        for (i in 1..steps) {
            e.volume = if (mutedState) 0f else from + (target - from) * i / steps
            delay((ms / steps).coerceAtLeast(1))
        }
    }

    override fun release() {
        synchronized(lock) {
            run++
            job?.cancel()
            job = null
            volumeJob?.cancel()
            volumeJob = null
            engine?.let { e -> runCatching { e.close() } }
            engine = null
        }
        currentState = null
    }
}

/**
 * A decoder that starts over from [loopFrame] each time the song ends: the story's slide song loops from its best part
 * (the phone's REPEAT_MODE_ONE from that position). Closing is left to the wrapped track's onClose.
 */
private class LoopDecoder(private val inner: Decoder, private val loopFrame: Long) : Decoder by inner {
    @Volatile private var closed = false

    override fun read(): PcmChunk? {
        val chunk = inner.read()
        if (chunk != null) return chunk
        if (closed) return null
        return try {
            inner.seek(loopFrame)
            inner.read()
        } catch (_: Exception) {
            null
        }
    }

    override fun close() {
        closed = true
    }
}
