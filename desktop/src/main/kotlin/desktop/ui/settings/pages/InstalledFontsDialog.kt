package desktop.ui.settings.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.theme.AppFonts
import desktop.ui.theme.LocalDesktopFontContext
import desktop.ui.theme.WindowsFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Test tags of [InstalledFontsDialog]. */
object InstalledFontsTags {
    const val DIALOG = "installed_fonts_dialog"
    const val LOADING = "installed_fonts_loading"
    const val EMPTY = "installed_fonts_empty"
    const val ERROR = "installed_fonts_error"
    const val LIST = "installed_fonts_list"
    const val ROW = "installedFont"
    const val RETRY = "installed_fonts_retry"
}

private sealed interface InstalledFontsState {
    data object Loading : InstalledFontsState
    data class Ready(val fonts: List<AppFonts.InstalledFont>) : InstalledFontsState
    data class Failed(val message: String) : InstalledFontsState
}

/**
 * The fonts installed on this Windows computer, each written in itself, to use for the whole app or the lyrics
 * ([slot]) as a picked file would be (the phone's InstalledFontsSheet, #318). [onPicked] gets the font's name once
 * it's copied into Prism's fonts folder; a click copies it on the IO thread through the shared AppFonts.importInstalled.
 * [load] is injectable so tests don't scan this computer's font folders.
 */
@Composable
fun InstalledFontsDialog(
    slot: AppFonts.FontSlot,
    onPicked: (String) -> Unit,
    onDismiss: () -> Unit,
    load: suspend () -> List<AppFonts.InstalledFont> = { withContext(Dispatchers.IO) { WindowsFonts.installed() } },
) {
    val fontContext = LocalDesktopFontContext.current ?: LocalContext.current
    val scope = rememberCoroutineScope()
    val currentLoad by rememberUpdatedState(load)
    var retry by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf<String?>(null) }
    val state by produceState<InstalledFontsState>(InstalledFontsState.Loading, slot, retry) {
        value = InstalledFontsState.Loading
        value = try {
            InstalledFontsState.Ready(currentLoad())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            InstalledFontsState.Failed(e.message ?: tr(R.string.that_font_couldn_t_be_used))
        }
    }
    PrismSheet(onDismiss) { close ->
        Column(Modifier.fillMaxWidth().padding(bottom = 20.dp).testTag(InstalledFontsTags.DIALOG)) {
            Text(
                if (slot == AppFonts.FontSlot.APP) tr(R.string.installed_fonts) else tr(R.string.installed_fonts_for_lyrics),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            Text(
                tr(R.string.installed_fonts_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp).testTag(InstalledFontsTags.ERROR),
                )
            }
            when (val current = state) {
                InstalledFontsState.Loading -> Text(
                    tr(R.string.d_loading),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp).testTag(InstalledFontsTags.LOADING),
                )
                is InstalledFontsState.Failed -> Column(Modifier.padding(20.dp)) {
                    Text(
                        current.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag(InstalledFontsTags.ERROR),
                    )
                    TextButton(onClick = { error = null; retry++ }, modifier = Modifier.testTag(InstalledFontsTags.RETRY)) {
                        Text(tr(R.string.try_again))
                    }
                }
                is InstalledFontsState.Ready -> if (current.fonts.isEmpty()) {
                    Text(
                        tr(R.string.no_installed_fonts),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp).testTag(InstalledFontsTags.EMPTY),
                    )
                } else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp).testTag(InstalledFontsTags.LIST)) {
                    items(current.fonts, key = { it.file.absolutePath }) { f ->
                        // Each name in its own face (a font that won't load reads in the app's).
                        val family = remember(f.file) { runCatching { FontFamily(Font(f.file)) }.getOrNull() }
                        Text(
                            f.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = family,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                                .testTag(InstalledFontsTags.ROW)
                                .clickable(enabled = importing == null) {
                                    importing = f.name
                                    error = null
                                    scope.launch {
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching { AppFonts.importInstalled(fontContext, f, slot) }
                                        }
                                        importing = null
                                        result.onSuccess { name ->
                                            onPicked(name)
                                            close {}
                                        }.onFailure { e ->
                                            error = e.message ?: tr(R.string.that_font_couldn_t_be_used)
                                        }
                                    }
                                }
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }
}
