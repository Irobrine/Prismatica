package desktop.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prism.music.R
import com.prism.music.data.prefs.SoundProofPrefs
import com.prism.music.data.soundproof.LocalOverride
import com.prism.music.data.soundproof.SoundProofStatus
import com.prism.music.data.soundproof.SoundProofVerdict
import com.prism.music.data.soundproof.VerdictLabel
import com.prism.music.data.soundproof.normalizeArtistKey
import com.prism.music.tr
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.theme.PrismIcons
import desktop.soundproof.SoundProofClient
import desktop.soundproof.SoundProofRepository
import kotlinx.coroutines.launch

/**
 * The SoundProof engine the badges and vote dialog use when one isn't passed in. The host (Main) provides the same
 * [SoundProofRepository] it gives the recommendation filters; tests can pass it directly or provide this local.
 */
val LocalSoundProofRepository = compositionLocalOf<SoundProofRepository?> { null }

/** The SoundProof switches, when the host wants badges to honour "Show badge" without checking themselves. */
val LocalSoundProofPrefs = compositionLocalOf<SoundProofPrefs?> { null }

private val HumanGreen = Color(0xFF22C55E)
private val HumanLeanGreen = Color(0xFF10B981)
private val AiRed = Color(0xFFEF4444)
private val AiLeanAmber = Color(0xFFF59E0B)
private val NeutralSlate = Color(0xFF94A3B8)

private fun verdictColor(verdict: SoundProofVerdict): Color = when (verdict.label) {
    VerdictLabel.AI -> if (verdict.tugPct >= 50 || verdict.verified) AiRed else AiLeanAmber
    VerdictLabel.HUMAN -> if (verdict.tugPct >= 50 || verdict.verified) HumanGreen else HumanLeanGreen
    VerdictLabel.TIE, VerdictLabel.UNKNOWN -> NeutralSlate
}

/** Opens [url] in the computer's browser (the phone's Intent.ACTION_VIEW). */
internal fun openSoundProofUrl(url: String) {
    runCatching {
        if (java.awt.Desktop.isDesktopSupported()) {
            java.awt.Desktop.getDesktop().browse(java.net.URI(url))
        }
    }
}

/**
 * The phone's tappable Human/AI pill: shows the local override if there is one, else the cached/fetched verdict.
 * Uses the passed [repository], else [LocalSoundProofRepository]. When [prefs] is provided (or the host supplies
 * [LocalSoundProofPrefs]) and SoundProof or its badge is off, nothing is drawn.
 */
@Composable
fun SoundProofBadge(
    artistName: String,
    modifier: Modifier = Modifier,
    repository: SoundProofRepository? = LocalSoundProofRepository.current,
    prefs: SoundProofPrefs? = LocalSoundProofPrefs.current,
    onClick: () -> Unit,
) {
    if (artistName.isBlank() || repository == null) return
    if (prefs != null && (!prefs.enabled || !prefs.showBadge)) return
    val rev by repository.revision.collectAsState()
    val overrides by repository.overrides.collectAsState()
    var status by remember(repository, artistName) { mutableStateOf(repository.statusSync(artistName)) }

    LaunchedEffect(repository, artistName, rev) {
        status = repository.getStatusLive(artistName, forceRefresh = false)
    }

    val override = overrides[normalizeArtistKey(artistName)] ?: LocalOverride.NONE
    val verdict = status?.let { SoundProofVerdict.compute(it) }

    val (label, tint) = when {
        override == LocalOverride.WHITELIST -> tr(R.string.soundproof_whitelisted) to HumanGreen
        override == LocalOverride.BLACKLIST -> tr(R.string.soundproof_blacklisted) to AiRed
        verdict == null || verdict.isEmpty -> tr(R.string.soundproof_no_data) to NeutralSlate
        verdict.label == VerdictLabel.TIE -> tr(R.string.soundproof_tie) to NeutralSlate
        verdict.verified && verdict.isAi -> "${tr(R.string.soundproof_verified)} ${tr(R.string.soundproof_vote_ai)}" to AiRed
        verdict.verified && !verdict.isAi -> "${tr(R.string.soundproof_verified)} ${tr(R.string.soundproof_vote_human)}" to HumanGreen
        verdict.isAi -> "${verdict.tugPct}% ${tr(R.string.soundproof_vote_ai)}" to verdictColor(verdict)
        else -> "${verdict.tugPct}% ${tr(R.string.soundproof_vote_human)}" to verdictColor(verdict)
    }

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .testTag("soundproof_badge"),
        shape = RoundedCornerShape(999.dp),
        color = tint.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (verdict?.verified == true && override == LocalOverride.NONE) {
                Icon(
                    imageVector = PrismIcons.CheckCircle,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(12.dp),
                )
            }
            Text(
                text = label,
                color = tint,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Desktop version of the phone's SoundProof vote sheet: a window dialog ([PrismSheet]) with the artist's Human/AI
 * verdict, vote buttons (locked when verified), local whitelist/blacklist override, report link and optional
 * Settings shortcut. No Android pieces (no Toast/Intent); errors show inside the dialog, links open in the browser.
 */
@Composable
fun SoundProofVoteSheet(
    artistName: String,
    onDismiss: () -> Unit,
    repository: SoundProofRepository? = LocalSoundProofRepository.current,
    onOpenSettings: (() -> Unit)? = null,
    onOpenLink: (String) -> Unit = ::openSoundProofUrl,
) {
    val repo = repository ?: return
    val scope = rememberCoroutineScope()
    val overrides by repo.overrides.collectAsState()

    var status by remember(repo, artistName) { mutableStateOf(repo.statusSync(artistName) ?: SoundProofStatus()) }
    var loading by remember(repo, artistName) { mutableStateOf(true) }
    var voting by remember(repo, artistName) { mutableStateOf(false) }
    var error by remember(repo, artistName) { mutableStateOf<String?>(null) }

    LaunchedEffect(repo, artistName) {
        loading = true
        error = null
        status = repo.getStatusLive(artistName, forceRefresh = true)
        loading = false
    }

    val verdict = SoundProofVerdict.compute(status)
    val themeColor = verdictColor(verdict)
    val override = overrides[normalizeArtistKey(artistName)] ?: LocalOverride.NONE

    PrismSheet(onDismiss = onDismiss) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(top = 8.dp, bottom = 22.dp)
                .testTag("soundproof_sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header: artist name + verdict percentage
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = artistName,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (status.verified) {
                            Icon(
                                imageVector = PrismIcons.CheckCircle,
                                contentDescription = tr(R.string.soundproof_verified),
                                tint = themeColor,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                    Text(
                        text = tr(R.string.soundproof_title),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(horizontalAlignment = Alignment.End) {
                    if (loading) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    } else {
                        Text(
                            text = if (verdict.isEmpty) "—%" else "${verdict.tugPct}%",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = themeColor,
                        )
                        Text(
                            text = when (verdict.label) {
                                VerdictLabel.AI -> tr(R.string.soundproof_vote_ai)
                                VerdictLabel.HUMAN -> tr(R.string.soundproof_vote_human)
                                VerdictLabel.TIE -> tr(R.string.soundproof_tie)
                                VerdictLabel.UNKNOWN -> tr(R.string.soundproof_no_data)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = themeColor,
                        )
                    }
                }
            }

            // Human vs AI meter
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                if (!verdict.isEmpty) {
                    Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                        if (verdict.humanPct > 0) {
                            Box(
                                modifier = Modifier
                                    .weight(verdict.humanPct.toFloat())
                                    .fillMaxHeight()
                                    .background(HumanGreen),
                            )
                        }
                        if (verdict.aiPct > 0) {
                            Box(
                                modifier = Modifier
                                    .weight(verdict.aiPct.toFloat())
                                    .fillMaxHeight()
                                    .background(AiRed),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "+${status.humanVotes} ${tr(R.string.soundproof_vote_human).lowercase()}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (verdict.isEmpty) MaterialTheme.colorScheme.onSurfaceVariant else HumanGreen,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "+${status.aiVotes} ${tr(R.string.soundproof_vote_ai)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (verdict.isEmpty) MaterialTheme.colorScheme.onSurfaceVariant else AiRed,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            // Vote buttons or locked banner
            if (status.verified) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = PrismIcons.named("Lock"),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = tr(R.string.soundproof_vote_locked),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val votedHuman = status.myVote == "human"
                    val votedAi = status.myVote == "ai"
                    val cast: (String) -> Unit = { type ->
                        if (!voting) {
                            scope.launch {
                                voting = true
                                error = null
                                repo.vote(artistName, type).fold(
                                    onSuccess = { status = it },
                                    onFailure = { error = tr(R.string.soundproof_vote_failed) },
                                )
                                voting = false
                            }
                        }
                    }

                    if (votedHuman) {
                        OutlinedButton(
                            onClick = { cast("human") },
                            enabled = !voting && !loading,
                            modifier = Modifier.weight(1f).testTag("soundproof_vote_human"),
                            border = BorderStroke(2.dp, HumanGreen),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = HumanGreen),
                        ) {
                            Text(tr(R.string.soundproof_vote_human), fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Button(
                            onClick = { cast("human") },
                            enabled = !voting && !loading,
                            modifier = Modifier.weight(1f).testTag("soundproof_vote_human"),
                            colors = ButtonDefaults.buttonColors(containerColor = HumanGreen, contentColor = Color(0xFF052E16)),
                        ) {
                            Text(tr(R.string.soundproof_vote_human), fontWeight = FontWeight.Bold)
                        }
                    }

                    if (votedAi) {
                        OutlinedButton(
                            onClick = { cast("ai") },
                            enabled = !voting && !loading,
                            modifier = Modifier.weight(1f).testTag("soundproof_vote_ai"),
                            border = BorderStroke(2.dp, AiRed),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = AiRed),
                        ) {
                            Text(tr(R.string.soundproof_vote_ai), fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Button(
                            onClick = { cast("ai") },
                            enabled = !voting && !loading,
                            modifier = Modifier.weight(1f).testTag("soundproof_vote_ai"),
                            colors = ButtonDefaults.buttonColors(containerColor = AiRed, contentColor = Color(0xFF450A0A)),
                        ) {
                            Text(tr(R.string.soundproof_vote_ai), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            error?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("soundproof_sheet_error"),
                )
            }

            // Local override controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when (override) {
                        LocalOverride.WHITELIST -> tr(R.string.soundproof_whitelisted)
                        LocalOverride.BLACKLIST -> tr(R.string.soundproof_blacklisted)
                        LocalOverride.NONE -> tr(R.string.soundproof_local_overrides)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = when (override) {
                        LocalOverride.WHITELIST -> HumanGreen
                        LocalOverride.BLACKLIST -> AiRed
                        LocalOverride.NONE -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (override != LocalOverride.NONE) {
                        TextButton(
                            onClick = { repo.setOverride(artistName, LocalOverride.NONE) },
                            modifier = Modifier.testTag("soundproof_remove_override"),
                        ) {
                            Text(tr(R.string.soundproof_remove_override))
                        }
                    } else {
                        TextButton(
                            onClick = { repo.setOverride(artistName, LocalOverride.WHITELIST) },
                            modifier = Modifier.testTag("soundproof_whitelist"),
                        ) {
                            Text(tr(R.string.soundproof_whitelist), color = HumanGreen)
                        }
                        TextButton(
                            onClick = { repo.setOverride(artistName, LocalOverride.BLACKLIST) },
                            modifier = Modifier.testTag("soundproof_blacklist"),
                        ) {
                            Text(tr(R.string.soundproof_blacklist), color = AiRed)
                        }
                    }
                }
            }

            // Footer: Settings + Report mistake
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenSettings != null) {
                    TextButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.testTag("soundproof_open_settings"),
                    ) {
                        Text(tr(R.string.soundproof_settings_action))
                    }
                } else {
                    Spacer(Modifier.width(1.dp))
                }
                TextButton(
                    onClick = { onOpenLink(SoundProofClient.WIKI_APPEAL) },
                    modifier = Modifier.testTag("soundproof_report_mistake"),
                ) {
                    Text(tr(R.string.soundproof_report_mistake))
                }
            }
        }
    }
}
