package com.prism.music.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.soundproof.LocalOverride
import com.prism.music.data.soundproof.SoundProofSyncWorker
import com.prism.music.tr
import com.prism.music.ui.screens.settings.ChoiceRow
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.SettingsPageScaffold
import com.prism.music.ui.screens.settings.SliderRow
import com.prism.music.ui.screens.settings.SwitchRow
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun SoundProofSettingsScreen(bottomPadding: Dp) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sp = LocalAppSettings.current.soundProof
    val sync by c.soundProof.syncState.collectAsState()
    val overrides by c.soundProof.overrides.collectAsState()

    SettingsPageScaffold(
        title = tr(R.string.soundproof_title),
        bottomPadding = bottomPadding,
    ) {
        group(tr(R.string.soundproof_title), info = tr(R.string.soundproof_subtitle)) {
            SwitchRow(
                tr(R.string.soundproof_enable),
                sp.enabled,
                info = tr(R.string.soundproof_enable_info),
            ) { on ->
                c.settings.setSoundProofEnabled(on)
                runCatching { SoundProofSyncWorker.schedule(context, on) }
                if (on && sync.artistCount == 0 && !sync.syncing) {
                    scope.launch { c.soundProof.syncDump(forceFull = true) }
                }
            }
            SliderRow(
                tr(R.string.soundproof_cutoff),
                sp.cutoffPercent.toFloat(),
                0f..100f,
                { "${it.roundToInt()}%" },
                steps = 19,
                info = tr(R.string.soundproof_cutoff_info),
            ) { v ->
                c.settings.setSoundProofCutoff((v / 5f).roundToInt() * 5)
            }
            ChoiceRow(
                tr(R.string.soundproof_min_votes),
                listOf(1, 2, 3, 5, 10),
                sp.minVotes,
                { it.toString() },
                info = tr(R.string.soundproof_min_votes_info),
            ) { c.settings.setSoundProofMinVotes(it) }
        }

        group(tr(R.string.soundproof_filter_where)) {
            SwitchRow(
                tr(R.string.soundproof_block_autoplay),
                sp.blockAutoplay,
                info = tr(R.string.soundproof_block_autoplay_info),
            ) { c.settings.setSoundProofBlockAutoplay(it) }
            SwitchRow(
                tr(R.string.soundproof_block_mixes),
                sp.blockMixes,
                info = tr(R.string.soundproof_block_mixes_info),
            ) { c.settings.setSoundProofBlockMixes(it) }
            SwitchRow(
                tr(R.string.soundproof_block_quick_picks),
                sp.blockQuickPicks,
                info = tr(R.string.soundproof_block_quick_picks_info),
            ) { c.settings.setSoundProofBlockQuickPicks(it) }
            SwitchRow(
                tr(R.string.soundproof_block_smart_downloads),
                sp.blockSmartDownloads,
                info = tr(R.string.soundproof_block_smart_downloads_info),
            ) { c.settings.setSoundProofBlockSmartDownloads(it) }
        }

        group(tr(R.string.soundproof_database)) {
            SwitchRow(
                tr(R.string.soundproof_show_badge),
                sp.showBadge,
                info = tr(R.string.soundproof_show_badge_info),
            ) { c.settings.setSoundProofShowBadge(it) }

            val statusText = when {
                sync.syncing -> tr(R.string.soundproof_syncing)
                sync.artistCount > 0 -> tr(R.string.soundproof_synced_count, sync.artistCount)
                else -> tr(R.string.soundproof_not_synced)
            }
            LinkRow(
                tr(R.string.soundproof_sync_now),
                value = statusText,
                action = true,
            ) {
                if (!sync.syncing) {
                    Toast.makeText(context, tr(R.string.soundproof_syncing), Toast.LENGTH_SHORT).show()
                    scope.launch {
                        c.soundProof.syncDump(forceFull = true).fold(
                            onSuccess = { n ->
                                Toast.makeText(context, tr(R.string.soundproof_sync_done, n), Toast.LENGTH_SHORT).show()
                            },
                            onFailure = {
                                Toast.makeText(context, tr(R.string.soundproof_sync_failed), Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                }
            }
        }

        if (overrides.isNotEmpty()) {
            group(tr(R.string.soundproof_local_overrides)) {
                overrides.entries.sortedBy { it.key }.forEach { (artist, kind) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "$artist · ${if (kind == LocalOverride.WHITELIST) tr(R.string.soundproof_whitelisted) else tr(R.string.soundproof_blacklisted)}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { c.soundProof.setOverride(artist, LocalOverride.NONE) }) {
                            Text(tr(R.string.soundproof_remove_override))
                        }
                    }
                }
            }
        }
    }
}
