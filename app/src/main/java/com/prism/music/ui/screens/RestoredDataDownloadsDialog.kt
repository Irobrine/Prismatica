package com.prism.music.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.DataDownloads
import com.prism.music.tr
import com.prism.music.ui.components.PrismTextButton

/**
 * After a restore: the data downloads the backed-up phone had (the kanji readings dictionaries, Sing's and the
 * enhancement's models), each with its size, and whether to download them here too. [onAnswer]: true to download;
 * false for Not now or closing it (asked either way).
 */
@Composable
fun RestoredDataDownloadsDialog(items: List<DataDownloads.Item>, onAnswer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { Text(tr(R.string.restored_data_downloads_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr(R.string.restored_data_downloads_text), style = MaterialTheme.typography.bodyMedium)
                items.forEach { item ->
                    Column {
                        Text(item.title, style = MaterialTheme.typography.bodyLarge)
                        Text(item.size, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { PrismTextButton({ onAnswer(true) }) { Text(tr(R.string.download)) } },
        dismissButton = { PrismTextButton({ onAnswer(false) }) { Text(tr(R.string.not_now)) } },
    )
}
