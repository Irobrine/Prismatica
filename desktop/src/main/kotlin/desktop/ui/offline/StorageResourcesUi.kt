package desktop.ui.offline

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.SettingsGroup
import desktop.offline.DownloadInfo
import desktop.offline.LocalOffline
import desktop.offline.Offline
import desktop.offline.StemBreakdown
import desktop.offline.StemCategory
import desktop.offline.StorageBreakdown
import desktop.offline.StorageCategory
import desktop.offline.StorageResources
import desktop.offline.SyncedLossless
import desktop.offline.VideoDownloadInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** The phone's 5-second confirmation delay on every Clear row (IO220 #757). */
const val RESOURCE_CLEAR_DELAY_SECONDS = 5

/** Tags for tests of [ResourceManagementGroup]. */
object StorageResourcesTags {
    const val ROOT = "storage_resources"
    const val STORAGE_USED = "storage_resources_storage_used"
    const val UNAVAILABLE = "storage_resources_unavailable"
    const val STEMS_ROW = "storage_resources_vocals_and_stems"
    const val STEMS_SHEET = "storage_resources_stems_sheet"
    const val CLEAR_ALL = "storage_resources_clear_all"
    const val CLEAR_ALL_DIALOG = "storage_resources_clear_all_dialog"
    const val CLEAR_ALL_CONFIRM = "storage_resources_clear_all_confirm"
    fun row(category: StorageCategory) = "storage_resources_${category.name.lowercase(Locale.ROOT)}"
    fun clear(category: StorageCategory) = "storage_resources_clear_${category.name.lowercase(Locale.ROOT)}"
    fun dialog(category: StorageCategory) = "storage_resources_dialog_${category.name.lowercase(Locale.ROOT)}"
    fun stemRow(category: StemCategory) = "storage_resources_stem_${category.name.lowercase(Locale.ROOT)}"
    fun stemClear(category: StemCategory) = "storage_resources_stem_clear_${category.name.lowercase(Locale.ROOT)}"
    fun stemDialog(category: StemCategory) = "storage_resources_stem_dialog_${category.name.lowercase(Locale.ROOT)}"
}

/** Extra clears a host (Main/Settings) can hand to [ResourceManagementGroup] when building StorageResources itself. */
data class StorageResourceHooks(
    val clearModels: (() -> Unit)? = null,
    val clearStems: (() -> Unit)? = null,
    val clearImageCache: (() -> Unit)? = null,
    val clearSing: (() -> Unit)? = null,
    val clearAnalysis: (() -> Unit)? = null,
    val clearEnhance: (() -> Unit)? = null,
    val clearUpdates: (() -> Unit)? = null,
    val clearWaves: (() -> Unit)? = null,
    val imageCacheBytes: (() -> Long)? = null,
) {
    val any: Boolean get() = clearModels != null || clearStems != null || clearImageCache != null ||
        clearSing != null || clearAnalysis != null || clearEnhance != null || clearUpdates != null ||
        clearWaves != null || imageCacheBytes != null
}

/** Bytes in the phone's DataUsageLogic.formatBytes style ("1.2 KB", "3.4 MB", "5.00 GB"). */
fun storageBytesText(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

/**
 * A Clear row that asks first (the phone's ClearRow, IO220 #757): a click opens a dialog naming what goes ([what]);
 * Cancel keeps it all and only Clear runs [onClear]. [confirmDelaySeconds] > 0 keeps Clear disabled while counting down.
 * When [enabled] is false the row is drawn disabled and cannot open the dialog.
 */
@Composable
fun ResourceClearRow(
    title: String,
    value: String?,
    info: String?,
    what: String,
    enabled: Boolean = true,
    confirmDelaySeconds: Int = RESOURCE_CLEAR_DELAY_SECONDS,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    rowTag: String = "",
    dialogTag: String = "storage_resources_clear_dialog",
    confirmTag: String = "storage_resources_clear_confirm",
    cancelTag: String = "storage_resources_clear_cancel",
) {
    var asking by remember { mutableStateOf(false) }
    val rowModifier = if (rowTag.isNotEmpty()) modifier.testTag(rowTag) else modifier
    LinkRow(title, modifier = rowModifier, value = value, info = info, enabled = enabled, action = true) {
        if (enabled) asking = true
    }
    if (asking) ClearConfirmDialog(
        title = title,
        what = what,
        seconds = confirmDelaySeconds,
        onDismiss = { asking = false },
        onConfirm = { asking = false; onClear() },
        dialogTag = dialogTag,
        confirmTag = confirmTag,
        cancelTag = cancelTag,
    )
}

@Composable
private fun ClearConfirmDialog(
    title: String,
    what: String,
    seconds: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    dialogTag: String,
    confirmTag: String,
    cancelTag: String,
) {
    var remaining by remember { mutableIntStateOf(seconds.coerceAtLeast(0)) }
    LaunchedEffect(seconds) {
        remaining = seconds.coerceAtLeast(0)
        while (remaining > 0) {
            delay(1_000L)
            remaining--
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(dialogTag),
        title = { Text(title) },
        text = { Text(what) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = remaining <= 0,
                modifier = Modifier.testTag(confirmTag),
            ) {
                Text(if (remaining > 0) tr(R.string.rm_clear_in_seconds, remaining) else tr(R.string.clear))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(cancelTag)) { Text(tr(R.string.cancel)) }
        },
    )
}

/**
 * Settings → Downloads & data → Resource management, desktop-native (the phone's DdResourceManagement): storage used
 * and free space, and the six categories measured by StorageResources.measure — Downloaded music, Smart downloads &
 * cache, Models & dictionaries, Animated covers storage, Vocals & stems (a sub-sheet with its five stores and Clear
 * all), and Image & app cache. Each Clear asks first with the phone's 5-second countdown. Reads [Offline]'s bound
 * StorageResources (with its clear hooks) or builds one from [dataDir] + [hooks]; with neither, every row is disabled
 * and honest ("Empty") and nothing can be cleared. Reusable inside a Settings group (it renders rows, not its own
 * group card).
 */
@Composable
fun ResourceManagementGroup(
    offline: Offline? = LocalOffline.current,
    dataDir: File? = null,
    hooks: StorageResourceHooks = StorageResourceHooks(),
    onMessage: ((String) -> Unit)? = null,
    refreshSignal: Any? = null,
    modifier: Modifier = Modifier,
    confirmDelaySeconds: Int = RESOURCE_CLEAR_DELAY_SECONDS,
    resourcesOverride: StorageResources? = null,
) {
    val scope = rememberCoroutineScope()
    val resources = remember(offline, dataDir, hooks, resourcesOverride) {
        resourcesOverride ?: when {
            offline != null && (dataDir == null || !hooks.any) -> offline.storageResources()
            offline != null && dataDir != null -> StorageResources(
                dataDir,
                downloads = offline.downloads,
                videoDownloads = offline.videoDownloads,
                canvasStore = offline.canvasStore,
                clearModels = hooks.clearModels ?: offline.clearModels,
                clearStems = hooks.clearStems ?: offline.clearStems,
                clearImageCache = hooks.clearImageCache ?: offline.clearImageCache,
                clearSing = hooks.clearSing,
                clearAnalysis = hooks.clearAnalysis,
                clearEnhance = hooks.clearEnhance,
                clearUpdates = hooks.clearUpdates,
                clearWaves = hooks.clearWaves,
                imageCacheBytes = hooks.imageCacheBytes,
            )
            dataDir != null -> StorageResources(
                dataDir,
                clearModels = hooks.clearModels,
                clearStems = hooks.clearStems,
                clearImageCache = hooks.clearImageCache,
                clearSing = hooks.clearSing,
                clearAnalysis = hooks.clearAnalysis,
                clearEnhance = hooks.clearEnhance,
                clearUpdates = hooks.clearUpdates,
                clearWaves = hooks.clearWaves,
                imageCacheBytes = hooks.imageCacheBytes,
            )
            else -> null
        }
    }
    val downloadsFlow: Flow<Map<String, DownloadInfo>> = offline?.downloads?.downloads ?: flowOf(emptyMap())
    val videosFlow: Flow<Map<String, VideoDownloadInfo>> = offline?.videoDownloads?.videos ?: flowOf(emptyMap())
    val syncedFlow: Flow<Map<String, SyncedLossless>> = offline?.losslessSync?.songs ?: flowOf(emptyMap())
    val downloadsState by downloadsFlow.collectAsState(initial = emptyMap())
    val videosState by videosFlow.collectAsState(initial = emptyMap())
    val syncedState by syncedFlow.collectAsState(initial = emptyMap())
    var version by remember { mutableIntStateOf(0) }
    val breakdown by produceState(
        StorageBreakdown(),
        resources, version, refreshSignal, downloadsState, videosState, syncedState,
    ) {
        value = withContext(Dispatchers.IO) {
            runCatching { resources?.measure() }.getOrNull() ?: StorageBreakdown()
        }
    }
    val freeDir = dataDir ?: File(System.getProperty("user.home") ?: ".")
    val freeBytes = remember(version, breakdown, freeDir) {
        runCatching { freeDir.usableSpace }.getOrDefault(0L)
    }

    fun sizeValue(bytes: Long): String =
        if (bytes > 0L) tr(R.string.tap_to_clear, storageBytesText(bytes)) else tr(R.string.rm_empty)

    fun notifyDone() { onMessage?.invoke(tr(R.string.done)) }

    fun clearCategory(category: StorageCategory) {
        val res = resources ?: return
        scope.launch {
            runCatching { res.clear(category) }
            version++
            notifyDone()
        }
    }

    fun clearStem(category: StemCategory) {
        val res = resources ?: return
        scope.launch {
            runCatching { res.clearStem(category) }
            version++
            notifyDone()
        }
    }

    var showStemsSheet by remember { mutableStateOf(false) }

    Column(modifier.fillMaxWidth().testTag(StorageResourcesTags.ROOT)) {
        LinkRow(
            tr(R.string.rm_storage_used),
            modifier = Modifier.testTag(StorageResourcesTags.STORAGE_USED),
            value = storageBytesText(breakdown.total),
            info = tr(
                R.string.rm_storage_breakdown,
                storageBytesText(breakdown.downloads),
                storageBytesText(breakdown.smartDownloads),
                storageBytesText(breakdown.modelsAndDictionaries),
                storageBytesText(breakdown.animatedCovers),
                storageBytesText(breakdown.vocalsAndStems),
                storageBytesText(breakdown.imageAndAppCache),
            ) + "\n" + tr(R.string.rm_device_free, storageBytesText(freeBytes)),
            enabled = resources != null,
        ) {}
        if (resources == null) Box(Modifier.fillMaxWidth().height(0.dp).testTag(StorageResourcesTags.UNAVAILABLE))

        ResourceClearRow(
            title = tr(R.string.rm_downloads),
            value = sizeValue(breakdown.downloads),
            info = tr(R.string.rm_downloads_info),
            what = tr(R.string.rm_downloads_clear_what),
            enabled = resources != null && breakdown.downloads > 0L,
            confirmDelaySeconds = confirmDelaySeconds,
            onClear = { clearCategory(StorageCategory.DOWNLOADS) },
            rowTag = StorageResourcesTags.row(StorageCategory.DOWNLOADS),
            dialogTag = StorageResourcesTags.dialog(StorageCategory.DOWNLOADS),
            confirmTag = StorageResourcesTags.clear(StorageCategory.DOWNLOADS),
        )
        ResourceClearRow(
            title = tr(R.string.rm_smart_downloads),
            value = sizeValue(breakdown.smartDownloads),
            info = tr(R.string.rm_smart_downloads_info),
            what = tr(R.string.rm_smart_downloads_clear_what),
            enabled = resources != null && breakdown.smartDownloads > 0L,
            confirmDelaySeconds = confirmDelaySeconds,
            onClear = { clearCategory(StorageCategory.SMART_DOWNLOADS) },
            rowTag = StorageResourcesTags.row(StorageCategory.SMART_DOWNLOADS),
            dialogTag = StorageResourcesTags.dialog(StorageCategory.SMART_DOWNLOADS),
            confirmTag = StorageResourcesTags.clear(StorageCategory.SMART_DOWNLOADS),
        )
        ResourceClearRow(
            title = tr(R.string.rm_models_dictionaries),
            value = sizeValue(breakdown.modelsAndDictionaries),
            info = tr(R.string.rm_models_dictionaries_info),
            what = tr(R.string.rm_models_dictionaries_clear_what),
            enabled = resources != null && breakdown.modelsAndDictionaries > 0L,
            confirmDelaySeconds = confirmDelaySeconds,
            onClear = { clearCategory(StorageCategory.MODELS_AND_DICTIONARIES) },
            rowTag = StorageResourcesTags.row(StorageCategory.MODELS_AND_DICTIONARIES),
            dialogTag = StorageResourcesTags.dialog(StorageCategory.MODELS_AND_DICTIONARIES),
            confirmTag = StorageResourcesTags.clear(StorageCategory.MODELS_AND_DICTIONARIES),
        )
        ResourceClearRow(
            title = tr(R.string.rm_animated_covers),
            value = sizeValue(breakdown.animatedCovers),
            info = tr(R.string.rm_animated_covers_info),
            what = tr(R.string.rm_animated_covers_clear_what),
            enabled = resources != null && breakdown.animatedCovers > 0L,
            confirmDelaySeconds = confirmDelaySeconds,
            onClear = { clearCategory(StorageCategory.ANIMATED_COVERS) },
            rowTag = StorageResourcesTags.row(StorageCategory.ANIMATED_COVERS),
            dialogTag = StorageResourcesTags.dialog(StorageCategory.ANIMATED_COVERS),
            confirmTag = StorageResourcesTags.clear(StorageCategory.ANIMATED_COVERS),
        )
        LinkRow(
            tr(R.string.rm_vocals_stems),
            modifier = Modifier.testTag(StorageResourcesTags.STEMS_ROW),
            value = if (breakdown.vocalsAndStems > 0L) storageBytesText(breakdown.vocalsAndStems) else tr(R.string.rm_empty),
            info = tr(R.string.rm_vocals_stems_info),
            enabled = resources != null,
        ) { showStemsSheet = true }
        ResourceClearRow(
            title = tr(R.string.rm_image_app_cache),
            value = sizeValue(breakdown.imageAndAppCache),
            info = tr(R.string.rm_image_app_cache_info),
            what = tr(R.string.rm_image_app_cache_clear_what),
            enabled = resources != null && breakdown.imageAndAppCache > 0L,
            confirmDelaySeconds = confirmDelaySeconds,
            onClear = { clearCategory(StorageCategory.IMAGE_AND_APP_CACHE) },
            rowTag = StorageResourcesTags.row(StorageCategory.IMAGE_AND_APP_CACHE),
            dialogTag = StorageResourcesTags.dialog(StorageCategory.IMAGE_AND_APP_CACHE),
            confirmTag = StorageResourcesTags.clear(StorageCategory.IMAGE_AND_APP_CACHE),
        )
    }

    if (showStemsSheet) {
        VocalsStemsSheet(
            stems = breakdown.stems,
            onDismiss = { showStemsSheet = false },
            confirmDelaySeconds = confirmDelaySeconds,
            onClearStem = { stem -> clearStem(stem) },
            onClearAll = { clearCategory(StorageCategory.VOCALS_AND_STEMS) },
        )
    }
}

@Composable
private fun VocalsStemsSheet(
    stems: StemBreakdown,
    onClearStem: (StemCategory) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
    confirmDelaySeconds: Int,
) {
    fun sizeValue(bytes: Long): String =
        if (bytes > 0L) tr(R.string.tap_to_clear, storageBytesText(bytes)) else tr(R.string.rm_empty)

    PrismSheet(onDismiss = onDismiss) { _ ->
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
                .testTag(StorageResourcesTags.STEMS_SHEET),
        ) {
            Text(
                tr(R.string.rm_vocals_stems),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Text(
                tr(R.string.rm_storage_used) + ": " + storageBytesText(stems.total),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(12.dp))
            SettingsGroup(null) {
                ResourceClearRow(
                    tr(R.string.rm_stem_sing_full),
                    value = sizeValue(stems.singFull),
                    info = tr(R.string.rm_stem_sing_full_info),
                    what = tr(R.string.rm_stem_sing_full_clear_what),
                    enabled = stems.singFull > 0L,
                    confirmDelaySeconds = confirmDelaySeconds,
                    onClear = { onClearStem(StemCategory.SING_FULL) },
                    rowTag = StorageResourcesTags.stemRow(StemCategory.SING_FULL),
                    dialogTag = StorageResourcesTags.stemDialog(StemCategory.SING_FULL),
                    confirmTag = StorageResourcesTags.stemClear(StemCategory.SING_FULL),
                )
                ResourceClearRow(
                    tr(R.string.rm_stem_sing_quick),
                    value = sizeValue(stems.singQuick),
                    info = tr(R.string.rm_stem_sing_quick_info),
                    what = tr(R.string.rm_stem_sing_quick_clear_what),
                    enabled = stems.singQuick > 0L,
                    confirmDelaySeconds = confirmDelaySeconds,
                    onClear = { onClearStem(StemCategory.SING_QUICK) },
                    rowTag = StorageResourcesTags.stemRow(StemCategory.SING_QUICK),
                    dialogTag = StorageResourcesTags.stemDialog(StemCategory.SING_QUICK),
                    confirmTag = StorageResourcesTags.stemClear(StemCategory.SING_QUICK),
                )
                ResourceClearRow(
                    tr(R.string.rm_stem_enhance_vocals),
                    value = sizeValue(stems.enhanceVocals),
                    info = tr(R.string.rm_stem_enhance_vocals_info),
                    what = tr(R.string.rm_stem_enhance_vocals_clear_what),
                    enabled = stems.enhanceVocals > 0L,
                    confirmDelaySeconds = confirmDelaySeconds,
                    onClear = { onClearStem(StemCategory.ENHANCE_VOCALS) },
                    rowTag = StorageResourcesTags.stemRow(StemCategory.ENHANCE_VOCALS),
                    dialogTag = StorageResourcesTags.stemDialog(StemCategory.ENHANCE_VOCALS),
                    confirmTag = StorageResourcesTags.stemClear(StemCategory.ENHANCE_VOCALS),
                )
                ResourceClearRow(
                    tr(R.string.rm_stem_enhance_generated),
                    value = sizeValue(stems.enhanceGenerated),
                    info = tr(R.string.rm_stem_enhance_generated_info),
                    what = tr(R.string.rm_stem_enhance_generated_clear_what),
                    enabled = stems.enhanceGenerated > 0L,
                    confirmDelaySeconds = confirmDelaySeconds,
                    onClear = { onClearStem(StemCategory.ENHANCE_GENERATED) },
                    rowTag = StorageResourcesTags.stemRow(StemCategory.ENHANCE_GENERATED),
                    dialogTag = StorageResourcesTags.stemDialog(StemCategory.ENHANCE_GENERATED),
                    confirmTag = StorageResourcesTags.stemClear(StemCategory.ENHANCE_GENERATED),
                )
                ResourceClearRow(
                    tr(R.string.rm_stem_enhance_external),
                    value = sizeValue(stems.enhanceExternal),
                    info = tr(R.string.rm_stem_enhance_external_info),
                    what = tr(R.string.rm_stem_enhance_external_clear_what),
                    enabled = stems.enhanceExternal > 0L,
                    confirmDelaySeconds = confirmDelaySeconds,
                    onClear = { onClearStem(StemCategory.ENHANCE_EXTERNAL) },
                    rowTag = StorageResourcesTags.stemRow(StemCategory.ENHANCE_EXTERNAL),
                    dialogTag = StorageResourcesTags.stemDialog(StemCategory.ENHANCE_EXTERNAL),
                    confirmTag = StorageResourcesTags.stemClear(StemCategory.ENHANCE_EXTERNAL),
                )
                ResourceClearRow(
                    tr(R.string.rm_vocals_stems_clear_all),
                    value = sizeValue(stems.total),
                    info = tr(R.string.rm_vocals_stems_info),
                    what = tr(R.string.rm_vocals_stems_clear_what),
                    enabled = stems.total > 0L,
                    confirmDelaySeconds = confirmDelaySeconds,
                    onClear = onClearAll,
                    rowTag = StorageResourcesTags.CLEAR_ALL,
                    dialogTag = StorageResourcesTags.CLEAR_ALL_DIALOG,
                    confirmTag = StorageResourcesTags.CLEAR_ALL_CONFIRM,
                )
            }
        }
    }
}
