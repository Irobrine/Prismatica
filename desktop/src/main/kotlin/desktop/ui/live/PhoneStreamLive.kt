package desktop.ui.live

import com.prism.music.sync.link.PcStreamWire
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveDevice
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveSong
import com.prism.music.sync.live.LiveState
import com.prism.music.sync.live.LiveWhy
import desktop.player.PlayerController
import desktop.sync.PhoneNowPlaying
import desktop.sync.PlaybackStreamServer
import desktop.sync.PlayingFromPhone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The phone's Play-on-a-PC stream as this computer's ordinary player: its NOW_PLAYING metadata, queue and transport
 * buttons become a [LiveRemote], so the desktop's own player bar, full player, lyrics, Up next and media keys show and
 * control the phone exactly as they do this computer's songs. Used alongside (and preferred over) the sync live view
 * whenever a phone is streaming to this PC, so it needs no separate switch and works with the phone's screen off.
 */
class PhoneStreamLive(
    private val server: PlaybackStreamServer,
    private val player: PlayerController,
    scope: CoroutineScope,
    private val time: () -> Long = LiveClock::steady,
) : LiveRemote {
    private val _state = MutableStateFlow<LiveState>(LiveState.None)
    override val state: StateFlow<LiveState> = _state.asStateFlow()
    override val canPlayHere: Boolean get() = false
    override val takesKeysWhenPaused: Boolean get() = true

    private var lastNow: PhoneNowPlaying? = null
    private var lastClock: LiveClock? = null
    private var lastSpeed = 0f
    private var lastBuffering = false

    init {
        scope.launch(Dispatchers.Default) {
            combine(server.playing, player.state) { p, ps -> p to ps }.collect { (p, ps) ->
                update(p, ps.volume, ps.playing && ps.current != null)
            }
        }
    }

    private fun update(p: PlayingFromPhone?, localVolume: Float, localPlaying: Boolean) {
        val now = p?.now
        if (p == null || now == null || now.title.isBlank()) {
            lastNow = null
            lastClock = null
            lastSpeed = 0f
            lastBuffering = false
            if (_state.value != LiveState.None) _state.value = LiveState.None
            return
        }
        val buffering = p.state == PcStreamWire.STATE_BUFFERING || p.state == PcStreamWire.STATE_STARVED
        val speed = if (now.playing && !buffering) 1f else 0f
        val sameSong = lastNow != null && lastNow?.songId == now.songId && lastNow?.title == now.title && lastNow?.durationMs == now.durationMs
        val predicted = if (sameSong) lastClock?.position(time()) ?: now.positionMs else now.positionMs
        // A periodic position report that matches our running clock keeps it (no snap); a seek or a new song starts anew.
        val continuous = sameSong && kotlin.math.abs(predicted - now.positionMs) < 2_000L
        val clock = if (lastClock != null && continuous && lastSpeed == speed && lastBuffering == buffering) {
            lastClock!!
        } else {
            val pos = if (continuous) predicted else now.positionMs
            LiveClock(pos, time(), speed, now.durationMs).also {
                lastClock = it
                lastNow = now
                lastSpeed = speed
                lastBuffering = buffering
            }
        }
        if (lastNow != now) lastNow = now
        val device = LiveDevice(p.peerId, p.peerName, computer = false)
        val song = LiveSong(
            id = now.songId.takeIf { it.isNotBlank() },
            title = now.title,
            artist = now.artist,
            cover = null,
            kind = if (now.songId.startsWith("local:")) LiveKind.FILE else LiveKind.SONG,
        )
        val coming = now.upNext.map { item ->
            LiveSong(
                id = item.songId.takeIf { it.isNotBlank() },
                title = item.title,
                artist = item.artist,
                kind = if (item.songId.startsWith("local:")) LiveKind.FILE else LiveKind.SONG,
            )
        }
        val liveNow = LiveNow(
            device = device,
            song = song,
            playing = now.playing,
            buffering = buffering,
            clock = clock,
            durationMs = now.durationMs,
            coming = coming,
            volume = (localVolume.coerceIn(0f, 1f) * 100).roundToInt(),
            liked = now.liked,
        )
        val next = if (localPlaying) LiveState.Also(liveNow) else LiveState.Elsewhere(liveNow)
        if (_state.value != next) _state.value = next
    }

    private fun send(command: String, arg: Long = 0): LiveResult =
        if (server.command(command, arg)) LiveResult.Done else LiveResult.Failed(LiveWhy.NOTHING_SHOWN)

    override suspend fun play(): LiveResult = send(PcStreamWire.CMD_PLAY)
    override suspend fun pause(): LiveResult = send(PcStreamWire.CMD_PAUSE)
    override suspend fun next(): LiveResult = send(PcStreamWire.CMD_NEXT)
    override suspend fun previous(): LiveResult = send(PcStreamWire.CMD_PREVIOUS)
    override suspend fun seekTo(ms: Long): LiveResult = send(PcStreamWire.CMD_SEEK_TO, ms.coerceAtLeast(0))
    override suspend fun setLiked(liked: Boolean): LiveResult = send(PcStreamWire.CMD_LIKE, if (liked) 1L else 0L)
    override suspend fun setVolume(level: Int): LiveResult {
        if (server.playing.value?.now == null) return LiveResult.Failed(LiveWhy.NOTHING_SHOWN)
        player.setVolume(level.coerceIn(0, 100) / 100f)
        return LiveResult.Done
    }
    override suspend fun playComing(index: Int, song: LiveSong): LiveResult {
        val item = server.playing.value?.now?.upNext?.getOrNull(index) ?: return LiveResult.Failed(LiveWhy.GONE)
        return send(PcStreamWire.CMD_PLAY_QUEUED, item.index.toLong())
    }
    override suspend fun playHere(): LiveResult = LiveResult.Failed(LiveWhy.REFUSED)
}
