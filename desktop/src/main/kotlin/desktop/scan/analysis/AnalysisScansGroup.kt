package desktop.scan.analysis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.db.TagReview
import com.prism.music.data.meta.Genres
import com.prism.music.data.model.songCount
import com.prism.music.tr
import com.prism.music.ui.screens.settings.LinkRow
import com.prism.music.ui.screens.settings.SwitchRow
import com.prism.music.ui.theme.PrismIcons
import desktop.ui.settings.Group
import desktop.ui.settings.PageContext
import desktop.ui.settings.StateLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Settings → Scans → Sound analysis (the phone's `ScansPage.kt` `ScansSoundAnalysis` + `SongsWalkRow(ANALYSE)`), drawn
 * inside the Scans page's frame. The desktop's own wording is used where the phone's says "on the phone"; the charging
 * switch is omitted (there is no battery rule for the desktop's background job; `analysis_charging` is C), and the Sleep
 * scores row says honestly that the scores screen isn't on the deskop yet (no dead link). The tagger model is real when
 * a controller/model is provided (YAMNet on the bundled ONNX Runtime); without [LocalAnalysis] the group shows an honest
 * state line and disables the controls that need it.
 */
@Composable
fun AnalysisScansGroup(ctx: PageContext) {
    val s = ctx.s
    val an = s.behavior.analysis
    val dAn = ctx.d.behavior.analysis
    val ctrl = LocalAnalysis.current
    val scope = rememberCoroutineScope()
    val model = ctrl?.tagger
    val fallback = remember { MutableStateFlow<TaggerModelState>(TaggerModelState.Missing) }
    val taggerState by (model?.state ?: fallback).collectAsState()
    var taggerError by remember { mutableStateOf<String?>(null) }

    fun settingsChanged() { ctrl?.onSettingsChanged?.invoke() }
    LaunchedEffect(ctrl) { ctrl?.store?.load() }

    Group(tr(R.string.analysis_group), info = tr(R.string.d_override_analysis_group_info)) {
        SwitchRow(
            tr(R.string.analysis_background), an.background,
            info = tr(R.string.d_override_analysis_background_info),
            changed = an.background != dAn.background,
        ) {
            ctx.prefs.setAnalysisBackground(it)
            settingsChanged()
        }
        // analysis_charging: no desktop equivalent (the daily job runs while Prism is open/tray; no battery gate).
        val downloading = taggerState as? TaggerModelState.Downloading
        val modelReady = model?.ready() == true
        SwitchRow(
            tr(R.string.analysis_tagger),
            an.tagger && modelReady,
            value = downloading?.let { tr(R.string.tv_percent, (it.fraction * 100).toInt()) },
            info = tr(R.string.d_override_analysis_tagger_info, YamnetAnalysisTagger.SIZE_TEXT),
            changed = an.tagger != dAn.tagger,
            enabled = ctrl != null,
        ) { on ->
            taggerError = null
            ctx.prefs.setAnalysisTagger(on)
            settingsChanged()
            if (on) scope.launch {
                val ok = ctrl?.tagger?.download() == true
                if (!ok) {
                    ctx.prefs.setAnalysisTagger(false)
                    taggerError = tr(R.string.download_failed)
                }
            } else {
                ctrl?.store?.closeTagger()
                ctrl?.tagger?.delete()
            }
        }
        (taggerError ?: (taggerState as? TaggerModelState.Failed)?.let { tr(R.string.download_failed) })?.let { StateLine(it) }
        SwitchRow(
            tr(R.string.analysis_vocals_count), an.vocalsCount,
            info = tr(R.string.analysis_vocals_count_info),
            changed = an.vocalsCount != dAn.vocalsCount,
        ) {
            ctx.prefs.setSleepVocalsCount(it)
            settingsChanged()
        }
        if (ctrl == null) {
            StateLine(tr(R.string.d_analysis_unavailable))
        } else {
            AnalysisNow(ctrl)
        }
    }
}

@Composable
private fun AnalysisNow(ctrl: AnalysisController) {
    val scope = rememberCoroutineScope()
    val running by ctrl.service.running.collectAsState()
    val progress by ctrl.service.progress.collectAsState()
    val couldnt by ctrl.service.couldnt.collectAsState()
    val count by ctrl.service.analysedCount.collectAsState()
    val reviewCount by ctrl.service.reviewCount.collectAsState()
    val changes by ctrl.store.changes.collectAsState()
    var open by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    var left by remember { mutableStateOf<Map<AnalysisScope, Int>>(emptyMap()) }
    var kept by remember { mutableIntStateOf(0) }
    var older by remember { mutableStateOf<List<String>>(emptyList()) }
    var countedAt by remember { mutableIntStateOf(0) }
    val failedNames by produceState(emptyMap<String, String>(), couldnt) {
        val ids = couldnt.orEmpty().map { it.second }.distinct()
        value = if (ids.isEmpty()) emptyMap() else withContext(Dispatchers.IO) {
            ids.associateWith { id -> runCatching { ctrl.titleOf(id) }.getOrDefault(id) }
        }
    }

    fun walkText(): String? = when {
        progress != null -> tr(if (running) R.string.analysing_n_of_n else R.string.analysis_stopped_at, progress!!.first, progress!!.second)
        couldnt != null -> tr(R.string.analysis_couldnt_some, songCount(couldnt!!.size))
        else -> null
    }

    fun start(pairs: List<Pair<String, String>>) {
        ctrl.service.start(pairs, ctrl.service.network(cellular = false))
    }

    LinkRow(
        tr(R.string.analysis_now),
        value = walkText(),
        info = listOfNotNull(tr(R.string.analysis_now_info), tr(R.string.analysis_count, count)).joinToString("\n"),
        action = true,
    ) {
        when {
            running -> ctrl.service.stop()
            progress != null -> scope.launch { ctrl.service.resume() }
            else -> open = true
        }
    }
    StateLine(tr(R.string.analysis_count, count))
    LinkRow(
        tr(R.string.sleep_scores),
        value = tr(R.string.d_analysis_no_sleep_screen),
        info = tr(R.string.sleep_scores_info),
        enabled = false,
    ) {}
    LinkRow(
        tr(R.string.analysis_review_tags),
        value = if (reviewCount > 0) reviewCount.toString() else null,
        info = if (reviewCount == 0) tr(R.string.analysis_review_none) else null,
        action = true,
    ) { reviewing = true }

    if (open) {
        LaunchedEffect(open, countedAt) {
            ctrl.store.load()
            val counts = LinkedHashMap<AnalysisScope, Int>()
            val all = LinkedHashSet<String>()
            for (set in AnalysisScope.entries) {
                val ids = runCatching { set.ids(ctrl.scopes) }.getOrDefault(emptyList())
                all += ids
                counts[set] = ctrl.service.pending(ids).size
            }
            left = counts
            kept = ctrl.service.kept(all.toList())
            older = ctrl.store.oldIds()
        }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(tr(R.string.analysis_now)) },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (!ctrl.service.network(false)) Text(
                        tr(R.string.d_analysis_offline_note),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    couldnt?.takeIf { it.isNotEmpty() }?.let { missed ->
                        Text(
                            tr(R.string.analysis_couldnt_some, songCount(missed.size)),
                            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                        )
                        missed.forEach { (form, id) ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    failedNames[id] ?: id, style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = { open = false; start(listOf(form to id)) }) { Text(tr(R.string.try_again)) }
                                TextButton(onClick = { ctrl.service.skipFailed(form, id); countedAt++ }) { Text(tr(R.string.analysis_dont)) }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    if (older.isNotEmpty()) LinkRow(
                        tr(R.string.analysis_older), value = songCount(older.size), action = true,
                    ) {
                        open = false
                        scope.launch { start(ctrl.service.pending(older)) }
                    }
                    AnalysisScope.entries.forEach { set ->
                        val n = left[set]
                        LinkRow(
                            tr(set.titleRes),
                            value = n?.let { songCount(it) },
                            enabled = n != 0,
                            action = true,
                        ) {
                            open = false
                            scope.launch { start(ctrl.service.pending(runCatching { set.ids(ctrl.scopes) }.getOrDefault(emptyList()))) }
                        }
                    }
                    if (kept > 0) Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            tr(R.string.analysis_not_done, songCount(kept)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { ctrl.service.scanAgain(); countedAt++ }) { Text(tr(R.string.analysis_again)) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text(tr(R.string.cancel)) } },
        )
    }

    if (reviewing) {
        val rows by produceState(emptyList<TagReview>(), changes, reviewing) {
            value = withContext(Dispatchers.IO) { runCatching { ctrl.store.review(200) }.getOrDefault(emptyList()) }
        }
        AlertDialog(
            onDismissRequest = { reviewing = false },
            title = { Text(tr(R.string.analysis_review_tags)) },
            text = {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (rows.isEmpty()) Text(
                        tr(R.string.analysis_review_none),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    rows.forEach { r ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "${analysisTagLabel(r.tag)} · ${(r.confidence * 100).roundToInt()}%",
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                val name = listOfNotNull(r.title, r.artistName).joinToString(" · ")
                                Text(
                                    name.ifBlank { r.songId }, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { scope.launch { ctrl.store.setTagStatus(r.songId, r.tag, TagStatus.ACCEPTED) } }) {
                                Icon(PrismIcons.Check, tr(R.string.analysis_accept))
                            }
                            IconButton(onClick = { scope.launch { ctrl.store.setTagStatus(r.songId, r.tag, TagStatus.REJECTED) } }) {
                                Icon(PrismIcons.Close, tr(R.string.analysis_reject))
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { reviewing = false }) { Text(tr(R.string.done)) } },
        )
    }
}

/** A machine tag as the listener reads it (the phone's `tagLabel`). */
private fun analysisTagLabel(key: String): String {
    if (key == TagVocabulary.INSTRUMENTAL) return tr(R.string.tag_instrumental)
    if (key == TagVocabulary.ACOUSTIC) return tr(R.string.tag_acoustic)
    val d = TagVocabulary.def(key) ?: return key.substringAfter(':')
    return when {
        d.label != null -> tr(d.label)
        d.category == TagCategory.GENRE -> Genres.shown(d.english)
        else -> d.english
    }
}
