package com.prism.music.ui.player

import com.prism.music.R
import com.prism.music.tr
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.launch
import com.prism.music.ui.components.PrismSlider
import com.prism.music.ui.components.PrismTextButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import com.prism.music.playback.VideoSyncState
import com.prism.music.data.prefs.SleepTimerPrefs
import com.prism.music.ui.components.PrismTextField
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.MonoStyle
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.components.tickWhileShown
import kotlin.math.roundToInt

/** Plain-language codec name from a codec / mime string ("opus" → "Opus", "mp4a.40.2" → "AAC"). */
fun codecName(codec: String): String = when {
    codec.contains("opus", true) -> tr(R.string.opus)
    codec.contains("mp4a", true) || codec.contains("aac", true) -> "AAC"
    codec.contains("vorbis", true) -> tr(R.string.vorbis)
    codec.contains("flac", true) -> "FLAC"
    codec.contains("alac", true) -> "ALAC"
    // Uncompressed audio (WAV, AIFF) reaches the player as "audio/raw".
    codec.contains("raw", true) || codec.contains("pcm", true) || codec.contains("wav", true) -> "PCM"
    codec.contains("mp3", true) || codec.contains("mpeg", true) -> "MP3"
    codec.isBlank() -> "—"
    else -> codec.substringBefore('.').uppercase()
}

/**
 * Stats for nerds' line for a song whose file on the phone this phone can't decode (1.8.4.1, #135): "ALAC file: this
 * phone can't decode it, so the stream plays instead". Null when its file played, or it has none.
 */
fun undecodedFileNote(stats: com.prism.music.playback.NerdStats): String? =
    stats.undecodedFile.takeIf { it.isNotBlank() }?.let { tr(R.string.file_can_t_be_decoded_stream_plays, it) }

/**
 * Stats for nerds' line on where the quality comes from (1.8.7, #373 #179 #148): a saved copy ([source] "Downloaded" or
 * "Cached") plays in the format it was saved in ([copy]), not today's; or Premium's best was held back by the mobile
 * data quality ([heldBack]). Null when there's nothing to say.
 */
fun streamQualityNote(source: String, heldBack: com.prism.music.data.prefs.AudioQuality?, copy: com.prism.music.data.stream.CachedFormat?): String? = when {
    source == "Downloaded" || source == "Cached" -> copy?.let { f ->
        val what = listOfNotNull(
            tr(R.string.itag, f.itag) + (com.prism.music.data.stream.CachedFormat.codecOf(f.itag)?.let { " ($it)" } ?: ""),
            f.length.takeIf { it > 0 }?.let { tr(R.string.t_2f_mb).format(it / 1_048_576f).trim() },
        ).joinToString(" ")
        tr(R.string.saved_copy_plays_its_format, what)
    }
    heldBack != null -> tr(R.string.premium_held_back_by_mobile_quality, heldBack.label)
    else -> null
}

fun sampleRateText(hz: Int): String = if (hz <= 0) "—" else if (hz % 1000 == 0) "${hz / 1000} kHz" else tr(R.string.t_1f_khz).format(hz / 1000f)

/**
 * Stats for nerds as one of the player's panels: the artwork tucks into the header, as it does for
 * lyrics and the queue, and the stats sit on the player's own backdrop below it.
 */
@Composable
fun NerdStatsPanel(modifier: Modifier = Modifier) {
    val c = LocalContainer.current
    val stats by c.nerdStats.collectAsState()
    // The sound analysis' sleep score for the song playing: read when it opens (the analysis loads in the background),
    // and again whenever an analysis, a vote or a tag's review lands.
    val changes by c.analysis.changes.collectAsState()
    val sleepScore = remember(stats.videoId, changes) { c.analysis.sleepScore(stats.videoId) }
    LaunchedEffect(stats.videoId) { runCatching { c.analysis.load() } }
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
        Text(tr(R.string.stats_for_nerds), color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(10.dp))
        // A saved copy playing in its own format, or Premium's best held back by the mobile data quality (1.8.7, #373).
        // Read again whenever the stats change (the source is set as the song's audio is looked up).
        remember(stats) { c.streamNote(stats.videoId) }?.let {
            Text(it, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(10.dp))
        }
        // The song's file on the phone won't decode here, so the stream plays (1.8.4.1): said where the source is read.
        undecodedFileNote(stats)?.let {
            Text(it, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(10.dp))
        }
        // Nothing has been decoded yet (e.g. a restored queue that hasn't started).
        if (stats.codec.isBlank() && stats.streamBitrateKbps <= 0) {
            Text(tr(R.string.play_the_song_to_see_its), color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodyMedium)
            return@Column
        }
        // The essentials, big: what the audio is.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile(tr(R.string.codec), codecName(stats.codec), Modifier.weight(1f))
            StatTile(tr(R.string.bitrate), stats.streamBitrateKbps.takeIf { it > 0 }?.let { tr(R.string.kbps_2, it) } ?: "—", Modifier.weight(1f))
            StatTile(tr(R.string.sample_rate), sampleRateText(stats.sampleRate), Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        StatTile(tr(R.string.source), stats.source.ifBlank { "—" }, Modifier.fillMaxWidth())
        Spacer(Modifier.height(16.dp))
        val rows = listOf(
            tr(R.string.video_id) to stats.videoId,
            tr(R.string.source) to stats.source,
            tr(R.string.stream) to listOfNotNull(stats.itag.takeIf { it > 0 }?.let { tr(R.string.itag, it) }, stats.container.takeIf { it.isNotBlank() }, stats.client.takeIf { it.isNotBlank() }?.let { tr(R.string.client, it) }).joinToString(" · "),
            tr(R.string.codec) to listOfNotNull(stats.codec.takeIf { it.isNotBlank() }, stats.decoder.takeIf { it.isNotBlank() }).joinToString(" · "),
            tr(R.string.bitrate) to tr(R.string.kbps_2, stats.streamBitrateKbps) + if (stats.contentLength > 0) tr(R.string.t_2f_mb).format(stats.contentLength / 1_048_576f) else "",
            tr(R.string.format) to tr(R.string.hz_ch, stats.sampleRate, stats.channels),
            tr(R.string.output) to tr(R.string.hz, stats.outputEncoding, stats.outputSampleRate) + if (stats.offload) tr(R.string.offload) else "",
            tr(R.string.device) to stats.outputDevice,
            tr(R.string.spatializer) to stats.spatializer,
            tr(R.string.loudness) to (stats.loudnessDb?.let {
                (if (stats.loudnessMeasured) tr(R.string.t_1f_lufs).format(it) else tr(R.string.t_1f_db_youtube).format(it)) + tr(R.string.gain_1f_db).format(stats.normalizationGainDb)
            } ?: "—"),
            // The sound analysis (Settings → Sound analysis): how well the song suits sleep, calmest at 100.
            tr(R.string.sleep_score) to (sleepScore?.let { tr(R.string.sleep_score_out_of, it) } ?: "—"),
            tr(R.string.effects) to stats.effects,
            tr(R.string.buffer) to tr(R.string.t_1f_s_d_kbps_est).format(stats.bufferMs / 1000f, stats.bandwidthKbps),
            tr(R.string.session) to tr(R.string.underruns, stats.audioSessionId, stats.underruns),
        ) + if (stats.videoResolution.isNotBlank()) listOf(tr(R.string.video) to tr(R.string.dropped, stats.videoResolution, stats.videoCodec, stats.droppedFrames)) else emptyList()
        rows.forEach { (k, v) ->
            Row(Modifier.padding(vertical = 3.dp)) {
                Text(k, style = MonoStyle, color = Color.White.copy(alpha = 0.5f), modifier = Modifier.width(92.dp))
                Text(v.ifBlank { "—" }, style = MonoStyle, color = Color.White.copy(alpha = 0.9f))
            }
        }
    }
}

/** How far lyrics can be moved either way, in ms (#109). */
const val MAX_LYRIC_OFFSET_MS = 120_000L

/**
 * Per-song lyric timing: nudge earlier / later, plus how the lyrics were
 * matched to the music video when one is playing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsTimingSheet(onDismiss: () -> Unit) {
    val pc = LocalContainer.current.player
    val song by pc.currentSong.collectAsState()
    val offset by pc.lyricOffset.collectAsState()
    val sync by pc.videoSync.collectAsState()
    val videoMode by pc.videoMode.collectAsState()
    val scheme = MaterialTheme.colorScheme
    // The slider spans ±15 s, and grows to keep a bigger offset (set with the buttons) on it with room to spare; only the
    // buttons grow it, so it never shifts under a dragging finger.
    fun reachFor(ms: Long) = maxOf(15f, kotlin.math.ceil(kotlin.math.abs(ms) / 5000f) * 5f + 5f).coerceAtMost(MAX_LYRIC_OFFSET_MS / 1000f)
    var reach by remember { mutableFloatStateOf(reachFor(pc.lyricOffset.value)) }
    // Up to two minutes either way (#109: some lyrics are an intro or a whole verse out, and 15 s wasn't enough).
    fun nudge(d: Long) {
        val to = (offset + d).coerceIn(-MAX_LYRIC_OFFSET_MS, MAX_LYRIC_OFFSET_MS)
        reach = maxOf(reach, reachFor(to))
        pc.setLyricOffset(to)
    }
    // The same frosted sheet as the player's ⋯ menu it opens from.
    com.prism.music.ui.components.ActionSheet(song?.thumbnail, onDismiss) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 10.dp)) {
            Text(tr(R.string.lyrics_timing), style = MaterialTheme.typography.titleLarge)
            Text(
                if (videoMode) tr(R.string.for_this_song_s_music_video) else tr(R.string.for_this_song),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))
            Text(
                if (offset == 0L) tr(R.string.in_sync) else tr(if (offset > 0) R.string.lyrics_earlier else R.string.lyrics_later, timingText(offset)),
                style = MaterialTheme.typography.headlineSmall, modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf(-5000L to "−5", -500L to "−0.5", -100L to "−0.1", 100L to "+0.1", 500L to "+0.5", 5000L to "+5").forEach { (d, label) ->
                    Text(
                        label, style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(com.prism.music.ui.components.quietFill())
                            .clickable(onClickLabel = tr(R.string.lyrics_seconds, label.replace("−", "-"))) { nudge(d) }.padding(horizontal = 11.dp, vertical = 10.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp, start = 4.dp, end = 4.dp)) {
                Text(tr(R.string.later), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Text(tr(R.string.earlier), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
            PrismSlider(offset / 1000f, { pc.setLyricOffset((it * 10).roundToInt() * 100L) }, valueRange = -reach..reach)
            Text(
                tr(R.string.kept_on_this_phone_for_this),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
            )
            if (offset != 0L) PrismTextButton(onClick = { pc.setLyricOffset(0) }, Modifier.align(Alignment.End)) { Text(tr(R.string.reset)) }
            if (videoMode) {
                Spacer(Modifier.height(10.dp))
                Text(tr(R.string.music_video_3), style = MaterialTheme.typography.titleSmall)
                Text(
                    when (val s = sync) {
                        VideoSyncState.Measuring -> tr(R.string.matching_the_lyrics_to_the_video)
                        is VideoSyncState.Synced -> when {
                            kotlin.math.abs(s.lagMs) < 150 -> tr(R.string.matched_automatically_the_video_lines_up)
                            else -> videoLagText(s.lagMs)
                        }
                        VideoSyncState.Unmatched -> tr(R.string.couldn_t_match_this_video_to)
                        VideoSyncState.Off -> tr(R.string.the_video_uses_the_song_s)
                    },
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                )
                if (sync is VideoSyncState.Synced || sync == VideoSyncState.Unmatched) {
                    PrismTextButton(onClick = { pc.resyncVideo() }) {
                        Text(if (sync == VideoSyncState.Unmatched) tr(R.string.try_again) else tr(R.string.match_again))
                    }
                }
            }
        }
    }
}

/**
 * "Your best part": where this song's best part starts, set by the listener. Opens at their own (or the most replayed
 * part, or where the song is now); pick it on the bar, nudge it, hear it, save it. Saved, it's what the Best part button,
 * "Play from the best part", Rewind and Blend previews use for this song. Times are in the song's own (lyrics') timeline.
 */
/** Clamps a "Your best part" timestamp to a valid range even for 0-length or sub-second songs (#643). */
internal fun clampBestPartMs(ms: Long, durationMs: Long): Long = ms.coerceIn(0L, (durationMs - 1_000L).coerceAtLeast(0L))

@Composable
fun BestPartSheet(onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val pc = c.player
    val song by pc.currentSong.collectAsState()
    val s = song ?: run { onDismiss(); return }
    val current by c.bestParts.current.collectAsState()
    val scheme = MaterialTheme.colorScheme
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val duration = (s.durationSec * 1000L).takeIf { it > 0L } ?: pc.duration.takeIf { it > 0L } ?: 1L
    val mine = remember(s.id) { c.bestParts.mine(s.id) }
    var auto by remember(s.id) { mutableStateOf<Long?>(null) }
    LaunchedEffect(s.id) { auto = c.bestParts.automaticMs(s) }
    var at by remember(s.id) {
        mutableStateOf(clampBestPartMs(mine ?: current?.takeIf { it.songId == s.id }?.startMs ?: pc.lyricPosition, duration))
    }
    fun fmt(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)
    fun set(ms: Long) { at = clampBestPartMs(ms, duration) }
    com.prism.music.ui.components.ActionSheet(s.thumbnail, onDismiss) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 10.dp)) {
            Text(tr(R.string.your_best_part), style = MaterialTheme.typography.titleLarge)
            Text(
                tr(R.string.where_best_part_takes_you_in),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(18.dp))
            Text(fmt(at), style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"), modifier = Modifier.align(Alignment.CenterHorizontally))
            // Where it'd be without the listener's own: looked up, or (until then) what the player already has.
            val automatic = auto ?: current?.takeIf { it.songId == s.id && !it.mine }?.startMs
            Text(
                when {
                    automatic != null && kotlin.math.abs(at - automatic) < 1_000 -> tr(R.string.the_part_people_replay_most)
                    mine != null && at == mine -> tr(R.string.your_pick)
                    else -> tr(R.string.pick_a_moment_on_the_bar)
                },
                style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Spacer(Modifier.height(8.dp))
            PrismSlider(at.toFloat() / duration, { set((it * duration).toLong()) })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(-5_000L to "−5 s", 5_000L to "+5 s").forEach { (d, label) ->
                    Text(
                        label, style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(com.prism.music.ui.components.quietFill())
                            .clickable { set(at + d) }.padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                }
                val now = pc.lyricPosition
                Text(
                    tr(R.string.now, fmt(now)), style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(com.prism.music.ui.components.quietFill())
                        .clickable { set(pc.lyricPosition) }.padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PrismTextButton(onClick = { pc.seekToLyric(at) }) { Text(tr(R.string.listen_from_here)) }
                Spacer(Modifier.weight(1f))
                com.prism.music.ui.components.PrismButton(onClick = { scope.launch { c.bestParts.setMine(s, at); onDismiss() } }) { Text(tr(R.string.save)) }
            }
            if (mine != null) PrismTextButton(onClick = { scope.launch { c.bestParts.setMine(s, null); onDismiss() } }) {
                Text(if (auto != null) tr(R.string.back_to_the_part_people_replay) else tr(R.string.forget_my_best_part))
            }
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Color.White.copy(alpha = 0.10f)).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(label, color = Color.White.copy(alpha = 0.55f), style = MaterialTheme.typography.labelSmall)
        Text(value, color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 2)
    }
}

/**
 * The sleep timer's menu: the configuration one when nothing runs, the active timer's editor when one does. Tapping the
 * player's countdown opens the latter; the timer itself lives in [com.prism.music.playback.SleepTimerEngine].
 */
@Composable
fun SleepTimerSheet(onDismiss: () -> Unit) {
    val pc = LocalContainer.current.player
    val sleepAt by pc.sleepAt.collectAsState()
    if (sleepAt > 0) SleepTimerEditDialog(onDismiss) else SleepTimerDialog(onDismiss)
}

/** The sleep timer's choices before it starts: time, fade, BPM limit, finish current song and its volume. */
@Composable
fun SleepTimerDialog(onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val pc = c.player
    val choices by c.sleepPrefs.choices.collectAsState()
    val settings by c.settings.flow.collectAsState()
    val fade = settings.sound.sleepFadeSeconds
    // A fade is always shorter than the countdown: moving the time down clamps what's shown and started. The stored
    // setting goes up to 60 s (Settings → Playback's row has the same limit).
    val maxFade = minOf(60, (choices.minutes * 60 - 1).coerceAtLeast(0))
    var fadeValue by remember(choices.minutes, fade) { mutableFloatStateOf(fade.coerceAtMost(maxFade).toFloat()) }
    var fadeTouched by remember { mutableStateOf(false) }
    var bpmValue by remember(choices.maxBpm) { mutableFloatStateOf(choices.maxBpm.toFloat()) }
    var scoreValue by remember(choices.minSleepScore) { mutableFloatStateOf(choices.minSleepScore.toFloat()) }
    var volumeValue by remember(choices.volume) { mutableFloatStateOf(choices.volume) }
    var fadeInValue by remember(choices.fadeInSeconds) { mutableFloatStateOf(choices.fadeInSeconds.toFloat()) }
    var choosingAfter by remember { mutableStateOf(false) }
    // The countdown is typed in as a whole number of minutes, and remembered when it's committed (Done, or leaving the
    // field). A blank or non-number goes back to what was there; 0 and numbers past the menu's top are kept in range.
    val focus = LocalFocusManager.current
    val minuteUnit = tr(R.string.min, "").trim()
    var minutesText by remember(choices.minutes) { mutableStateOf(choices.minutes.toString()) }
    var minutesCommitted by remember(choices.minutes) { mutableStateOf(choices.minutes.toString()) }
    var minutesInvalid by remember { mutableStateOf(false) }
    var minutesFocused by remember { mutableStateOf(false) }
    fun commitMinutes() {
        if (minutesText == minutesCommitted) return
        val parsed = SleepTimerPrefs.parseMinutes(minutesText)
        if (parsed == null) {
            minutesInvalid = true
            minutesText = minutesCommitted
            return
        }
        minutesInvalid = false
        minutesText = parsed.toString()
        minutesCommitted = minutesText
        if (parsed != choices.minutes) c.sleepPrefs.setMinutes(parsed)
    }
    // The volume is heard while the menu is open; leaving it puts the listener's own volume back, but the choice stays.
    val latestVolume by rememberUpdatedState(volumeValue)
    fun close() {
        c.sleepPrefs.setVolume(latestVolume)
        pc.clearSleepVolumePreview()
        onDismiss()
    }
    DisposableEffect(Unit) {
        onDispose {
            c.sleepPrefs.setVolume(latestVolume)
            pc.clearSleepVolumePreview()
        }
    }
    // Opening the menu is heard at once too: the slider's remembered level is applied for as long as it's open (closing
    // puts the listener's own volume back).
    LaunchedEffect(volumeValue) { pc.previewSleepVolume(volumeValue) }
    if (choosingAfter) {
        SleepAfterTrackPicker(
            chosenId = choices.afterSong?.id,
            onDismiss = { choosingAfter = false },
            onPick = { c.sleepPrefs.setAfterSong(it); choosingAfter = false },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { close() },
        title = { Text(tr(R.string.sleep_timer)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.time_until_sleep), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    PrismTextField(
                        minutesText,
                        { minutesText = it.take(3); minutesInvalid = false },
                        Modifier.width(76.dp).onFocusChanged {
                            if (!it.isFocused && minutesFocused) commitMinutes()
                            minutesFocused = it.isFocused
                        },
                        singleLine = true, isError = minutesInvalid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { commitMinutes(); focus.clearFocus() }),
                    )
                    Text(
                        minuteUnit, Modifier.padding(start = 6.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (minutesInvalid) Text(
                    tr(R.string.invalid_number), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(8.dp))
                FilterChip(choices.finishSong, { c.sleepPrefs.setFinishSong(!choices.finishSong) }, { Text(tr(R.string.end_of_song)) })
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { choosingAfter = true }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(PrismIcons.Song, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.play_after_the_timer), style = MaterialTheme.typography.titleSmall)
                        Text(
                            choices.afterSong?.let { "${it.title} · ${it.artistText}" } ?: tr(R.string.choose_a_track),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (choices.afterSong != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    Icon(PrismIcons.ChevronRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (choices.afterSong != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.fade_in_duration), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text(
                            if (fadeInValue < 1f) tr(R.string.off) else tr(R.string.hist_count_seconds, fadeInValue.roundToInt()),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    PrismSlider(fadeInValue, { fadeInValue = it }, valueRange = 0f..com.prism.music.data.prefs.SleepTimerPrefs.MAX_FADE_IN_SECONDS.toFloat()) {
                        c.sleepPrefs.setFadeInSeconds(fadeInValue.roundToInt())
                    }
                    FilterChip(choices.loopAfter, { c.sleepPrefs.setLoopAfter(!choices.loopAfter) }, { Text(tr(R.string.loop_this_track)) })
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.fade_out_duration), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text(if (fadeValue < 1f) tr(R.string.off) else tr(R.string.hist_count_seconds, fadeValue.roundToInt()),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                PrismSlider(
                    fadeValue, { fadeValue = it; fadeTouched = true; if (it < 1f) c.settings.setSleepFade(0) },
                    valueRange = 0f..maxFade.coerceAtLeast(1).toFloat(), steps = 0, enabled = maxFade > 0,
                ) { c.settings.setSleepFade(fadeValue.roundToInt()) }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.maximum_bpm), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text(if (bpmValue < 1f) tr(R.string.off) else "${bpmValue.roundToInt()} ${tr(R.string.rule_bpm)}",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                PrismSlider(
                    bpmValue, { bpmValue = it }, valueRange = 0f..com.prism.music.data.prefs.SleepTimerPrefs.MAX_BPM_LIMIT.toFloat(),
                    steps = 10,
                ) { c.sleepPrefs.setMaxBpm(bpmValue.roundToInt()) }
                Text(tr(R.string.sleep_timer_bpm_info), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                // The sound analysis' sleep score (0–100): only songs at least this calm play while the timer runs.
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.sleep_score_minimum), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text(if (scoreValue < 1f) tr(R.string.off) else tr(R.string.sleep_score_at_least, scoreValue.roundToInt()),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                PrismSlider(scoreValue, { scoreValue = it }, valueRange = 0f..90f, steps = 17) {
                    c.sleepPrefs.setMinSleepScore(scoreValue.roundToInt())
                }
                val analysed by c.analysis.count.collectAsState()
                Text(tr(R.string.sleep_score_minimum_info, analysed), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.sleep_timer_volume), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text(tr(R.string.tv_percent, (volumeValue * 100).roundToInt()), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
                PrismSlider(volumeValue, { volumeValue = it; pc.previewSleepVolume(it) }, valueRange = 0f..1f) {
                    c.sleepPrefs.setVolume(volumeValue)
                    pc.previewSleepVolume(volumeValue)
                }
                Text(tr(R.string.sleep_timer_volume_info), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            PrismTextButton(onClick = {
                commitMinutes()
                c.sleepPrefs.setVolume(volumeValue)
                c.sleepPrefs.setMinSleepScore(scoreValue.roundToInt())
                if (fadeTouched) c.settings.setSleepFade(fadeValue.roundToInt())
                pc.startSleepTimer(fadeValue.roundToInt())
                onDismiss()
            }) { Text(tr(R.string.start)) }
        },
        dismissButton = { PrismTextButton(onClick = { close() }) { Text(tr(R.string.close)) } },
    )
}

/**
 * The active timer's own menu (a separate one from the choices above): the countdown, -5 / +5 minutes, the temporary
 * BPM override and the volume the session plays at. Changes apply to the running session at once; the saved choices stay
 * exactly as they were.
 */
@Composable
fun SleepTimerEditDialog(onDismiss: () -> Unit) {
    val c = LocalContainer.current
    val pc = c.player
    val choices by c.sleepPrefs.choices.collectAsState()
    val sleepAt by pc.sleepAt.collectAsState()
    val endOfSong by pc.sleepEndOfSong.collectAsState()
    val bpmDisabled by pc.sleepBpmDisabled.collectAsState()
    val maxBpm by pc.sleepMaxBpm.collectAsState()
    val minScore by pc.sleepMinScore.collectAsState()
    var volumeValue by remember(choices.volume) { mutableFloatStateOf(choices.volume) }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(sleepAt, endOfSong, lifecycle) { lifecycle.tickWhileShown(1_000) { now = System.currentTimeMillis() } }
    val left = sleepAt - now
    val overtime = endOfSong && left <= 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(R.string.sleep_timer)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    if (overtime) tr(R.string.stops_when_this_song_ends) else tr(R.string.stops_in_min, (left / 60_000).coerceAtLeast(0) + 1),
                    color = MaterialTheme.colorScheme.primary,
                )
                if (endOfSong) Text(tr(R.string.end_of_song), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(false, { pc.adjustSleepTimer(-5) }, { Text(tr(R.string.min, -5)) })
                    FilterChip(false, { pc.adjustSleepTimer(5) }, { Text(tr(R.string.min, "+5")) })
                }
                Spacer(Modifier.height(12.dp))
                FilterChip(bpmDisabled, { pc.setSleepBpmDisabled(!bpmDisabled) },
                    { Text(if (minScore > 0) tr(R.string.sleep_allow_every_song) else tr(R.string.temporarily_disable_the_bpm_limit)) })
                if (maxBpm > 0) Text(
                    tr(R.string.sleep_bpm_under, maxBpm), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (minScore > 0) Text(
                    tr(R.string.sleep_score_limit_on, minScore), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.sleep_timer_volume), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text(tr(R.string.tv_percent, (volumeValue * 100).roundToInt()), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
                PrismSlider(volumeValue, { volumeValue = it; pc.setSleepVolume(it) }, valueRange = 0f..1f) {
                    pc.setSleepVolume(volumeValue, remember = true)
                }
            }
        },
        confirmButton = { PrismTextButton(onClick = onDismiss) { Text(tr(R.string.close)) } },
        dismissButton = {
            PrismTextButton(onClick = { pc.cancelSleepTimer(); onDismiss() }) { Text(tr(R.string.turn_off)) }
        },
    )
}
private fun timingText(ms: Long) = (if (ms > 0) "+" else if (ms < 0) "−" else "") + "%.1f s".format(kotlin.math.abs(ms) / 1000f)

/** How the music video differs from the song: it starts [lagMs] later, or skips that much when negative. */
internal fun videoLagText(lagMs: Long): String {
    val length = timingText(kotlin.math.abs(lagMs)).removePrefix("+")
    return if (lagMs > 0) tr(R.string.matched_automatically_the_song_starts_into, length) else tr(R.string.matched_automatically_the_video_skips_the, length)
}
