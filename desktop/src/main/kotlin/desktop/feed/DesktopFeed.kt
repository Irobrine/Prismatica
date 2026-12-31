package desktop.feed

import com.prism.music.data.BestPart
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.model.Song
import com.prism.music.playback.Tempo
import desktop.data.extras.OwnBestParts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** U4 (1.9.0 check): once the feed's players are released, a coroutine that was still pending must not make a player again. */
fun feedMayApply(released: Boolean): Boolean = !released

/**
 * What the feed's screen sees of [DesktopFeed], so UI tests can inject a small fake and the shell can close it on
 * leaving the page.
 */
interface FeedController : AutoCloseable {
    val cards: StateFlow<List<DesktopFeed.Card>>
    val loading: StateFlow<DesktopFeed.Loading>
    val playing: StateFlow<Boolean>
    val paused: StateFlow<Boolean>
    val failed: StateFlow<Set<String>>
    val current: StateFlow<Int>

    fun show(index: Int)
    fun togglePause()
    fun away(on: Boolean)
    fun like(song: Song)
    fun notForMe(song: Song)
    fun playWhole(song: Song)
    fun addMore()
    override fun close()
}

/**
 * The desktop feed controller (the phone's FeedModel, without Android/ViewModel): which cards there are, where each
 * starts, and what the listener asked for (pause, away, like, "Not for me", the whole song). The cards are built by
 * [DesktopFeedSongs] from injected sources; the clips play through [FeedAudio] on its own engine/output (never the main
 * player). All state is safe to read from Compose and update from the fetch/start threads; [close] cancels the work and
 * releases the audio.
 */
class DesktopFeed(
    private val songs: DesktopFeedSongs,
    private val audio: FeedAudio = FeedAudio.None,
    private val scope: CoroutineScope? = null,
    private val callbacks: Callbacks = Callbacks(),
    /** The heat/YouTube "Most replayed" pick for a song, in ms; null when none (or unavailable). */
    private val bestPart: suspend (Song) -> Long? = { null },
    /** The listener's own best parts ("Your best part"): wins over heat and chorus. */
    private val ownBestParts: OwnBestParts? = null,
    /** The song's timed lyrics; the chorus pick is computed from them when there's no own or heat pick. */
    private val chorus: suspend (Song) -> List<LyricLine>? = { null },
    /** The song's scanned tempo, for snapping a heat/chorus pick to a bar; null when not known. */
    private val tempo: (Song) -> Tempo? = { null },
    private val dataSaving: () -> Boolean = { false },
    private val online: () -> Boolean = { true },
    /** False for tests that fill the controller by hand; the app's feed fetches at once. */
    private val autoLoad: Boolean = true,
) : FeedController {
    data class Card(val song: Song, val startMs: Long? = null)

    enum class Loading { LOADING, READY, EMPTY, OFFLINE }

    /** What the feed asks the rest of the app for (library, player, navigation). */
    data class Callbacks(
        /** Like / unlike the song (the library's own toggle). */
        val onLike: (Song) -> Unit = {},
        /** "Not for me": store the dislike. The card is removed by the controller either way. */
        val onDislike: (Song) -> Unit = {},
        /** "Play the whole song": the main player takes it from its start. */
        val onPlayWhole: (Song) -> Unit = {},
        /** The feed started sounding: Prism's own player is paused so two songs don't play at once. */
        val onPauseMain: () -> Unit = {},
    )

    private val lock = Any()
    private val job = SupervisorJob()
    private val work = CoroutineScope((scope?.coroutineContext ?: Dispatchers.Default) + job)

    private val _cards = MutableStateFlow<List<Card>>(emptyList())
    override val cards: StateFlow<List<Card>> = _cards.asStateFlow()

    private val _loading = MutableStateFlow(Loading.LOADING)
    override val loading: StateFlow<Loading> = _loading.asStateFlow()

    private val _playing = MutableStateFlow(false)
    override val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _paused = MutableStateFlow(false)
    override val paused: StateFlow<Boolean> = _paused.asStateFlow()

    private val _failed = MutableStateFlow<Set<String>>(emptySet())
    override val failed: StateFlow<Set<String>> = _failed.asStateFlow()

    private val _current = MutableStateFlow(0)
    override val current: StateFlow<Int> = _current.asStateFlow()

    private var currentIndex = 0
    @Volatile private var released = false
    private var fetching = false
    @Volatile private var away = false
    private val starting = HashSet<String>()

    init {
        audio.onFailed = { id ->
            if (!released) _failed.update { it + id }
        }
        audio.onPlaying = { isPlaying ->
            if (!released) _playing.value = isPlaying
        }
        if (autoLoad) more()
    }

    /** The card [index] settled on screen. */
    override fun show(index: Int) {
        val at = index.coerceAtLeast(0)
        synchronized(lock) {
            if (released) return
            currentIndex = at
        }
        _current.value = at
        startsAhead()
        if (FeedPreload.wantsMore(at, _cards.value.size)) more()
        apply()
    }

    override fun togglePause() {
        _paused.update { !it }
        apply()
    }

    /** Prism went to the background ([on]) or came back: the cards are quiet while away. */
    override fun away(on: Boolean) {
        synchronized(lock) { away = on }
        apply()
    }

    override fun like(song: Song) {
        callbacks.onLike(song)
    }

    /** "Not for me": Prism's dislike, and the card goes (the next one takes its place). */
    override fun notForMe(song: Song) {
        callbacks.onDislike(song)
        val newIndex: Int
        synchronized(lock) {
            _cards.update { list -> list.filter { it.song.id != song.id } }
            val size = _cards.value.size
            currentIndex = currentIndex.coerceAtMost((size - 1).coerceAtLeast(0))
            newIndex = currentIndex
        }
        _current.value = newIndex
        show(newIndex)
    }

    /** "Play the whole song": the cards stop and Prism's player takes the song from its start. */
    override fun playWhole(song: Song) {
        val first = synchronized(lock) {
            if (released) false
            else {
                released = true
                true
            }
        }
        if (!first) return
        job.cancel()
        audio.release()
        _playing.value = false
        callbacks.onPlayWhole(song)
    }

    override fun addMore() {
        if (released) return
        if (_cards.value.isEmpty()) _loading.value = Loading.LOADING
        more()
    }

    private fun more() {
        if (released) return
        synchronized(lock) {
            if (fetching) return
            fetching = true
        }
        work.launch {
            val seen = _cards.value.map { FeedPicks.key(it.song) }.toSet()
            var got = emptyList<Song>()
            try {
                // #878: the first card shows as soon as one source has it; the rest fill in behind.
                got = songs.more(seen, DesktopFeedSongs.BATCH) { s -> add(listOf(s)) }
            } catch (e: CancellationException) {
                synchronized(lock) { fetching = false }
                throw e
            } catch (e: Exception) {
                System.err.println("feed: fetch failed: $e")
            }
            synchronized(lock) { fetching = false }
            if (released) return@launch
            if (got.isNotEmpty()) add(got)
            else if (_cards.value.isEmpty()) {
                _loading.value = if (online()) Loading.EMPTY else Loading.OFFLINE
            }
        }
    }

    private fun add(more: List<Song>) {
        if (released) return
        _cards.update { existing ->
            val haveIds = existing.mapTo(HashSet()) { it.song.id }
            val keys = existing.mapTo(HashSet()) { FeedPicks.key(it.song) }
            existing + more.filter { it.id !in haveIds && keys.add(FeedPicks.key(it)) }.map { Card(it) }
        }
        _loading.value = Loading.READY
        val at = synchronized(lock) { currentIndex }
        show(at)
    }

    /** Works out where the card on screen and the next two start (the heat curve and lyrics: a moment each). */
    private fun startsAhead() {
        val list = _cards.value
        val at = synchronized(lock) { currentIndex }
        if (list.isEmpty()) return
        for (i in at..minOf(at + 2, list.lastIndex)) {
            val song = list[i].song
            if (list[i].startMs != null) continue
            val canStart = synchronized(lock) {
                !released && starting.add(song.id)
            }
            if (!canStart) continue
            work.launch {
                val fallback = FeedStart.choose(song.durationSec * 1000L, null, null, null).ms
                val ms = try {
                    resolveStartMs(song)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    fallback
                }
                if (released) return@launch
                _cards.update { cards ->
                    cards.map { if (it.song.id == song.id && it.startMs == null) it.copy(startMs = ms) else it }
                }
                apply()
            }
        }
    }

    private suspend fun resolveStartMs(song: Song): Long {
        val duration = song.durationSec * 1000L
        ownBestParts?.mine(song.id)?.let { own ->
            return FeedStart.choose(duration, own, null, null).ms
        }
        val heat = try {
            bestPart(song)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val lines = try {
            chorus(song)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val chorusMs = lines?.let { BestPart.chorusMs(it, duration, BestPart.FEED_SKIP_HEAD_MS) }
        val start = FeedStart.choose(duration, null, heat, chorusMs)
        if (start.from == FeedStart.From.DEFAULT) return start.ms
        val lineStarts = lines.orEmpty().filter { it.timeMs >= 0 && !it.isGap }.map { it.timeMs }
        val snapped = BestPart.snap(start.ms, lineStarts, tempo(song))
        return FeedStart.keepPastOpening(start.ms, snapped)
    }

    private fun apply() {
        if (!feedMayApply(released)) return
        val list = _cards.value
        if (list.isEmpty()) {
            audio.setMuted(away)
            audio.show(emptyList(), false)
            _playing.value = false
            return
        }
        val at = synchronized(lock) { currentIndex.coerceIn(0, list.lastIndex) }
        val window = FeedPreload.window(at, list.size, dataSaving())
        val failed = _failed.value
        val wanted = window.players.mapNotNull { i ->
            val card = list.getOrNull(i) ?: return@mapNotNull null
            card.startMs?.takeIf { card.song.id !in failed }?.let { FeedAudio.Want(card.song, it) }
        }.let { w ->
            // The card on screen goes first; without its start yet, nothing sounds until it has one.
            if (w.firstOrNull()?.song?.id == list[at].song.id) w else emptyList()
        }
        val play = !_paused.value && !away
        audio.setMuted(away)
        // The main player stays paused while the feed plays, and after (the listener resumes it).
        if (play && wanted.isNotEmpty()) callbacks.onPauseMain()
        audio.show(wanted, play)
        if (!play) _playing.value = false
    }

    override fun close() {
        val first = synchronized(lock) {
            if (released) false
            else {
                released = true
                true
            }
        }
        if (!first) return
        job.cancel()
        audio.release()
        _playing.value = false
    }
}
