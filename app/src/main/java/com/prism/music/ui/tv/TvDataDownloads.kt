package com.prism.music.ui.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.prism.music.R
import com.prism.music.data.DataDownloads
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer

/**
 * After a restore, on the TV: the data downloads the backed-up device had (the kanji readings dictionaries, Sing's and
 * the enhancement's models) and whether to download them here too, as the phone asks it in a dialog. Back is Not now;
 * the page closes once it's answered.
 */
@Composable
fun TvDataDownloadsPage(nav: TvNav) {
    val c = LocalContainer.current
    val offered by c.backup.dataDownloadsOffered.collectAsState()
    // Answered (here, or nothing left to ask): the page goes.
    LaunchedEffect(offered) { if (offered == null) nav.back() }
    androidx.activity.compose.BackHandler { c.backup.answerDataDownloads(false) }
    TvDataDownloadsScreen(
        items = offered.orEmpty(),
        onDownload = { c.backup.answerDataDownloads(true) },
        onNotNow = { c.backup.answerDataDownloads(false) },
    )
}

/** The question itself: each download with its size, then Download (focused first) and Not now. */
@Composable
fun TvDataDownloadsScreen(items: List<DataDownloads.Item>, onDownload: () -> Unit, onNotNow: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize().padding(horizontal = 96.dp, vertical = 40.dp).testTag(TAG_DATA_DOWNLOADS), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 760.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                tr(R.string.restored_data_downloads_title),
                style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.SemiBold), color = scheme.onBackground,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                tr(R.string.restored_data_downloads_text),
                style = MaterialTheme.typography.titleMedium, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                items.forEach { item ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(item.title, style = MaterialTheme.typography.titleLarge, color = scheme.onBackground)
                        Text(item.size, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(36.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                TvButton(tr(R.string.download), onDownload, Modifier.tvItem("$TAG_DATA_DOWNLOADS/download", entry = true), primary = true)
                TvButton(tr(R.string.not_now), onNotNow, Modifier.tvItem("$TAG_DATA_DOWNLOADS/not_now"))
            }
        }
    }
}

const val TAG_DATA_DOWNLOADS = "tv_data_downloads"
