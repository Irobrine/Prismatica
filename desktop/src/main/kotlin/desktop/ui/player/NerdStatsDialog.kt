package desktop.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import desktop.player.NerdStats
import desktop.player.codecName
import desktop.player.sampleRateText
import desktop.player.undecodedFileNote
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Tags for tests. */
object NerdStatsTags {
    const val DIALOG = "nerd_stats_dialog"
    const val EMPTY = "nerd_stats_empty"
    const val CODEC = "nerd_stats_codec"
    const val BITRATE = "nerd_stats_bitrate"
    const val SAMPLE_RATE = "nerd_stats_sample_rate"
    const val SOURCE = "nerd_stats_source"
    const val LOUDNESS = "nerd_stats_loudness"
    const val GAIN = "nerd_stats_gain"
    const val SLEEP = "nerd_stats_sleep"
    const val DEVICE = "nerd_stats_device"
    fun row(key: String) = "nerd_stats_$key"
}

/**
 * Stats for nerds, as a desktop dialog (the phone's NerdStatsPanel): the audio's codec, bitrate, sample rate and
 * source, then the stream, output, device, loudness/gain, sleep score, effects, buffer and session rows. Polls its
 * [stats] provider while open so buffer/underrun/device figures follow the player; an empty player shows the phone's
 * "Play the song to see its audio details".
 */
@Composable
fun NerdStatsDialog(
    stats: () -> NerdStats?,
    onDismiss: () -> Unit,
    device: (() -> String?)? = null,
    sleepScore: ((String) -> Int?)? = null,
) {
    var snapshot by remember { mutableStateOf(runCatching { stats() }.getOrNull() ?: NerdStats()) }
    var deviceName by remember { mutableStateOf("") }
    var score by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            snapshot = runCatching { stats() }.getOrNull() ?: NerdStats()
            deviceName = device?.let { runCatching { withContext(Dispatchers.IO) { it() } }.getOrNull() }.orEmpty()
            score = runCatching { sleepScore?.invoke(snapshot.videoId) }.getOrNull()
            delay(500)
        }
    }
    val st = snapshot
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(min = 420.dp, max = 560.dp).testTag(NerdStatsTags.DIALOG),
        title = { Text(tr(R.string.stats_for_nerds), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("nerd_stats_content")) {
                undecodedFileNote(st)?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                }
                if (st.codec.isBlank() && st.streamBitrateKbps <= 0) {
                    Text(
                        tr(R.string.play_the_song_to_see_its),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag(NerdStatsTags.EMPTY).padding(vertical = 12.dp),
                    )
                    return@Column
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile(tr(R.string.codec), codecName(st.codec), NerdStatsTags.CODEC, Modifier.weight(1f))
                    StatTile(
                        tr(R.string.bitrate), st.streamBitrateKbps.takeIf { it > 0 }?.let { tr(R.string.kbps_2, it) } ?: "—",
                        NerdStatsTags.BITRATE, Modifier.weight(1f),
                    )
                    StatTile(tr(R.string.sample_rate), sampleRateText(st.sampleRate), NerdStatsTags.SAMPLE_RATE, Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                StatTile(tr(R.string.source), st.source.ifBlank { "—" }, NerdStatsTags.SOURCE, Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                val loud = st.loudnessDb?.let {
                    (if (st.loudnessMeasured) tr(R.string.t_1f_lufs).format(it) else tr(R.string.t_1f_db_youtube).format(it)) +
                        tr(R.string.gain_1f_db).format(st.normalizationGainDb)
                } ?: "—"
                val rows = listOf(
                    Triple(tr(R.string.video_id), st.videoId, "video_id"),
                    Triple(tr(R.string.source), st.source, "source_detail"),
                    Triple(
                        tr(R.string.stream),
                        listOfNotNull(
                            st.itag.takeIf { it > 0 }?.let { tr(R.string.itag, it) },
                            st.container.takeIf { it.isNotBlank() },
                            st.client.takeIf { it.isNotBlank() }?.let { tr(R.string.client, it) },
                        ).joinToString(" · "),
                        "stream",
                    ),
                    Triple(
                        tr(R.string.codec),
                        listOfNotNull(st.codec.takeIf { it.isNotBlank() }, st.decoder.takeIf { it.isNotBlank() }).joinToString(" · "),
                        "codec_detail",
                    ),
                    Triple(
                        tr(R.string.bitrate),
                        tr(R.string.kbps_2, st.streamBitrateKbps) + if (st.contentLength > 0) " " + tr(R.string.t_2f_mb).format(st.contentLength / 1_048_576f) else "",
                        "bitrate_detail",
                    ),
                    Triple(
                        tr(R.string.format), tr(R.string.hz_ch, st.sampleRate, st.channels) +
                            if (st.bitDepth > 0) " · ${st.bitDepth}-bit" else "", "format",
                    ),
                    Triple(
                        tr(R.string.output),
                        tr(R.string.hz, st.outputEncoding, st.outputSampleRate) + if (st.offload) tr(R.string.offload) else "",
                        "output",
                    ),
                    Triple(tr(R.string.device), deviceName.ifBlank { st.outputDevice }, "device"),
                    Triple(tr(R.string.spatializer), st.spatializer, "spatializer"),
                    Triple(tr(R.string.loudness), loud, "loudness"),
                    Triple("Gain", "%.1f dB".format(st.normalizationGainDb), "gain"),
                    Triple(tr(R.string.sleep_score), score?.let { tr(R.string.sleep_score_out_of, it) } ?: "—", "sleep"),
                    Triple(tr(R.string.effects), st.effects, "effects"),
                    Triple(tr(R.string.buffer), tr(R.string.t_1f_s_d_kbps_est).format(st.bufferMs / 1000f, st.bandwidthKbps), "buffer"),
                    Triple(tr(R.string.session), tr(R.string.underruns, st.audioSessionId, st.underruns), "session"),
                ) + if (st.videoResolution.isNotBlank()) listOf(
                    Triple(tr(R.string.video), tr(R.string.dropped, st.videoResolution, st.videoCodec, st.droppedFrames), "video"),
                ) else emptyList()
                rows.forEach { (k, v, key) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).testTag(NerdStatsTags.row(key))) {
                        Text(
                            k, style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(104.dp),
                        )
                        Text(
                            v.ifBlank { "—" }, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr(R.string.close)) } },
    )
}

@Composable
private fun StatTile(label: String, value: String, tag: String, modifier: Modifier = Modifier) {
    Column(
        modifier.testTag(tag).semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.Start,
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Text(value, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
