package desktop.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.MoreFrom
import com.prism.music.tr

/** Tags for tests. */
object MoreFromCountTags {
    const val DIALOG = "more_from_count_dialog"
    const val COUNT = "moreFromCount"
    const val MINUS = "more_from_count_minus"
    const val PLUS = "more_from_count_plus"
    const val DONE = "more_from_count_done"
}

/**
 * How many songs "More from this artist/album" adds to Next (the phone's MoreFromCountDialog): each tap changes the
 * count in [MoreFrom.COUNT_RANGE] and reports it so Settings → Player keeps the picked number.
 */
@Composable
fun MoreFromCountDialog(
    from: MoreFrom,
    count: Int,
    onChange: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val min = MoreFrom.COUNT_RANGE.first
    val max = MoreFrom.COUNT_RANGE.last
    var value by remember(count) { mutableIntStateOf(MoreFrom.clamp(count)) }
    fun set(v: Int) { value = MoreFrom.clamp(v); onChange(value) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(MoreFromCountTags.DIALOG),
        title = { Text(if (from.artist) tr(R.string.more_from_this_artist) else tr(R.string.more_from_this_album)) },
        text = {
            Column {
                Text(tr(R.string.more_from_how_many_info), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Text(tr(R.string.more_from_how_many), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = { set(value - 1) }, enabled = value > min,
                        modifier = Modifier.testTag(MoreFromCountTags.MINUS),
                    ) { Text("−", style = MaterialTheme.typography.titleLarge) }
                    Text(
                        "$value", Modifier.width(64.dp).testTag(MoreFromCountTags.COUNT),
                        style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                    )
                    TextButton(
                        onClick = { set(value + 1) }, enabled = value < max,
                        modifier = Modifier.testTag(MoreFromCountTags.PLUS),
                    ) { Text("+", style = MaterialTheme.typography.titleLarge) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag(MoreFromCountTags.DONE)) { Text(tr(R.string.done)) } },
    )
}
