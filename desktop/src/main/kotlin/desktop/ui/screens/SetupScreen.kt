package desktop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.looks.Look
import com.prism.music.data.looks.LookStore
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.tr
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismOutlinedButton
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.components.frostFill
import com.prism.music.ui.screens.settings.PickListOption
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.theme.PrismTokens
import com.prism.music.ui.theme.hairline
import com.prism.music.ui.theme.isAppDark
import desktop.app.DesktopFirstRun
import desktop.data.DesktopLanguage
import desktop.ui.settings.pages.PageSample
import desktop.ui.settings.pages.rememberColors
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/* The first run's pages: the set-up (1.9.1, a new install: language, look, music), the welcome screen (an install that
 * was there before and isn't set up), a Prism Account and the artist picker. */

const val SETUP_TAG = "setup"
const val SETUP_NEXT_TAG = "setup:next"
const val SETUP_SKIP_TAG = "setup:skip"
const val SETUP_BACK_TAG = "setup:back"
const val SETUP_LANGUAGES_TAG = "setup:languages"
const val SETUP_LANGUAGE_TAG = "setup:language"
const val SETUP_SCROLL_TAG = "setup:scroll"
const val SETUP_MUSIC_ACCOUNT_TAG = "setup:music:account"
const val SETUP_MUSIC_SIGNIN_TAG = "setup:music:signin"
const val SETUP_MUSIC_IMPORT_TAG = "setup:music:import"
const val SETUP_MUSIC_RESTORE_TAG = "setup:music:restore"
fun setupLookTag(id: String) = "setup:look:$id"

/**
 * The Looks the set-up offers, "As Prism comes" first: a light one with serif type, one in neon on dark, a soft rounded
 * one and black and white. None of them changes the icons, which would need a restart to show.
 */
internal val setupLooks: List<String> = listOf("prism", "paper", "neon", "soft", "minimal")

/**
 * The set-up: three short steps, each with Back (after the first) and a way past it. The step is stored in the phone's
 * settings (`BehaviorPrefs.setupStep`). [onDone]: skipped to the end, on to the artist picker. [onPickLanguage] saves
 * the picked language (default [DesktopLanguage.save]); the app applies it at the next start.
 * [onPickLook] applies a picked Look (default: [LookStore.apply], quiet); the music choices call their callbacks.
 */
@Composable
fun SetupScreen(
    prefs: SettingsRepository,
    looks: LookStore?,
    onAccount: () -> Unit,
    onSignIn: () -> Unit,
    onImport: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    onRestore: () -> Unit = {},
    onPickLanguage: (String) -> Unit = { DesktopLanguage.save(it) },
    onPickLook: ((Look) -> Unit)? = null,
    initialLanguage: String? = null,
) {
    val settings = LocalAppSettings.current
    val stored = DesktopFirstRun.stepOf(settings.behavior.setupStep)
    var step by remember { mutableIntStateOf(stored) }
    var pickedLanguage by remember { mutableStateOf(initialLanguage ?: DesktopLanguage.picked()) }
    val scope = rememberCoroutineScope()

    fun go(to: Int) {
        val next = DesktopFirstRun.stepOf(to)
        step = next
        prefs.setSetupStep(next)
    }

    val colors = PrismDesktopTheme.colors
    Box(
        modifier.fillMaxSize().background(colors.material.background).testTag(SETUP_TAG),
        contentAlignment = Alignment.TopCenter,
    ) {
        // A phone's width in the middle on a desktop window.
        Column(Modifier.widthIn(max = 480.dp).fillMaxSize()) {
            SetupTop(
                step,
                onBack = if (DesktopFirstRun.canGoBack(step)) ({ DesktopFirstRun.previousStep(step)?.let { go(it) } }) else null,
                onSkip = if (step < DesktopFirstRun.STEPS) ({ DesktopFirstRun.nextStep(step)?.let { go(it) } }) else null,
            )
            val middle = Modifier.weight(1f).fillMaxWidth()
            when (step) {
                DesktopFirstRun.LANGUAGE -> LanguageStep(middle, pickedLanguage) { tag ->
                    pickedLanguage = tag
                    // Stored before the change: a language change restarts Prism, which comes back to this step.
                    scope.launch {
                        prefs.keepSetupStep(DesktopFirstRun.LANGUAGE)
                        onPickLanguage(tag)
                    }
                }
                DesktopFirstRun.LOOK -> LookStep(middle, looks, onPickLook)
                else -> MusicStep(middle, onAccount, onSignIn, onImport, onRestore)
            }
            val below = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp).heightIn(min = 52.dp)
            if (step < DesktopFirstRun.STEPS) {
                PrismButton(onClick = { DesktopFirstRun.nextStep(step)?.let { go(it) } }, below.testTag(SETUP_NEXT_TAG)) {
                    Text(tr(R.string.setup_next), textAlign = TextAlign.Center)
                }
            } else {
                PrismTextButton(onClick = onDone, below.testTag(SETUP_SKIP_TAG)) {
                    Text(tr(R.string.skip_for_now), textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** Back, where one is, three dots (read as "2 of 3"), and Skip. */
@Composable
private fun SetupTop(step: Int, onBack: (() -> Unit)?, onSkip: (() -> Unit)?) {
    val ink = MaterialTheme.colorScheme.onSurface
    Box(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (onBack != null) Box(Modifier.align(Alignment.CenterStart)) {
            IconButton(onClick = onBack, modifier = Modifier.testTag(SETUP_BACK_TAG)) {
                Icon(PrismIcons.ArrowBack, tr(R.string.back), Modifier.size(20.dp))
            }
        }
        val where = tr(R.string.reorder_position, step, DesktopFirstRun.STEPS)
        Row(
            Modifier.align(Alignment.Center).semantics(mergeDescendants = true) { contentDescription = where }.padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (i in 1..DesktopFirstRun.STEPS) Box(
                Modifier.size(8.dp).clip(CircleShape).background(ink.copy(alpha = if (i == step) 0.9f else 0.25f)),
            )
        }
        if (onSkip != null) PrismTextButton(
            onClick = onSkip,
            modifier = Modifier.align(Alignment.CenterEnd).testTag(SETUP_SKIP_TAG),
        ) { Text(tr(R.string.skip)) }
    }
}

@Composable
private fun SetupTitle(text: String) {
    Text(
        text, Modifier.padding(horizontal = 24.dp).semantics { heading() },
        style = MaterialTheme.typography.headlineSmall,
    )
}

/** The computer's language (preselected), then every language Prism has, each by its own name. */
@Composable
private fun LanguageStep(modifier: Modifier, selected: String, onPick: (String) -> Unit) {
    val choices = remember { DesktopLanguage.choices() }
    val now = choices.firstOrNull { it.tag.equals(selected, ignoreCase = true) }?.tag ?: DesktopLanguage.PHONE
    LazyColumn(modifier.testTag(SETUP_LANGUAGES_TAG)) {
        item(key = "head") {
            Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 12.dp)) {
                Text(tr(R.string.app_name), style = MaterialTheme.typography.displaySmall)
                Text(
                    tr(R.string.your_music_refracted), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(20.dp))
                Text(tr(R.string.language), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            }
        }
        choices.forEach { choice ->
            item(key = choice.tag.ifEmpty { "phone" }) {
                PickListOption(choice.label, choice.second, choice.tag == now, SETUP_LANGUAGE_TAG) {
                    if (choice.tag != now) onPick(choice.tag)
                }
            }
        }
    }
}

/**
 * A few of Prism's own Looks, each a small Prism page drawn from the Look itself through [LookStore.preview]. Picking
 * one puts it on, and Prism's own, first, takes it off again.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LookStep(modifier: Modifier, looks: LookStore?, onPickLook: ((Look) -> Unit)?) {
    val scope = rememberCoroutineScope()
    val currentFlow = remember(looks) { looks?.currentId ?: MutableStateFlow<String?>(null) }
    val current by currentFlow.collectAsState()
    val on = current ?: "prism"
    val offered = remember { setupLooks.mapNotNull { BuiltInLooks.of(it) } }
    Column(modifier.verticalScroll(rememberScrollState()).testTag(SETUP_SCROLL_TAG)) {
        SetupTitle(tr(R.string.setup_look_title))
        Text(
            tr(R.string.setup_look_hint), Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            offered.forEach { look ->
                SetupLookCard(looks, look, look.id == on, Modifier.width(148.dp)) {
                    if (look.id != on) {
                        val pick = onPickLook
                        if (pick != null) pick(look)
                        else scope.launch { looks?.apply(look, quiet = true) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupLookCard(looks: LookStore?, look: Look, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val ui = LocalUi.current
    val scheme = MaterialTheme.colorScheme
    val preview = remember(look, looks) { looks?.preview(look) ?: AppSettings() }
    val sample = rememberColors(preview, isAppDark(preview))
    Column(
        modifier.clip(ui.tile).background(frostFill(if (on) 2.6f else 1f))
            .then(if (on) Modifier.border(2.dp, PrismTokens.spectrumRing(), ui.tile) else Modifier.border(1.dp, scheme.hairline, ui.tile))
            .testTag(setupLookTag(look.id)).selectable(selected = on, role = Role.RadioButton, onClick = onClick).padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PageSample(sample, Modifier.fillMaxWidth().height(88.dp))
        Spacer(Modifier.height(6.dp))
        Text(
            if (look.id == "prism") tr(R.string.setup_as_prism_comes) else look.name,
            style = MaterialTheme.typography.labelLarge, color = scheme.onSurface, textAlign = TextAlign.Center,
        )
    }
}

/** Where the music comes from: today's ways, in plain words. */
@Composable
private fun MusicStep(modifier: Modifier, onAccount: () -> Unit, onSignIn: () -> Unit, onImport: () -> Unit, onRestore: () -> Unit) {
    Column(modifier.verticalScroll(rememberScrollState()).testTag(SETUP_SCROLL_TAG)) {
        SetupTitle(tr(R.string.setup_music_title))
        Spacer(Modifier.height(16.dp))
        val wide = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            MusicChoice(tr(R.string.kept_on_this_phone_no_email)) {
                PrismButton(onClick = onAccount, wide.testTag(SETUP_MUSIC_ACCOUNT_TAG)) {
                    Text(tr(R.string.make_a_prism_account), textAlign = TextAlign.Center)
                }
            }
            MusicChoice(tr(R.string.welcome_line_music)) {
                PrismOutlinedButton(onClick = onSignIn, wide.testTag(SETUP_MUSIC_SIGNIN_TAG)) {
                    Text(tr(R.string.sign_in_with_google), textAlign = TextAlign.Center)
                }
            }
            MusicChoice(tr(R.string.from_spotify_apple_music_and_more)) {
                PrismOutlinedButton(onClick = onImport, wide.testTag(SETUP_MUSIC_IMPORT_TAG)) {
                    Text(tr(R.string.import_playlist), textAlign = TextAlign.Center)
                }
            }
            PrismTextButton(onClick = onRestore, wide.testTag(SETUP_MUSIC_RESTORE_TAG)) {
                Text(tr(R.string.restore_from_a_backup), textAlign = TextAlign.Center)
            }
        }
    }
}

/** A button and, under it, what it does. */
@Composable
private fun MusicChoice(line: String, button: @Composable () -> Unit) {
    Column {
        button()
        Text(
            line, Modifier.fillMaxWidth().padding(top = 6.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
