package desktop.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.PrismChip
import com.prism.music.ui.components.PrismSlider
import desktop.ui.settings.pages.pitchText
import desktop.ui.settings.pages.speedText
import kotlin.math.roundToInt

/** Tags for tests. */
object SpeedPitchTags {
    const val DIALOG = "speed_pitch_dialog"
    const val SUBTITLE = "speed_pitch_subtitle"
    const val SPEED = "speed_pitch_speed"
    const val PITCH = "speed_pitch_pitch"
    const val SPEED_VALUE = "speed_pitch_speed_value"
    const val PITCH_VALUE = "speed_pitch_pitch_value"
    const val DEFAULT = "speed_pitch_default"
    const val DONE = "speed_pitch_done"
    fun preset(key: String) = "speed_pitch_preset_$key"
}

/** The speed slider's steps: 0.5..2× in twentieths (0.05×), as the phone rounds it. */
fun speedStep(value: Float): Float = (value.coerceIn(0.5f, 2f) * 20).roundToInt() / 20f

/** One of the sheet's quick picks: a speed and a pitch together (the phone's SpeedPitch.kt). */
internal class SpeedPreset(val key: String, val name: String, val speed: Float, val pitch: Int)

internal val SPEED_PRESETS = listOf(
    SpeedPreset("as_recorded", tr(R.string.as_recorded), 1f, 0),
    SpeedPreset("slowed", tr(R.string.slowed), 0.85f, -3),
    SpeedPreset("sped_up", tr(R.string.sped_up), 1.25f, 4),
    SpeedPreset("a_little_faster", tr(R.string.a_little_faster), 1.1f, 0),
)

/**
 * Speed & pitch for songs (the phone's SpeedPitchSheet, for a window): speed 0.5–2× in 0.05 steps, pitch ±12
 * semitones, quick picks (As recorded, Slowed, Sped up, A little faster), and "Start like this every time" which
 * changes the Settings → Playback defaults only when the pick differs from them. For this session only, otherwise.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpeedPitchDialog(
    speed: Float,
    pitch: Int,
    defaultSpeed: Float,
    defaultPitch: Int,
    onSpeed: (Float) -> Unit,
    onPitch: (Int) -> Unit,
    onUseAsDefault: ((Float, Int) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val isDefault = defaultSpeed == speed && defaultPitch == pitch
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(min = 380.dp, max = 520.dp).testTag(SpeedPitchTags.DIALOG),
        title = {
            Column {
                Text(tr(R.string.speed_pitch_2), style = MaterialTheme.typography.titleLarge)
                Text(
                    if (speed == 1f && pitch == 0) tr(R.string.as_recorded) else "${speedText(speed)} · ${pitchText(pitch)}",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(SpeedPitchTags.SUBTITLE),
                )
            }
        },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.speed), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Text(
                        speedText(speed), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        modifier = Modifier.testTag(SpeedPitchTags.SPEED_VALUE),
                    )
                }
                PrismSlider(
                    speed, { onSpeed(speedStep(it)) },
                    modifier = Modifier.fillMaxWidth().testTag(SpeedPitchTags.SPEED), valueRange = 0.5f..2f, steps = 29,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.pitch), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Text(
                        pitchText(pitch), style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        modifier = Modifier.testTag(SpeedPitchTags.PITCH_VALUE),
                    )
                }
                PrismSlider(
                    pitch.toFloat(), { onPitch(it.roundToInt()) },
                    modifier = Modifier.fillMaxWidth().testTag(SpeedPitchTags.PITCH), valueRange = -12f..12f, steps = 23,
                )
                Text(
                    tr(R.string.semitones_up_or_down_apart_from),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SPEED_PRESETS.forEach { p ->
                        PrismChip(
                            speed == p.speed && pitch == p.pitch,
                            { onSpeed(p.speed); onPitch(p.pitch) },
                            p.name,
                            modifier = Modifier.testTag(SpeedPitchTags.preset(p.key)),
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = { if (!isDefault) onUseAsDefault?.invoke(speed, pitch) },
                        enabled = onUseAsDefault != null && !isDefault,
                        modifier = Modifier.testTag(SpeedPitchTags.DEFAULT),
                    ) {
                        Text(if (isDefault) tr(R.string.prism_starts_like_this) else tr(R.string.start_like_this_every_time))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(SpeedPitchTags.DONE)) { Text(tr(R.string.done)) }
        },
    )
}
