package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import desktop.offline.LocalOffline
import desktop.offline.Offline
import desktop.recognize.RecognizeButton
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.prism.music.ui.theme.PrismIcons as PhoneIcons

/**
 * Search as a Home section (the phone's HomeSearchSection, 1.8.9.6 #791): the glass pill opening Search on tap, with
 * the Recognize button on its trailing edge (only when this run offers recognition).
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun HomeSearchSection(
    title: String,
    placeholder: String,
    onSearch: () -> Unit,
    onNavigate: (Route) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Box(modifier.fillMaxWidth().testTag("home_search")) {
        Row(
            Modifier.fillMaxWidth().height(54.dp).clip(shapes.pill).background(colors.tileSurface)
                .border(1.dp, colors.chipBorder, shapes.pill)
                .clickable(onClickLabel = tr(R.string.search), onClick = onSearch)
                .padding(start = 16.dp, end = 8.dp)
                .testTag("homeSearchBar"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(PhoneIcons.Search, null, Modifier.size(20.dp), tint = colors.material.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text(
                text = placeholder,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                color = colors.material.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            RecognizeButton(
                tint = colors.material.onSurfaceVariant,
                onSearch = { q -> onNavigate(Route.Search(q)) },
                modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                buttonTag = "homeSearchRecognize",
            )
        }
    }
}

/**
 * Once, on a fresh computer: Performance mode, offered at the top of Home. Desktop has no slow-device detector, so
 * every eligible fresh install is asked once; either answer puts the card away for good (Settings has the switch).
 */
@Composable
fun PerformanceOffer(
    prefs: SettingsRepository? = null,
    settings: AppSettings = PrismDesktopTheme.settings,
    onAnswered: () -> Unit = {},
) {
    var answered by remember { mutableStateOf(false) }
    if (answered || settings.performanceMode || settings.performanceOffered) return
    HomeOfferCard(
        tag = "home_performance_offer",
        icon = PhoneIcons.named("Speed"),
        title = tr(R.string.make_prism_lighter_on_this_phone),
        body = tr(R.string.performance_mode_pauses_blur_moving_backgrounds),
    ) {
        TextButton(
            onClick = {
                answered = true
                runCatching { prefs?.setPerformanceOffered() }
                onAnswered()
            },
            modifier = Modifier.testTag("home_performance_no_thanks"),
        ) { Text(tr(R.string.no_thanks)) }
        TextButton(
            onClick = {
                answered = true
                runCatching { prefs?.setPerformanceMode(true) }
                onAnswered()
            },
            modifier = Modifier.testTag("home_performance_turn_on"),
        ) { Text(tr(R.string.turn_on)) }
    }
}

/**
 * Once, after setting up: Smart Downloads is off on a new install, so Home offers it. Either answer puts the card away
 * for good; it never shows in Offline mode (where downloads wait), nor to anyone who already answered.
 */
@Composable
fun SmartDownloadsOffer(
    prefs: SettingsRepository? = null,
    settings: AppSettings = PrismDesktopTheme.settings,
    onAnswered: () -> Unit = {},
) {
    val offline = LocalOffline.current
    val offlineMode = rememberOfflineMode(offline)
    var chosen by remember(prefs) { mutableStateOf<Boolean?>(if (prefs == null) settings.smartDownloads else null) }
    LaunchedEffect(prefs) {
        if (prefs != null) chosen = runCatching { prefs.smartDownloadsChosen() }.getOrDefault(false)
    }
    val show = chosen == false && settings.onboarded && !settings.behavior.offlineMode && !offlineMode
    SmartDownloadsOfferCard(show = show, prefs = prefs, offline = offline, onAnswered = onAnswered)
}

/** Phone-style entry point: whether Smart Downloads was ever answered (null/false asks while onboarded, true stays away). */
@Composable
fun SmartDownloadsOffer(answered: Boolean?, onAnswered: () -> Unit = {}) {
    val settings = PrismDesktopTheme.settings
    val offline = LocalOffline.current
    val offlineMode = rememberOfflineMode(offline)
    val show = answered == false && settings.onboarded && !settings.behavior.offlineMode && !offlineMode
    SmartDownloadsOfferCard(show = show, prefs = null, offline = offline, onAnswered = onAnswered)
}

@Composable
private fun SmartDownloadsOfferCard(
    show: Boolean,
    prefs: SettingsRepository?,
    offline: Offline?,
    onAnswered: () -> Unit,
) {
    var answeredLocally by remember { mutableStateOf(false) }
    if (answeredLocally || !show) return
    fun answer(on: Boolean) {
        answeredLocally = true
        runCatching { prefs?.setSmartDownloads(on) }
        runCatching { offline?.smartChanged(on) }
        onAnswered()
    }
    HomeOfferCard(
        tag = "home_smart_downloads_offer",
        icon = PhoneIcons.named("Download"),
        title = tr(R.string.smart_downloads_offer_title),
        body = tr(R.string.smart_downloads_offer_body),
    ) {
        TextButton(
            onClick = { answer(false) },
            modifier = Modifier.testTag("home_smart_downloads_not_now"),
        ) { Text(tr(R.string.not_now)) }
        TextButton(
            onClick = { answer(true) },
            modifier = Modifier.testTag("home_smart_downloads_turn_on"),
        ) { Text(tr(R.string.turn_on)) }
    }
}

@Composable
private fun HomeOfferCard(
    tag: String,
    icon: ImageVector,
    title: String,
    body: String,
    actions: @Composable () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Column(
        Modifier.fillMaxWidth().clip(shapes.rounded(16.dp)).background(colors.tileSurface)
            .border(1.dp, colors.chipBorder, shapes.rounded(16.dp))
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)
            .testTag(tag),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(22.dp), tint = colors.material.onSurface)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface)
                Text(body, style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actions() }
    }
}

/**
 * Offline (or Offline mode): Home says so, and that what it shows plays without a connection. In Offline mode a
 * "Turn off" button switches it back (as on the phone). Nothing shows when this run has no offline parts.
 */
@Composable
fun HomeOfflineNote(prefs: SettingsRepository? = null) {
    val offline = LocalOffline.current ?: return
    val onlineFlow = remember(offline) { offline.network.online }
    val offlineModeFlow = remember(offline) { offline.network.offlineMode }
    val online by onlineFlow.collectAsState()
    val offlineMode by offlineModeFlow.collectAsState()
    if (online && !offlineMode) return
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    Row(
        Modifier.fillMaxWidth().clip(shapes.rounded(16.dp)).background(colors.tileSurface)
            .border(1.dp, colors.chipBorder, shapes.rounded(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("home_offline_note"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PhoneIcons.named("CloudOff"), null, Modifier.size(22.dp), tint = colors.material.onSurface)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                tr(if (offlineMode) R.string.offline_mode else R.string.you_re_offline),
                style = MaterialTheme.typography.titleSmall,
                color = colors.material.onSurface,
            )
            Text(
                tr(R.string.home_shows_the_music_on_this),
                style = MaterialTheme.typography.bodySmall,
                color = colors.material.onSurfaceVariant,
            )
        }
        if (offlineMode) TextButton(
            onClick = {
                // Both: the live network state at once, and the saved switch (whose flow also keeps them together).
                runCatching { offline.network.setOfflineMode(false) }
                runCatching { prefs?.setOfflineMode(false) }
            },
            modifier = Modifier.testTag("home_offline_turn_off"),
        ) { Text(tr(R.string.turn_off)) }
    }
}

@Composable
private fun rememberOfflineMode(offline: Offline?): Boolean {
    val flow: StateFlow<Boolean> = remember(offline) { offline?.network?.offlineMode ?: MutableStateFlow(false) }
    val value by flow.collectAsState()
    return value
}

/** The banners at the top of Home: the two once-only offers and the offline note. */
@Composable
internal fun HomeBanners(
    prefs: SettingsRepository?,
    offersWait: Boolean,
    settings: AppSettings,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().testTag("home_banners"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!offersWait) {
            PerformanceOffer(prefs = prefs, settings = settings)
            SmartDownloadsOffer(prefs = prefs, settings = settings)
        }
        HomeOfflineNote(prefs = prefs)
    }
}
