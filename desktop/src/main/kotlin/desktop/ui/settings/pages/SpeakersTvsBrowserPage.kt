package desktop.ui.settings.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.connect.RemoteKey
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.PartyDelays
import com.prism.music.playback.together.PartyNote
import com.prism.music.playback.together.PartyWebView
import com.prism.music.playback.together.partyDelayWords
import com.prism.music.playback.together.partyName
import com.prism.music.playback.together.partyWords
import com.prism.music.tr
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.SliderRow
import com.prism.music.ui.screens.settings.SwitchRow
import desktop.connect.CastState
import desktop.connect.DesktopConnect
import desktop.connect.LocalConnect
import desktop.connect.NearbyPrism
import desktop.connect.DesktopTogether
import desktop.connect.NearbySession
import desktop.connect.TogetherState
import desktop.ui.settings.Group
import desktop.ui.settings.PageContext
import desktop.ui.settings.PageSpec
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsPageFrame
import desktop.ui.signin.Qr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable

/**
 * Settings → Speakers & TVs (desktop/devices, F3 and B35-B40): what the phone's page has that a computer can do.
 * - Play on a speaker or TV: speakers and TVs found on the home network (UPnP / DLNA, Sonos, Google Cast), and other
 *   Prisms (move what's playing there, bring it here, a TV's remote). Nothing is looked for until "Find" is pressed.
 * - Listen together (B41): host a session or join one, phones and computers alike.
 * Pairing codes and notices show over any screen (desktop.ui.connect.ConnectOverlays, from Main.kt).
 * - Control from a browser (`web_remote`) and Available for handoff (`handoff_available`), the phone's switches, off by
 *   default; on, they listen on the home network card only.
 * - Sync (plan-sync.md): the phones this computer syncs with, Sync now, Pair a device (its QR) and "Keep look and
 *   settings the same" (`sync_look_settings`, on by default per D3); with a phone paired, "Show what plays on your other
 *   device" (`live_view`, off by default: desktop.ui.live).
 */
object SpeakersTvsBrowserPage : PageSpec {
    override val keys = listOf("web_remote", "handoff_available", "sync_look_settings", "live_view", "party_delays")

    override fun value(s: AppSettings): String =
        listOfNotNull(if (s.webRemote) tr(R.string.browser_remote_on) else null, if (s.handoffAvailable) tr(R.string.root_handoff_on) else null)
            .joinToString(" · ").ifEmpty { tr(R.string.root_connect_short) }

    @Composable
    override fun Content(ctx: PageContext) {
        val connect = LocalConnect.current
        SettingsPageFrame(SettingsPage.SPEAKERS_TVS_BROWSER, ctx, keys) {
            if (connect != null) Devices(connect)
            if (connect != null) Together(connect, ctx)
            if (connect != null) Group(tr(R.string.d_play_on_a_pc)) { PhonePlayback(connect) }
            Group(tr(R.string.cn_browser_remote)) {
                SwitchRow(
                    tr(R.string.control_from_a_browser), ctx.s.webRemote, info = tr(R.string.play_search_and_see_the_queue),
                    changed = ctx.s.webRemote != ctx.d.webRemote,
                ) { ctx.prefs.setWebRemote(it) }
                if (ctx.s.webRemote && connect != null) BrowserRemote(connect)
            }
            Group(tr(R.string.handoff)) {
                SwitchRow(
                    tr(R.string.available_for_handoff), ctx.s.handoffAvailable, info = tr(R.string.other_devices_with_prism_on_this),
                    changed = ctx.s.handoffAvailable != ctx.d.handoffAvailable,
                ) { ctx.prefs.setHandoffAvailable(it) }
            }
            // Phone/desktop sync (plan-sync.md section Q): the phones synced with, Sync now, Pair a device, D3's switch.
            desktop.ui.sync.SyncGroup(
                ctx.actions.sync, ctx.s, ctx.d,
                liveView = {
                    SwitchRow(
                        tr(R.string.live_view), ctx.s.behavior.liveView, info = tr(R.string.d_live_view_info),
                        changed = ctx.s.behavior.liveView != ctx.d.behavior.liveView,
                    ) { ctx.prefs.setLiveView(it) }
                },
            ) { ctx.prefs.setSyncLookSettings(it) }
        }
    }
}

/** Phone → PC playback streaming: what a paired phone is playing here, or how to turn it on there. */
@Composable
private fun PhonePlayback(connect: DesktopConnect) {
    val server = connect.playback ?: return
    val playing by server.playing.collectAsState()
    val p = playing
    if (p == null) {
        LinkRow(tr(R.string.d_phone_stream_waiting), value = tr(R.string.d_phone_stream_waiting_info), action = true) {}
        return
    }
    val stateWord = when (p.state) {
        com.prism.music.sync.link.PcStreamWire.STATE_PLAYING -> tr(R.string.d_phone_stream_playing)
        com.prism.music.sync.link.PcStreamWire.STATE_BUFFERING -> tr(R.string.d_phone_stream_buffering)
        com.prism.music.sync.link.PcStreamWire.STATE_PAUSED -> tr(R.string.d_phone_stream_paused)
        com.prism.music.sync.link.PcStreamWire.STATE_STARVED -> tr(R.string.d_phone_stream_starved)
        else -> tr(R.string.d_phone_stream_ended)
    }
    val rate = java.text.DecimalFormat("0.#").format(p.sampleRate / 1000.0)
    val format = if (p.codec == com.prism.music.sync.link.PcStreamWire.CODEC_OPUS) {
        tr(R.string.d_phone_stream_opus, p.kbps)
    } else {
        tr(R.string.d_phone_stream_format, rate, p.channels)
    }
    val buffered = tr(R.string.d_phone_stream_buffered, java.text.DecimalFormat("0.0").format(p.bufferedMs / 1000.0))
    val extra = if (p.underruns > 0) " · " + tr(R.string.d_phone_stream_underruns, p.underruns) else ""
    LinkRow(p.peerName, value = "$stateWord · $format · $buffered$extra", action = true, enabled = false) {}
    val now = p.now
    if (now != null && now.title.isNotBlank()) {
        val sub = listOfNotNull(now.artist.takeIf { it.isNotBlank() }, now.album.takeIf { it.isNotBlank() }).joinToString(" · ")
        LinkRow(now.title, value = sub.ifBlank { null }, enabled = false) {}
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ server.command(com.prism.music.sync.link.PcStreamWire.CMD_PREVIOUS) }) { Text(tr(R.string.previous_song)) }
            TextButton({
                val cmd = if (now.playing) com.prism.music.sync.link.PcStreamWire.CMD_PAUSE else com.prism.music.sync.link.PcStreamWire.CMD_PLAY
                server.command(cmd)
            }) { Text(if (now.playing) tr(R.string.widget_pause) else tr(R.string.widget_play)) }
            TextButton({ server.command(com.prism.music.sync.link.PcStreamWire.CMD_NEXT) }) { Text(tr(R.string.next_song)) }
            if (now.songId.isNotBlank()) TextButton({
                server.command(com.prism.music.sync.link.PcStreamWire.CMD_LIKE, if (now.liked) 0L else 1L)
            }) { Text(if (now.liked) tr(R.string.liked) else tr(R.string.widget_like)) }
        }
        if (now.upNext.isNotEmpty()) {
            Text(tr(R.string.d_phone_up_next), Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 2.dp), style = MaterialTheme.typography.titleSmall)
            for (item in now.upNext.take(10)) {
                LinkRow(item.title, value = item.artist.ifBlank { null }, action = true) { server.command(com.prism.music.sync.link.PcStreamWire.CMD_PLAY_QUEUED, item.index.toLong()) }
            }
        }
    }
}
@Composable
private fun Devices(connect: DesktopConnect) {
    var looking by remember { mutableStateOf(false) }
    DisposableEffect(looking) {
        val look: Closeable? = if (looking) connect.look() else null
        onDispose { look?.close() }
    }
    val cast by connect.cast.state.collectAsState()
    val renderers by connect.cast.renderers.collectAsState()
    val prisms by connect.nearby.prisms.collectAsState()
    var open by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun inBackground(block: () -> Unit) { scope.launch { withContext(Dispatchers.IO) { block() } } }
    Group(tr(R.string.play_on_a_speaker_or_tv)) {
        when (val c = cast) {
            is CastState.Casting -> LinkRow(tr(R.string.stop_casting), value = c.renderer.name, action = true) { connect.cast.disconnect() }
            is CastState.Connecting -> LinkRow(c.renderer.name, value = tr(R.string.looking_on_this_network), action = true) { connect.cast.disconnect() }
            CastState.Idle -> Unit
        }
        if (!looking) {
            LinkRow(tr(R.string.d_find_devices), info = tr(R.string.d_find_devices_info), action = true) { looking = true }
        } else {
            if (renderers.isEmpty() && prisms.isEmpty()) LinkRow(tr(R.string.looking_on_this_network), action = true) {}
            for (r in renderers) {
                LinkRow(r.name, value = r.detail, action = true, enabled = (cast as? CastState.Casting)?.renderer?.id != r.id) { connect.cast.connect(r) }
            }
        }
    }
    if (looking && prisms.isNotEmpty()) Group(tr(R.string.prism_devices)) {
        for (d in prisms) {
            LinkRow(d.name, value = if (d.tv) tr(R.string.d_prism_tv) else null) { open = if (open == d.key) null else d.key }
            if (open == d.key) PrismActions(connect, d, ::inBackground)
        }
    }
}

@Composable
private fun PrismActions(connect: DesktopConnect, d: NearbyPrism, inBackground: (() -> Unit) -> Unit) {
    val busy by connect.handoff.busy.collectAsState()
    LinkRow(tr(R.string.d_move_to, d.name), value = busy, enabled = busy == null, action = true) { inBackground { connect.handoff.moveTo(d) } }
    LinkRow(tr(R.string.bring_here), enabled = busy == null, action = true) { inBackground { connect.handoff.bringFrom(d) } }
    if (d.tv) {
        LinkRow(tr(R.string.play_pause), action = true) { inBackground { connect.handoff.remote(d, RemoteKey.TOGGLE) } }
        LinkRow(tr(R.string.next_song), action = true) { inBackground { connect.handoff.remote(d, RemoteKey.NEXT) } }
        LinkRow(tr(R.string.previous_song), action = true) { inBackground { connect.handoff.remote(d, RemoteKey.PREVIOUS) } }
    }
}

@Composable
private fun BrowserRemote(connect: DesktopConnect) {
    val running by connect.webRemote.running.collectAsState()
    var tick by remember { mutableIntStateOf(0) }
    // A browser pairing (its code used, a new one made) or forgetting changes the auth: the rows follow it.
    LaunchedEffect(connect) {
        while (true) {
            delay(1_000)
            val c = connect.webRemote.auth.changes.get()
            if (c != tick) tick = c
        }
    }
    val address = connect.remoteAddress
    val line = address ?: if (running) tr(R.string.connect_to_wi_fi_to_use) else tr(R.string.couldn_t_start_try_switching_it)
    LinkRow(tr(R.string.address), value = line, action = true) { address?.let(::copy) }
    val code = remember(tick, running) { connect.webRemote.auth.code }
    LinkRow(tr(R.string.pairing_code), value = tr(R.string.one_browser_per_code, code.take(3), code.drop(3)), action = true) {
        connect.webRemote.auth.newCode(); tick = connect.webRemote.auth.changes.get()
    }
    val browsers = remember(tick, running) { connect.webRemote.auth.browsers() }
    if (browsers.isEmpty()) LinkRow(tr(R.string.cn_paired_browsers), value = tr(R.string.cn_no_browsers), action = true) {}
    for (b in browsers) LinkRow(tr(R.string.unpair, b.name), action = true) { connect.webRemote.auth.forget(b.id); tick = connect.webRemote.auth.changes.get() }
}

/**
 * Listen Together (B41): host a session phones and computers on the home network join with its code, or join one
 * (sessions show up here while "Find" looks; any can be joined by its address).
 */
@Composable
private fun Together(connect: DesktopConnect, ctx: PageContext) {
    val together = connect.together
    val state by together.state.collectAsState()
    val nearby by together.nearby.collectAsState()
    var joining by remember { mutableStateOf<NearbySession?>(null) }
    var byAddress by remember { mutableStateOf(false) }
    Group(tr(R.string.listen_together)) {
        when (val s = state) {
            TogetherState.Idle -> {
                val news by together.lastNews.collectAsState()
                news?.let { LinkRow(it, action = true) {} }
                // (Known again whenever the queue is another one.)
                val on by connect.player.state.collectAsState()
                if (on.queueKey.let { together.ownWaits }) LinkRow(tr(R.string.queue_bring_back), action = true) { connect.inBackground { together.bringQueueBack() } }
                LinkRow(tr(R.string.start_a_session), info = tr(R.string.friends_on_this_wi_fi_join) + "\n" + tr(R.string.party_waits), action = true) { connect.inBackground { together.host() } }
                for (n in nearby) LinkRow(tr(R.string.join, n.name), value = tr(R.string.tap_to_join_with_their_code), action = true) { joining = n }
                LinkRow(tr(R.string.join_with_an_address), action = true) { byAddress = true }
                desktop.ui.connect.PartyLinkRows(together) { desktop.ui.connect.lineUpOf(connect.player.state.value) }
            }
            is TogetherState.ByLink -> desktop.ui.connect.ByLinkRows(together, s, connect::inBackground, ::copy)
            is TogetherState.Joining -> LinkRow(tr(R.string.joining, s.hostName), action = true) {}
            is TogetherState.Hosting -> {
                LinkRow(tr(R.string.session_code), value = listOfNotNull(s.code, s.address).joinToString(" · "), action = true) { copy(s.code) }
                if (s.newGuestsFrom > 0) {
                    // (Looked at again every second until new guests may join.)
                    val now by produceState(System.currentTimeMillis(), s.newGuestsFrom) {
                        while (value < s.newGuestsFrom) { kotlinx.coroutines.delay(1_000); value = System.currentTimeMillis() }
                    }
                    if (now < s.newGuestsFrom) {
                        val at = java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)
                            .format(java.time.Instant.ofEpochMilli(s.newGuestsFrom).atZone(java.time.ZoneId.systemDefault()))
                        LinkRow(tr(R.string.party_guessing_seen, at), action = true) {}
                    }
                }
                if (s.guests.isEmpty()) LinkRow(tr(R.string.listening_2, "0"), value = tr(R.string.no_one_yet), action = true) {}
                else for (p in s.people) LinkRow(partyName(p, 0), value = partyWords(p, 0, s.people.firstOrNull()?.name.orEmpty()), action = true) {}
                AddedSongs(connect, s.addedBy)
                BluetoothDelay(connect, ctx)
                SwitchRow(tr(R.string.guests_can_control_playback), s.guestsControl, info = tr(R.string.play_pause_and_skip_from_their)) { together.setGuestsControl(it) }
                WebGuests(together, s.web)
                LinkRow(tr(R.string.end_session), action = true) { connect.inBackground { together.leave() } }
            }
            is TogetherState.Guest -> {
                LinkRow(tr(R.string.s_session, s.hostName), value = s.now?.songs?.firstOrNull()?.title ?: tr(R.string.nothing_playing_yet), action = true) {}
                SwitchRow(tr(R.string.play_here_too), s.listenHere, info = tr(R.string.the_same_music_plays_on_this, s.hostName)) { together.setListenHere(it) }
                if (s.listenHere && !s.inSync) {
                    LinkRow(tr(R.string.out_of_step), value = tr(R.string.you_paused_or_played_something_else, s.hostName), action = true) { together.resync() }
                }
                if (s.listenHere && s.inSync) LinkRow(
                    tr(R.string.party_you), value = partyWords(s.step, s.note, here = true, hostName = s.hostName),
                    info = if (s.note == PartyNote.ROUGH) tr(R.string.party_roughly_info) else null, action = true,
                ) {}
                for (p in s.people) if (p.id != s.you) LinkRow(partyName(p, s.you), value = partyWords(p, s.you, s.hostName), action = true) {}
                for (song in s.now?.songs.orEmpty().take(9)) s.now?.addedBy?.get(song.id)?.let { by -> LinkRow(song.title, value = tr(R.string.party_added_by, by), action = true) {} }
                if (s.listenHere && !s.older) BluetoothDelay(connect, ctx)
                if (s.now?.canControl == true) {
                    LinkRow(tr(R.string.play_pause), action = true) { together.control(if (s.now.playing) "pause" else "play") }
                    LinkRow(tr(R.string.next_song), action = true) { together.control("next") }
                    LinkRow(tr(R.string.previous_song), action = true) { together.control("previous") }
                }
                LinkRow(tr(R.string.leave), info = if (s.listenHere) tr(R.string.party_link_queue_back) else null, action = true) { connect.inBackground { together.leave() } }
            }
        }
    }
    if (joining != null || byAddress) {
        JoinDialog(together, joining) { joining = null; byAddress = false }
    }
}

/**
 * "Let guests suggest songs from a browser" (1.9.1; [web] null: it's off): the switch, how friends get in (the QR code, the
 * address and the guest code), "Add suggestions without asking", and what waits for a yes or a no.
 */
@Composable
internal fun WebGuests(together: DesktopTogether, web: PartyWebView?) {
    SwitchRow(tr(R.string.party_web_switch), web != null, info = tr(R.string.party_web_info)) { together.setWebGuests(it) }
    web ?: return
    val link = web.link
    val page = web.page
    if (link == null || page == null) LinkRow(tr(R.string.connect_to_wi_fi_to_use), action = true) {}
    else {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Qr(link, Modifier)
            Text(tr(R.string.party_web_scan), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
        }
        LinkRow(tr(R.string.address), value = page, action = true) { copy(page) }
        LinkRow(tr(R.string.party_web_code), value = "${web.code.take(3)} ${web.code.drop(3)}", action = true) { copy(web.code) }
        if (web.guessed) LinkRow(tr(R.string.party_web_new_code), action = true) {}
    }
    SwitchRow(tr(R.string.party_web_auto), web.auto) { together.setWebAuto(it) }
    if (web.waiting.isNotEmpty()) Text(tr(R.string.party_web_waiting, web.waiting.size), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.titleSmall)
    for (s in web.waiting) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val add = tr(R.string.add)
        val no = tr(R.string.party_web_no_button)
        Column(Modifier.weight(1f)) {
            Text(s.song.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
            Text(s.song.artistText, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            Text(tr(R.string.party_web_from, s.by), style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
        // (Several songs may wait: a screen reader says which one each button is about.)
        TextButton({ together.answerSuggestion(s.id, false) }, Modifier.semantics { contentDescription = "$no: ${s.song.title}" }) { Text(no) }
        TextButton({ together.answerSuggestion(s.id, true) }, Modifier.semantics { contentDescription = "$add: ${s.song.title}" }) { Text(add) }
    }
}

/** The host's queue, as far as guests added to it: who wanted which song. */
@Composable
private fun AddedSongs(connect: DesktopConnect, addedBy: Map<String, String>) {
    if (addedBy.isEmpty()) return
    val state by connect.player.state.collectAsState()
    val ahead = listOfNotNull(state.current) + state.coming.mapNotNull { state.queue.getOrNull(it) }
    for (song in ahead.filter { it.id in addedBy }.take(8)) LinkRow(song.title, value = tr(R.string.party_added_by, addedBy.getValue(song.id)), action = true) {}
}

/** "Bluetooth delay" of the sound device Windows plays to now, kept for each (`party_delays`). */
@Composable
private fun BluetoothDelay(connect: DesktopConnect, ctx: PageContext) {
    // (Windows switches devices while the page is open: looked at again every second.)
    val output by produceState(connect.together.output()) { while (true) { kotlinx.coroutines.delay(1_000); value = connect.together.output() } }
    val (key, name) = output ?: return
    val ms = ctx.s.behavior.partyDelays[key] ?: 0
    fun stepped(v: Float) = Math.round(v / 5f) * 5
    SliderRow(
        tr(R.string.bluetooth_delay), ms.toFloat(), -PartyDelays.MAX_MS.toFloat()..PartyDelays.MAX_MS.toFloat(),
        { "$name · ${partyDelayWords(stepped(it))}" }, info = tr(R.string.bluetooth_delay_info), changed = ms != 0,
    ) { ctx.prefs.setPartyDelay(key, stepped(it)) }
}

@Composable
private fun JoinDialog(together: DesktopTogether, session: NearbySession?, done: () -> Unit) {
    var address by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val label = session?.name ?: tr(R.string.a_session)
    AlertDialog(
        onDismissRequest = done,
        title = { Text(if (session != null) tr(R.string.join, session.name) else tr(R.string.join_with_an_address)) },
        text = {
            Column {
                if (session == null) OutlinedTextField(address, { address = it.trim().take(60) }, label = { Text(tr(R.string.address_on_the_host_s_screen)) }, singleLine = true)
                OutlinedTextField(code, { v -> code = v.filter { it.isDigit() }.take(4) }, label = { Text(tr(R.string.session_code)) }, singleLine = true)
                problem?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton({
                val (host, port) = session?.let { it.host to it.port } ?: hostAndPort(address)
                busy = true
                scope.launch {
                    problem = together.join(host, port, code, label)
                    busy = false
                    if (problem == null) done()
                }
            }, enabled = !busy && code.length == 4 && (session != null || address.isNotBlank())) { Text(tr(R.string.join_2)) }
        },
        dismissButton = { TextButton(done) { Text(tr(R.string.cancel)) } },
    )
}

/** "192.168.1.5" or "192.168.1.5:47312", as a host's screen shows it. */
internal fun hostAndPort(typed: String): Pair<String, Int> {
    val t = typed.trim()
    val colon = t.lastIndexOf(':')
    val port = if (colon > 0) t.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } else null
    return (if (port != null) t.substring(0, colon) else t) to (port ?: DesktopTogether.PORT)
}

private fun copy(text: String) {
    runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null) }
}
