package desktop.feed

import com.prism.music.data.model.Song
import desktop.player.AudioEngine
import desktop.player.AudioOutput
import desktop.player.Deck
import desktop.player.DeckListener
import desktop.player.Decoder
import desktop.player.PcmChunk
import desktop.player.Track
import desktop.player.TrackOpener
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

/**
 * The feed's small clip players, apart from Prism's player: one player per card that has one ([FeedPreload]: the card on
 * screen and the preloaded next), each playing [FeedStart.CLIP_MS] from the card's start, looped. Not the main player:
 * no queue, no history, no media keys. The controller talks only to this interface, so tests can hand in a fake or
 * [None]; [DefaultFeedAudio] is the real one over [TrackOpener] and a fresh [AudioOutput]/[AudioEngine] per card.
 */
interface FeedAudio : Closeable {
    /** A card the window wants a player for. */
    data class Want(val song: Song, val startMs: Long)

    /** Songs with a player now (including the preloaded next); at most two. */
    val held: Set<String>

    /** A card's song couldn't be played (after one retry with a fresh link). */
    var onFailed: (String) -> Unit
    /** Whether the card on screen is sounding. */
    var onPlaying: (Boolean) -> Unit

    /** Mutes or unmutes without stopping (the window away / hidden). */
    fun setMuted(muted: Boolean) {}

    /**
     * The window moved or changed: [wanted] are the cards that should have a player (the first is the one on screen),
     * [play] whether the card on screen plays. Players of other cards are released; the others wait, paused at their
     * clip's start.
     */
    fun show(wanted: List<Want>, play: Boolean)

    /** Releases every player (leaving the feed, or handing a song to Prism's player). */
    fun release()

    override fun close() = release()

    /** No audio at all (tests of the controller without sound). */
    object None : FeedAudio {
        override val held: Set<String> = emptySet()
        override var onFailed: (String) -> Unit = {}
        override var onPlaying: (Boolean) -> Unit = {}
        override fun show(wanted: List<Want>, play: Boolean) {}
        override fun release() {}
    }
}

/**
 * A decoder over one clip of a song, trimmed to [clipMs] from [startMs], optionally looping at the clip's end. The
 * wrapped decoder is already positioned at [startMs] (the opener does the seek). Frame times in returned chunks are
 * virtual and continuous across loops, so the deck sees one gapless stream; seeking to frame 0 restarts the clip.
 */
class ClipLoopDecoder(
    private val inner: Decoder,
    startMs: Long,
    clipMs: Long,
    private val loop: Boolean = true,
    /** False when a [Track] around this decoder closes the original track (avoid double close). */
    private val closeInner: Boolean = true,
) : Decoder by inner {
    private val rate = inner.sampleRate.coerceAtLeast(1)
    private val startFrame = (startMs.coerceAtLeast(0) * rate / 1000L)
    private val clipFrames = (clipMs.coerceAtLeast(0) * rate / 1000L).coerceAtLeast(1L)
    private var loops = 0L
    private var gotInLoop = false

    override val durationFrames: Long get() = clipFrames

    override fun seek(frame: Long) {
        val f = frame.coerceAtLeast(0)
        loops = f / clipFrames
        val inside = f % clipFrames
        gotInLoop = false
        inner.seek(startFrame + inside)
    }

    override fun read(): PcmChunk? {
        while (true) {
            val c = inner.read()
            if (c == null) {
                if (!rewind()) return null
                continue
            }
            val clipEnd = startFrame + clipFrames
            if (c.startFrame + c.frames <= startFrame) continue
            if (c.startFrame >= clipEnd) {
                if (!rewind()) return null
                continue
            }
            val from = maxOf(0, (startFrame - c.startFrame).toInt())
            val available = c.frames - from
            if (available <= 0) continue
            val toClipEnd = (clipEnd - (c.startFrame + from)).toInt().coerceAtLeast(0)
            val take = minOf(available, toClipEnd)
            if (take <= 0) {
                if (!rewind()) return null
                continue
            }
            val absStart = c.startFrame + from
            val virtualStart = loops * clipFrames + (absStart - startFrame)
            val data = if (from == 0 && take == c.frames) c.data else {
                val out = FloatArray(take * 2)
                System.arraycopy(c.data, from * 2, out, 0, take * 2)
                out
            }
            gotInLoop = true
            return PcmChunk(data, take, virtualStart)
        }
    }

    private fun rewind(): Boolean {
        if (!loop || !gotInLoop || loops >= MAX_LOOPS) return false
        return try {
            inner.seek(startFrame)
            loops++
            gotInLoop = false
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun close() {
        if (closeInner) inner.close()
    }

    companion object {
        private const val MAX_LOOPS = 10_000_000L
    }
}

/**
 * The real feed audio: [TrackOpener] + a separate [AudioEngine] and [AudioOutput] per held card (the same pieces
 * TransitionPreview uses), never the main player. Each card opens at its card start, plays/Loops a [FeedStart.CLIP_MS]
 * clip, ramps in on its first play, pauses/resumes at its place, and is muted without stopping when asked. The next
 * card is opened and preloaded (decoded up to the deck's buffer) but stays paused until it becomes the card on screen.
 * One retry with a fresh link when opening fails; then [onFailed].
 */
class DefaultFeedAudio(
    private val opener: TrackOpener,
    /** A fresh output per held card (the computer's device, or a silent one in tests). */
    private val output: () -> AudioOutput,
    /** Prism's own volume, 0..1 (the player's slider), applied to each card's engine. */
    private val volume: () -> Float = { 1f },
    private val clipMs: Long = FeedStart.CLIP_MS,
    private val loopClip: Boolean = true,
    private val rampMs: Long = RAMP_MS,
    override var onFailed: (String) -> Unit = {},
    override var onPlaying: (Boolean) -> Unit = {},
) : FeedAudio {
    private class Slot(val id: String, val want: FeedAudio.Want) {
        @Volatile var engine: AudioEngine? = null
        @Volatile var released = false
        @Volatile var started = false
        @Volatile var failed = false
    }

    private val lock = Any()
    private val slots = LinkedHashMap<String, Slot>()
    private var currentId: String? = null
    private var playWanted = false
    @Volatile private var muted = false
    private val keys = AtomicLong(1)

    override val held: Set<String> get() = synchronized(lock) { slots.keys.toSet() }

    private fun targetVolume(): Float = runCatching { volume() }.getOrDefault(1f).let {
        if (it.isFinite()) it.coerceIn(0f, 1f) else 0f
    }

    override fun show(wanted: List<FeedAudio.Want>, play: Boolean) {
        val dedup = LinkedHashMap<String, FeedAudio.Want>()
        for (w in wanted) dedup.putIfAbsent(w.song.id, w)
        val stopping = ArrayList<AudioEngine>()
        val resetting = ArrayList<Slot>()
        val opening = ArrayList<Slot>()
        synchronized(lock) {
            val keep = dedup.keys
            val removed = slots.entries.filter { it.key !in keep }
            for ((id, slot) in removed) {
                slots.remove(id)
                slot.released = true
                slot.engine?.let { stopping += it; slot.engine = null }
            }
            for ((id, want) in dedup) {
                val had = slots[id]
                if (had != null && had.want.startMs != want.startMs) {
                    slots.remove(id)
                    had.released = true
                    had.engine?.let { stopping += it; had.engine = null }
                }
                if (!slots.containsKey(id)) {
                    val slot = Slot(id, want)
                    slots[id] = slot
                    opening += slot
                }
            }
            val oldId = currentId
            val now = dedup.keys.firstOrNull()
            if (oldId != now) {
                val old = oldId?.let { slots[it] }
                if (old != null && old.engine != null) resetting += old
                currentId = now
            }
            playWanted = play
        }
        stopping.forEach { closeEngine(it) }
        resetting.forEach { resetSlot(it) }
        opening.forEach { launchOpen(it) }
        applyPlayback()
    }

    private fun resetSlot(slot: Slot) {
        val e = slot.engine ?: return
        slot.started = false
        runCatching { e.pause() }
        runCatching {
            e.decks[0].seek(0)
            e.flush(1, slot.want.startMs * 1000.0)
        }
    }

    private fun applyPlayback() {
        val actions = ArrayList<() -> Unit>()
        synchronized(lock) {
            val now = currentId
            val play = playWanted
            for ((id, slot) in slots) {
                val e = slot.engine ?: continue
                val shouldPlay = play && id == now
                if (shouldPlay) {
                    if (!e.isPlaying) {
                        val ramp = !slot.started
                        val vol = targetVolume()
                        val mute = muted
                        actions += {
                            runCatching {
                                e.volume = vol
                                e.silent = mute
                                if (ramp) {
                                    e.fadeTo(0f, 0)
                                    e.play()
                                    e.fadeTo(1f, rampMs)
                                } else {
                                    e.play()
                                }
                            }
                        }
                        slot.started = true
                    }
                } else if (e.isPlaying) {
                    actions += { runCatching { e.pause() } }
                }
            }
        }
        actions.forEach { it() }
        updatePlaying()
    }

    private fun launchOpen(slot: Slot) {
        Thread({
            var opened: Track? = null
            var engine: AudioEngine? = null
            try {
                var attempts = 0
                var lastError: Throwable? = null
                while (attempts < 2 && opened == null) {
                    attempts++
                    try {
                        opened = opener.open(slot.want.song, slot.want.startMs, keys.getAndIncrement())
                    } catch (e: Exception) {
                        lastError = e
                        if (attempts == 1) runCatching { opener.forget(slot.want.song, refused = false, unavailable = false) }
                    }
                }
                val src = opened ?: throw lastError ?: IllegalStateException("could not open ${slot.want.song.id}")
                val clipped = ClipLoopDecoder(src.decoder, slot.want.startMs, clipMs, loopClip, closeInner = false)
                val wrapped = Track(src.key, clipped, src.format) { src.close() }
                val e = AudioEngine(output()).also { engine = it }
                e.volume = targetVolume()
                e.silent = muted
                e.decks[0].listener = object : DeckListener {
                    override fun onDecodeError(deck: Deck, key: Long, error: Exception, decodedUs: Long) {
                        Thread({ failSlot(slot, e) }, "prism-feed-fail-${slot.id}").apply { isDaemon = true; start() }
                    }
                }
                e.flush(1, slot.want.startMs * 1000.0)
                e.decks[0].load(wrapped)
                val accepted = synchronized(lock) {
                    if (slot.released || slots[slot.id] !== slot) false
                    else {
                        slot.engine = e
                        true
                    }
                }
                if (!accepted) {
                    closeEngine(e)
                    engine = null
                    return@Thread
                }
                applyPlayback()
            } catch (_: Throwable) {
                engine?.let { closeEngine(it) }
                opened?.let { runCatching { it.close() } }
                failSlot(slot, null)
            }
        }, "prism-feed-open-${slot.id}").apply { isDaemon = true; start() }
    }

    private fun failSlot(slot: Slot, engine: AudioEngine?) {
        var oldEngine: AudioEngine? = null
        var isCurrent = false
        synchronized(lock) {
            if (slot.failed) return
            slot.failed = true
            oldEngine = slot.engine ?: engine
            if (slot.engine === oldEngine) slot.engine = null
            if (currentId == slot.id) isCurrent = true
        }
        oldEngine?.let { closeEngine(it) }
        if (slot.released) return
        runCatching { onFailed(slot.want.song.id) }
        if (isCurrent) runCatching { onPlaying(false) }
    }

    private fun updatePlaying() {
        val playing = synchronized(lock) {
            val id = currentId
            playWanted && id != null && slots[id]?.engine?.isPlaying == true
        }
        runCatching { onPlaying(playing) }
    }

    override fun setMuted(muted: Boolean) {
        val engines = synchronized(lock) {
            this.muted = muted
            slots.values.mapNotNull { it.engine }
        }
        for (e in engines) runCatching { e.silent = muted }
    }

    override fun release() {
        val engines = ArrayList<AudioEngine>()
        synchronized(lock) {
            for (slot in slots.values) {
                slot.released = true
                slot.engine?.let { engines += it }
                slot.engine = null
            }
            slots.clear()
            currentId = null
            playWanted = false
        }
        engines.forEach { closeEngine(it) }
        runCatching { onPlaying(false) }
    }

    private fun closeEngine(engine: AudioEngine) {
        runCatching { engine.pause() }
        runCatching { engine.close() }
    }

    companion object {
        /** How the card's volume comes up on its first play. */
        const val RAMP_MS = 200L
    }
}
