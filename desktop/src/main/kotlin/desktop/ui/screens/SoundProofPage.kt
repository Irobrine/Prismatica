package desktop.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.prefs.SoundProofPrefs
import com.prism.music.data.soundproof.LocalOverride
import com.prism.music.tr
import com.prism.music.ui.screens.settings.ChoiceRow
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.SettingsGroup
import com.prism.music.ui.screens.settings.SliderRow
import com.prism.music.ui.screens.settings.SwitchRow
import com.prism.music.ui.theme.PrismIcons
import desktop.soundproof.SoundProofRepository
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * SoundProof's settings sub-page, the desktop copy of the phone's `SoundProofSettingsScreen`: the master switch,
 * cutoff percentage, minimum votes, the four filter surfaces, the badge switch, database sync state and the local
 * whitelist/blacklist overrides. Uses the shared settings kit (SettingsGroup + SwitchRow/SliderRow/ChoiceRow/LinkRow)
 * and only the phone's existing `soundproof_*` string ids (no desktop-only strings needed).
 *
 * The page is standalone so the host can show it inside its own settings frame or route. [onScheduleSync] is called
 * after the enable switch changes (the host schedules/cancels the daily dump job or background job); [onSyncNow], when
 * null, runs [SoundProofRepository.syncDump] in the page's coroutine scope. [onMessage] receives the user-facing
 * "Syncing…"/"updated"/"failed" words for a status line / toast.
 */
@Composable
fun SoundProofPage(
    repository: SoundProofRepository,
    settings: SoundProofPrefs,
    onSetEnabled: (Boolean) -> Unit,
    onSetCutoffPercent: (Int) -> Unit,
    onSetMinVotes: (Int) -> Unit,
    onSetBlockAutoplay: (Boolean) -> Unit,
    onSetBlockMixes: (Boolean) -> Unit,
    onSetBlockQuickPicks: (Boolean) -> Unit,
    onSetBlockSmartDownloads: (Boolean) -> Unit,
    onSetShowBadge: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** Called after the enable switch changed so the host schedules or cancels the periodic dump sync. */
    onScheduleSync: ((Boolean) -> Unit)? = null,
    /** "Sync database now"; null runs [SoundProofRepository.syncDump] with forceFull. */
    onSyncNow: (suspend () -> Result<Int>)? = null,
    onOpenAppeal: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onMessage: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val sync by repository.syncState.collectAsState()
    val overrides by repository.overrides.collectAsState()
    var notice by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 32.dp)
            .testTag("soundproof_page"),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        val back = onBack
        if (back != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back, modifier = Modifier.testTag("soundproof_back")) {
                    Icon(PrismIcons.ArrowBack, tr(R.string.back), tint = MaterialTheme.colorScheme.onSurface)
                }
                Text(tr(R.string.soundproof_title), style = MaterialTheme.typography.headlineSmall)
            }
        }
        Column(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            SettingsGroup(tr(R.string.soundproof_title), info = tr(R.string.soundproof_subtitle)) {
                SwitchRow(
                    tr(R.string.soundproof_enable),
                    settings.enabled,
                    info = tr(R.string.soundproof_enable_info),
                ) { on ->
                    onSetEnabled(on)
                    runCatching { onScheduleSync?.invoke(on) }
                    if (on && sync.artistCount == 0 && !sync.syncing) {
                        scope.launch { runCatching { repository.syncDump(forceFull = true) } }
                    }
                }
                SliderRow(
                    tr(R.string.soundproof_cutoff),
                    settings.cutoffPercent.toFloat(),
                    0f..100f,
                    { "${it.roundToInt()}%" },
                    steps = 19,
                    info = tr(R.string.soundproof_cutoff_info),
                ) { v -> onSetCutoffPercent(((v / 5f).roundToInt() * 5).coerceIn(0, 100)) }
                ChoiceRow(
                    tr(R.string.soundproof_min_votes),
                    listOf(1, 2, 3, 5, 10),
                    settings.minVotes,
                    { it.toString() },
                    info = tr(R.string.soundproof_min_votes_info),
                ) { onSetMinVotes(it) }
            }

            SettingsGroup(tr(R.string.soundproof_filter_where)) {
                SwitchRow(
                    tr(R.string.soundproof_block_autoplay),
                    settings.blockAutoplay,
                    info = tr(R.string.soundproof_block_autoplay_info),
                ) { onSetBlockAutoplay(it) }
                SwitchRow(
                    tr(R.string.soundproof_block_mixes),
                    settings.blockMixes,
                    info = tr(R.string.soundproof_block_mixes_info),
                ) { onSetBlockMixes(it) }
                SwitchRow(
                    tr(R.string.soundproof_block_quick_picks),
                    settings.blockQuickPicks,
                    info = tr(R.string.soundproof_block_quick_picks_info),
                ) { onSetBlockQuickPicks(it) }
                SwitchRow(
                    tr(R.string.soundproof_block_smart_downloads),
                    settings.blockSmartDownloads,
                    info = tr(R.string.soundproof_block_smart_downloads_info),
                ) { onSetBlockSmartDownloads(it) }
            }

            SettingsGroup(tr(R.string.soundproof_database)) {
                SwitchRow(
                    tr(R.string.soundproof_show_badge),
                    settings.showBadge,
                    info = tr(R.string.soundproof_show_badge_info),
                ) { onSetShowBadge(it) }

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
                        val syncingWord = tr(R.string.soundproof_syncing)
                        notice = syncingWord
                        onMessage(syncingWord)
                        scope.launch {
                            val syncCall: suspend () -> Result<Int> = onSyncNow ?: { repository.syncDump(forceFull = true) }
                            val result = runCatching { syncCall().getOrThrow() }
                            result.fold(
                                onSuccess = { n ->
                                    val done = tr(R.string.soundproof_sync_done, n)
                                    notice = done
                                    onMessage(done)
                                },
                                onFailure = {
                                    val failed = tr(R.string.soundproof_sync_failed)
                                    notice = failed
                                    onMessage(failed)
                                },
                            )
                        }
                    }
                }
                notice?.let { line ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                val openAppeal = onOpenAppeal
                if (openAppeal != null) {
                    LinkRow(
                        tr(R.string.soundproof_report_mistake),
                        external = true,
                        action = true,
                        onClick = openAppeal,
                    )
                }
            }

            if (overrides.isNotEmpty()) {
                SettingsGroup(tr(R.string.soundproof_local_overrides)) {
                    overrides.entries.sortedBy { it.key }.forEach { (artist, kind) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp)
                                .testTag("soundproof_override_$artist"),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "$artist · ${if (kind == LocalOverride.WHITELIST) tr(R.string.soundproof_whitelisted) else tr(R.string.soundproof_blacklisted)}",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { repository.setOverride(artist, LocalOverride.NONE) },
                                modifier = Modifier.testTag("soundproof_remove_$artist"),
                            ) {
                                Text(tr(R.string.soundproof_remove_override))
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Convenience overload with the app's settings store: every row writes through [SettingsRepository]'s own
 * SoundProof setters, so the saved settings and the filters see the same values. The host still passes
 * [onScheduleSync]/[onSyncNow] if it wants to schedule a background sync.
 */
@Composable
fun SoundProofPage(
    repository: SoundProofRepository,
    prefs: SettingsRepository,
    settings: AppSettings = prefs.current,
    modifier: Modifier = Modifier,
    onScheduleSync: ((Boolean) -> Unit)? = null,
    onSyncNow: (suspend () -> Result<Int>)? = null,
    onOpenAppeal: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onMessage: (String) -> Unit = {},
) = SoundProofPage(
    repository = repository,
    settings = settings.soundProof,
    onSetEnabled = { prefs.setSoundProofEnabled(it) },
    onSetCutoffPercent = { prefs.setSoundProofCutoff(it) },
    onSetMinVotes = { prefs.setSoundProofMinVotes(it) },
    onSetBlockAutoplay = { prefs.setSoundProofBlockAutoplay(it) },
    onSetBlockMixes = { prefs.setSoundProofBlockMixes(it) },
    onSetBlockQuickPicks = { prefs.setSoundProofBlockQuickPicks(it) },
    onSetBlockSmartDownloads = { prefs.setSoundProofBlockSmartDownloads(it) },
    onSetShowBadge = { prefs.setSoundProofShowBadge(it) },
    modifier = modifier,
    onScheduleSync = onScheduleSync,
    onSyncNow = onSyncNow,
    onOpenAppeal = onOpenAppeal,
    onBack = onBack,
    onMessage = onMessage,
)
