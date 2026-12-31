package desktop.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.SmartField
import com.prism.music.data.SmartMatch
import com.prism.music.data.SmartResult
import com.prism.music.data.SmartRule
import com.prism.music.data.SmartRules
import com.prism.music.data.SmartSort
import com.prism.music.data.TagStore
import com.prism.music.data.db.SongTraitsEntity
import com.prism.music.data.model.Song
import com.prism.music.playback.MusicKey
import com.prism.music.tr
import com.prism.music.trp
import desktop.library.OwnLibrary
import desktop.ui.components.FilterPill
import desktop.ui.components.PlaylistNameDialog
import desktop.ui.components.PrimaryActionButton
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.ScreenLoadingState
import desktop.ui.components.SecondaryActionButton
import desktop.ui.components.PlayActionsMenu
import desktop.ui.components.PlayPinAction
import desktop.ui.components.SelectScope
import desktop.ui.components.SelectionBar
import desktop.ui.components.SelectionPlan
import desktop.ui.components.SelectionRemover
import desktop.ui.components.ShareCollectionType
import desktop.ui.components.ShareDialog
import desktop.ui.components.ShareTarget
import desktop.ui.components.SongActions
import desktop.ui.components.SongLinks
import desktop.ui.components.SongMenuExtra
import desktop.ui.components.SongSelection
import desktop.ui.components.TrackRow
import desktop.ui.components.collectionShareTarget
import desktop.ui.offline.DownloadKind
import desktop.ui.screens.CollectionControlsBar
import desktop.ui.screens.CollectionPrefs
import desktop.ui.screens.CollectionControlsState
import desktop.ui.screens.CollectionGenreChips
import desktop.ui.screens.CollectionSort
import desktop.ui.screens.CollectionSortMenuContent
import desktop.ui.screens.CollectionTrackRow
import desktop.ui.screens.DownloadKindChips
import desktop.ui.screens.OwnSections
import desktop.ui.screens.RearrangeBlock
import desktop.ui.screens.RearrangeTopBar
import desktop.ui.screens.RearrangeUndoBar
import desktop.ui.screens.collectionGenreCounts
import desktop.ui.screens.collectionSortKeyForPlaylist
import desktop.ui.screens.collectionSortKeyForTag
import desktop.ui.screens.moveSongTo
import desktop.ui.screens.movedSong
import desktop.ui.screens.rearrangeBlock
import desktop.ui.screens.rememberCollectionPrefs
import desktop.ui.screens.rememberDedupOutdated
import desktop.ui.screens.visibleCollectionSongs
import com.prism.music.data.dedup.DedupScope
import desktop.scan.dedup.LocalDedup
import desktop.ui.shared.LocalSettingsRepository
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import com.prism.music.ui.theme.PrismIcons as PhoneIcons

/** All 24 Camelot keys with readable names ("8A · A minor"). */
private val CAMELOT_KEYS: List<Pair<String, String>> = (0 until 12)
    .flatMap { t -> listOf(true, false).map { MusicKey(t, it) } }
    .sortedWith(compareBy({ it.camelotNumber }, { !it.minor }))
    .map { it.camelot to it.name }

fun smartFieldLabel(f: SmartField): String = when (f) {
    SmartField.BPM -> tr(R.string.rule_bpm)
    SmartField.KEY -> tr(R.string.key)
    SmartField.GOES_WITH -> tr(R.string.rule_goes_with)
    SmartField.ENERGY -> tr(R.string.rule_energy)
    SmartField.LOUDNESS -> tr(R.string.rule_loudness)
    SmartField.LIKED -> tr(R.string.liked)
    SmartField.DOWNLOADED -> tr(R.string.downloaded)
    SmartField.ON_PHONE -> tr(R.string.rule_on_phone)
    SmartField.TAG -> tr(R.string.rule_tag)
    SmartField.GENRE -> tr(R.string.genre)
    SmartField.ARTIST -> tr(R.string.artist)
    SmartField.ALBUM -> tr(R.string.album)
    SmartField.PLAYS -> tr(R.string.rule_times_played)
    SmartField.LAST_PLAYED -> tr(R.string.rule_last_played)
    SmartField.ADDED -> tr(R.string.rule_added)
    SmartField.NEVER_PLAYED -> tr(R.string.rule_never_played)
}

fun smartSortLabel(s: SmartSort): String = when (s) {
    SmartSort.MOST_PLAYED -> tr(R.string.sort_most_played)
    SmartSort.RECENTLY_ADDED -> tr(R.string.recently_added)
    SmartSort.RECENTLY_PLAYED -> tr(R.string.recently_played)
    SmartSort.LEAST_RECENTLY_PLAYED -> tr(R.string.sort_not_played_lately)
    SmartSort.BPM -> tr(R.string.rule_bpm)
    SmartSort.ENERGY -> tr(R.string.rule_energy)
    SmartSort.TITLE -> tr(R.string.title)
    SmartSort.RANDOM -> tr(R.string.sort_random)
}

fun defaultSmartRule(f: SmartField): SmartRule = when (f) {
    SmartField.BPM -> SmartRule(f, min = 100.0, max = 130.0)
    SmartField.ENERGY -> SmartRule(f, min = 0.6)
    SmartField.LOUDNESS -> SmartRule(f, min = -10.0)
    SmartField.KEY, SmartField.GOES_WITH -> SmartRule(f, text = "8A")
    SmartField.PLAYS -> SmartRule(f, min = 5.0)
    SmartField.LAST_PLAYED, SmartField.ADDED -> SmartRule(f, min = 30.0)
    else -> SmartRule(f)
}

/**
 * Smart playlist editor dialog (B11): starters (including tempo/key/energy lists), rule cards,
 * match all/any, sort, limit, and live count preview from [OwnLibrary].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SmartEditorDialog(
    own: OwnLibrary,
    listId: String?,
    currentSongId: String?,
    onSaved: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val scope = rememberCoroutineScope()
    val existing = remember(listId) { listId?.let { own.playlists.list(it) } }
    var name by remember(listId) { mutableStateOf(existing?.title.orEmpty()) }
    var rules by remember(listId) { mutableStateOf(existing?.smart ?: SmartRules()) }
    var starterTick by remember { mutableIntStateOf(0) }
    var unmeasuredHint by remember { mutableStateOf(false) }

    val playingTraits by produceState<SongTraitsEntity?>(null, currentSongId, own) {
        value = currentSongId?.let { runCatching { own.traits(it) }.getOrNull() }
    }
    val preview by produceState<SmartResult?>(null, rules, own) {
        value = null
        if (rules.rules.isEmpty()) return@produceState
        delay(150)
        value = runCatching { own.run(rules) }.getOrNull()
    }
    val allTags by remember(own) { own.tags }.collectAsState(emptyList())

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_smart_editor"),
        title = {
            Text(
                text = if (existing == null) tr(R.string.new_smart_playlist) else tr(R.string.edit_rules),
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(150) },
                    label = { Text(tr(R.string.name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("smart_name_input"),
                )

                if (existing == null) {
                    Text(tr(R.string.start_from), style = MaterialTheme.typography.labelLarge, color = colors.material.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterPill(
                            label = tr(R.string.smart_fast_and_liked),
                            active = false,
                            onClick = {
                                name = tr(R.string.smart_fast_and_liked)
                                rules = SmartRules(
                                    listOf(SmartRule(SmartField.BPM, min = 120.0), SmartRule(SmartField.LIKED)),
                                    SmartMatch.ALL,
                                    SmartSort.MOST_PLAYED,
                                    50,
                                )
                                unmeasuredHint = false
                                starterTick++
                            },
                            tag = "smart_starter_fast_liked",
                        )
                        FilterPill(
                            label = tr(R.string.smart_not_played_in_a_while),
                            active = false,
                            onClick = {
                                name = tr(R.string.smart_not_played_in_a_while)
                                rules = SmartRules(
                                    listOf(SmartRule(SmartField.LAST_PLAYED, not = true, min = 90.0), SmartRule(SmartField.PLAYS, min = 3.0)),
                                    SmartMatch.ALL,
                                    SmartSort.MOST_PLAYED,
                                    50,
                                )
                                unmeasuredHint = false
                                starterTick++
                            },
                            tag = "smart_starter_not_played",
                        )
                        FilterPill(
                            label = tr(R.string.smart_goes_with_what_s_playing),
                            active = false,
                            onClick = {
                                val camelot = playingTraits?.camelot
                                if (camelot == null) {
                                    unmeasuredHint = true
                                } else {
                                    val r = listOfNotNull(
                                        SmartRule(SmartField.GOES_WITH, text = camelot),
                                        playingTraits?.bpm?.let { SmartRule(SmartField.BPM, min = (it - 8).roundToInt().toDouble(), max = (it + 8).roundToInt().toDouble()) },
                                    )
                                    name = tr(R.string.smart_goes_with_what_s_playing)
                                    rules = SmartRules(r, SmartMatch.ALL, SmartSort.MOST_PLAYED, 50)
                                    unmeasuredHint = false
                                    starterTick++
                                }
                            },
                            tag = "smart_starter_goes_with",
                        )
                    }
                    if (unmeasuredHint) {
                        Text(
                            text = tr(R.string.the_song_playing_isn_t_measured_yet),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.material.error,
                            modifier = Modifier.testTag("smart_unmeasured_playing_hint"),
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterPill(
                        label = tr(R.string.match_all_rules),
                        active = rules.match == SmartMatch.ALL,
                        onClick = { rules = rules.copy(match = SmartMatch.ALL) },
                        tag = "smart_match_all",
                    )
                    FilterPill(
                        label = tr(R.string.match_any_rule),
                        active = rules.match == SmartMatch.ANY,
                        onClick = { rules = rules.copy(match = SmartMatch.ANY) },
                        tag = "smart_match_any",
                    )
                }

                rules.rules.forEachIndexed { idx, rule ->
                    key(starterTick, rules.rules.size, idx, rule.field) {
                        SmartRuleCard(
                            rule = rule,
                            index = idx,
                            tags = allTags.map { it.tag },
                            onChange = { updated ->
                                rules = rules.copy(rules = rules.rules.toMutableList().also { it[idx] = updated })
                            },
                            onRemove = {
                                rules = rules.copy(rules = rules.rules.toMutableList().also { it.removeAt(idx) })
                            },
                        )
                    }
                }

                AddSmartRuleButton { field ->
                    rules = rules.copy(rules = rules.rules + defaultSmartRule(field))
                }

                // Sort selector
                var sortMenu by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr(R.string.sort_by), style = MaterialTheme.typography.labelLarge)
                    Box {
                        FilterPill(
                            label = smartSortLabel(rules.sort),
                            active = true,
                            onClick = { sortMenu = true },
                            tag = "smart_sort_button",
                        )
                        DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                            SmartSort.entries.forEach { s ->
                                DropdownMenuItem(
                                    text = { Text(smartSortLabel(s)) },
                                    onClick = { rules = rules.copy(sort = s); sortMenu = false },
                                )
                            }
                        }
                    }
                }

                // Limit selector
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr(R.string.up_to), style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(25, 50, 100, null).forEach { n ->
                            FilterPill(
                                label = n?.toString() ?: tr(R.string.all),
                                active = rules.limit == n,
                                onClick = { rules = rules.copy(limit = n) },
                                tag = "smart_limit_${n ?: "all"}",
                            )
                        }
                    }
                }

                val summary = when {
                    rules.rules.isEmpty() -> tr(R.string.add_a_rule_to_begin)
                    preview == null -> ""
                    else -> tr(R.string.finds_n, trp(R.plurals.n_songs, preview!!.songs.size))
                }
                if (summary.isNotEmpty()) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.material.onSurfaceVariant,
                        modifier = Modifier.testTag("smart_finds_count"),
                    )
                }
                val unmeasured = preview?.unmeasured ?: 0
                if (unmeasured > 0) {
                    Text(
                        text = tr(R.string.d_smart_unmeasured_note, unmeasured),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.material.onSurfaceVariant,
                        modifier = Modifier.testTag("smart_unmeasured_note"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val title = name.trim().ifBlank { tr(R.string.smart_playlist) }
                    scope.launch {
                        val id = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            if (existing != null) {
                                own.setSmart(existing.id, title, rules)
                                existing.id
                            } else {
                                own.createSmart(title, rules)
                            }
                        }
                        onSaved(id)
                    }
                },
                enabled = rules.rules.isNotEmpty(),
                modifier = Modifier.testTag("smart_save"),
            ) { Text(tr(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr(R.string.cancel)) }
        },
    )
}

@Composable
private fun AddSmartRuleButton(onAdd: (SmartField) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        SecondaryActionButton(
            label = tr(R.string.add_a_rule),
            icon = PrismIcons.Plus,
            onClick = { open = true },
            tag = "smart_add_rule",
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val groups = listOf(
                tr(R.string.sound) to SmartField.entries.filter { it.sound },
                tr(R.string.library) to listOf(SmartField.LIKED, SmartField.TAG, SmartField.GENRE, SmartField.ARTIST, SmartField.ALBUM, SmartField.DOWNLOADED, SmartField.ON_PHONE),
                tr(R.string.your_listening) to listOf(SmartField.PLAYS, SmartField.LAST_PLAYED, SmartField.ADDED, SmartField.NEVER_PLAYED),
            )
            groups.forEachIndexed { gi, (groupLabel, fields) ->
                if (gi > 0) HorizontalDivider()
                Text(
                    text = groupLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = PrismDesktopTheme.colors.material.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
                fields.forEach { f ->
                    DropdownMenuItem(
                        text = { Text(smartFieldLabel(f)) },
                        onClick = { onAdd(f); open = false },
                        modifier = Modifier.testTag("smart_field_${f.name}"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartRuleCard(
    rule: SmartRule,
    index: Int,
    tags: List<String>,
    onChange: (SmartRule) -> Unit,
    onRemove: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes

    Surface(
        shape = shapes.rounded(12.dp),
        color = colors.tileSurface,
        modifier = Modifier.fillMaxWidth().testTag("smart_rule_$index"),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(smartFieldLabel(rule.field), style = MaterialTheme.typography.titleSmall, color = colors.material.onSurface)
                IconButton(onClick = onRemove, modifier = Modifier.size(28.dp).testTag("smart_rule_remove_$index")) {
                    Icon(PrismIcons.Close, contentDescription = tr(R.string.remove), modifier = Modifier.size(16.dp))
                }
            }

            @Composable
            fun isOrNot() {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterPill(label = tr(R.string.rule_is), active = !rule.not, onClick = { onChange(rule.copy(not = false)) }, tag = "smart_rule_is_$index")
                    FilterPill(label = tr(R.string.rule_isn_t), active = rule.not, onClick = { onChange(rule.copy(not = true)) }, tag = "smart_rule_not_$index")
                }
            }

            when (rule.field) {
                SmartField.BPM -> RangeInputs(rule, tr(R.string.rule_from), tr(R.string.rule_to), index, onChange)
                SmartField.LOUDNESS -> RangeInputs(rule, tr(R.string.rule_from), tr(R.string.rule_to), index, onChange)
                SmartField.ENERGY -> RangeInputs(rule, tr(R.string.rule_from), tr(R.string.rule_to), index, onChange, scale = 100.0)
                SmartField.PLAYS -> RangeInputs(rule, tr(R.string.rule_at_least), tr(R.string.rule_at_most), index, onChange, whole = true)
                SmartField.KEY, SmartField.GOES_WITH -> {
                    if (rule.field == SmartField.KEY) isOrNot()
                    var open by remember { mutableStateOf(false) }
                    val currentLabel = CAMELOT_KEYS.firstOrNull { it.first == rule.text }?.let { "${it.first} · ${it.second}" } ?: rule.text.orEmpty()
                    Box {
                        FilterPill(label = currentLabel, active = true, onClick = { open = true }, tag = "smart_key_pick_$index")
                        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            CAMELOT_KEYS.forEach { (code, keyName) ->
                                DropdownMenuItem(
                                    text = { Text("$code · $keyName") },
                                    onClick = { onChange(rule.copy(text = code)); open = false },
                                )
                            }
                        }
                    }
                }
                SmartField.TAG -> {
                    isOrNot()
                    if (tags.isEmpty()) {
                        Text(tr(R.string.tags_are_your_own_labels), style = MaterialTheme.typography.bodySmall, color = colors.material.onSurfaceVariant)
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            tags.forEach { t ->
                                FilterPill(
                                    label = t,
                                    active = rule.text.equals(t, ignoreCase = true),
                                    onClick = { onChange(rule.copy(text = t)) },
                                    tag = "smart_tag_chip_$t",
                                )
                            }
                        }
                    }
                }
                SmartField.GENRE, SmartField.ARTIST, SmartField.ALBUM -> {
                    isOrNot()
                    var text by remember(index, rule.field) { mutableStateOf(rule.text.orEmpty()) }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { v -> text = v.take(100); onChange(rule.copy(text = text)) },
                        singleLine = true,
                        placeholder = { Text(if (rule.field == SmartField.GENRE) tr(R.string.genre_example) else smartFieldLabel(rule.field)) },
                        modifier = Modifier.fillMaxWidth().testTag("smart_rule_text_$index"),
                    )
                }
                SmartField.LIKED, SmartField.DOWNLOADED, SmartField.ON_PHONE, SmartField.NEVER_PLAYED -> isOrNot()
                SmartField.LAST_PLAYED, SmartField.ADDED -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterPill(label = tr(R.string.rule_within), active = !rule.not, onClick = { onChange(rule.copy(not = false)) }, tag = "smart_rule_within_$index")
                        FilterPill(label = tr(R.string.rule_not_within), active = rule.not, onClick = { onChange(rule.copy(not = true)) }, tag = "smart_rule_not_within_$index")
                    }
                    var days by remember(index, rule.field) { mutableStateOf(rule.min?.roundToInt()?.toString().orEmpty()) }
                    OutlinedTextField(
                        value = days,
                        onValueChange = { v ->
                            val clean = v.filter { it.isDigit() }.take(4)
                            days = clean
                            onChange(rule.copy(min = clean.toDoubleOrNull()))
                        },
                        singleLine = true,
                        label = { Text(tr(R.string.d_smart_days)) },
                        modifier = Modifier.fillMaxWidth().testTag("smart_rule_days_$index"),
                    )
                }
            }
        }
    }
}

@Composable
private fun RangeInputs(
    rule: SmartRule,
    minLabel: String,
    maxLabel: String,
    index: Int,
    onChange: (SmartRule) -> Unit,
    scale: Double = 1.0,
    whole: Boolean = false,
) {
    fun fmt(v: Double?): String = v?.let {
        val scaled = it * scale
        if (whole || scaled == scaled.roundToInt().toDouble()) scaled.roundToInt().toString() else scaled.toString()
    }.orEmpty()

    var minText by remember(index, rule.field) { mutableStateOf(fmt(rule.min)) }
    var maxText by remember(index, rule.field) { mutableStateOf(fmt(rule.max)) }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = minText,
            onValueChange = { v ->
                minText = v.take(8)
                onChange(rule.copy(min = minText.toDoubleOrNull()?.div(scale)))
            },
            singleLine = true,
            label = { Text(minLabel) },
            modifier = Modifier.weight(1f).testTag("smart_rule_min_$index"),
        )
        OutlinedTextField(
            value = maxText,
            onValueChange = { v ->
                maxText = v.take(8)
                onChange(rule.copy(max = maxText.toDoubleOrNull()?.div(scale)))
            },
            singleLine = true,
            label = { Text(maxLabel) },
            modifier = Modifier.weight(1f).testTag("smart_rule_max_$index"),
        )
    }
}

/** Smart playlist viewer page: runs the stored rules on the desktop DB, allows editing rules or deleting. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SmartPlaylistScreen(
    listId: String,
    initialTitle: String,
    own: OwnLibrary,
    currentSongId: String?,
    songActions: SongActions,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    onNavigate: (Route) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    listening: desktop.data.ListeningData = desktop.data.ListeningData.None,
    prefs: CollectionPrefs? = null,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
    onPlayNextSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueueSongs: ((List<Song>) -> Unit)? = null,
    onAddToPlaylistSongs: ((List<Song>) -> Unit)? = null,
    onAddTagSongs: ((List<Song>) -> Unit)? = null,
    onCopyAsPrism: ((String, List<Song>) -> Unit)? = null,
    onSetHomeLayout: ((List<com.prism.music.data.prefs.HomeSectionConfig>) -> Unit)? = null,
    onToggleLibraryPin: (() -> Unit)? = null,
    libraryPinned: Boolean = false,
    onHideFromLibrary: (() -> Unit)? = null,
    onMoveToFolder: (() -> Unit)? = null,
    onToggleExclusion: (() -> Unit)? = null,
    excluded: Boolean = false,
    onRename: ((currentTitle: String) -> Unit)? = null,
) {
    val tap = onPlayTapped ?: onPlaySongs
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val settings = PrismDesktopTheme.settings
    val settingsRepo = LocalSettingsRepository.current
    val scope = rememberCoroutineScope()
    val offline = desktop.offline.LocalOffline.current
    val dedupController = LocalDedup.current
    val lists by own.lists.collectAsState()
    val list = lists.firstOrNull { it.id == listId }

    var editing by remember(listId) { mutableStateOf(false) }
    var renaming by remember(listId) { mutableStateOf(false) }
    var confirmDelete by remember(listId) { mutableStateOf(false) }
    var result by remember(listId) { mutableStateOf<SmartResult?>(null) }

    LaunchedEffect(listId, list?.smart, list?.updatedAt) {
        result = runCatching { own.open(listId) }.getOrNull()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_smart_playlist"),
    ) {
        if (list == null) {
            ScreenEmptyState(
                title = tr(R.string.nothing_found),
                tag = "smart_playlist_missing",
                modifier = Modifier.weight(1f),
            )
            return@Column
        }

        // One made in Prism (here, or on a paired phone) has no rules: its songs are the ones it holds now.
        val plain = list.smart == null
        val rawSongs = if (plain) list.songs else result?.songs ?: list.songs
        var reordered by remember(listId) { mutableStateOf<List<Song>?>(null) }
        LaunchedEffect(rawSongs) { if (reordered != null && reordered != rawSongs) reordered = null }
        val songs = reordered ?: rawSongs
        val unmeasured = result?.unmeasured ?: 0
        val pageTitle = list.title.ifBlank { initialTitle }
        val keptNow = com.prism.music.download.PlaylistDownloads.keepKey(listId) in settings.behavior.keptPlaylists
        LaunchedEffect(listId, songs, keptNow) { offline?.kept?.fromPage(listId, songs) }

        val resolvedPrefs = rememberCollectionPrefs(prefs)
        val controls = remember(listId, resolvedPrefs) {
            CollectionControlsState(
                sortKey = collectionSortKeyForPlaylist(listId),
                prefs = resolvedPrefs,
                initialShowGenres = settings.behavior.playlistGenres,
                initialSongsOnly = settings.behavior.playlistSongsOnly,
                initialShowAlbums = settings.view.downloadsAlbums,
            )
        }
        LaunchedEffect(settings.behavior.playlistGenres) {
            if (controls.showGenres != settings.behavior.playlistGenres) {
                controls.showGenres = settings.behavior.playlistGenres
                if (!controls.showGenres) {
                    controls.genreFilter = null
                    if (controls.groupByGenre) controls.toggleGroupByGenre()
                }
            }
        }
        LaunchedEffect(settings.behavior.playlistSongsOnly) {
            if (controls.songsOnly != settings.behavior.playlistSongsOnly) controls.songsOnly = settings.behavior.playlistSongsOnly
        }
        LaunchedEffect(settings.view.downloadsAlbums) {
            if (controls.showAlbums != settings.view.downloadsAlbums) controls.showAlbums = settings.view.downloadsAlbums
        }
        fun setShowGenres(on: Boolean) {
            controls.showGenres = on
            if (!on) {
                controls.genreFilter = null
                if (controls.groupByGenre) controls.toggleGroupByGenre()
            }
            settingsRepo?.setPlaylistGenres(on)
        }
        fun setSongsOnly(on: Boolean) {
            controls.songsOnly = on
            settingsRepo?.setPlaylistSongsOnly(on)
        }
        fun setShowAlbums(on: Boolean) {
            controls.showAlbums = on
            settingsRepo?.setDownloadsAlbums(on)
        }
        val genresOn = songs.size > 1 && controls.showGenres
        LaunchedEffect(songs, genresOn) {
            if (!genresOn) {
                controls.genreFilter = null
                return@LaunchedEffect
            }
            var found = emptyMap<String, String>()
            listening.genres(songs) { batch ->
                found = found + batch
                controls.genres = found
            }
        }
        val explicit = settings.behavior.explicitContent
        val kindChips = remember(songs, videoSaved) { desktop.ui.offline.DownloadKind.worthShowing(songs, videoSaved) }
        LaunchedEffect(kindChips) {
            if (!kindChips && controls.downloadKind != desktop.ui.offline.DownloadKind.ALL) {
                controls.downloadKind = desktop.ui.offline.DownloadKind.ALL
            }
        }
        val shownSongs = remember(songs, controls.query, controls.sort, controls.genreFilter, controls.songsOnly, controls.downloadKind, controls.genres, explicit, spellings) {
            visibleCollectionSongs(songs, controls, explicit, videoSaved, spellings)
        }
        val genreCounts = remember(songs, controls.genres, controls.songsOnly) {
            collectionGenreCounts(songs, controls.songsOnly, controls::genresOf)
        }
        val sortable = songs.size > 1
        val showGenres = controls.showGenres
        val grouped = controls.groupByGenre && showGenres
        val dedupScope = DedupScope.PLAYLISTS
        var expandedDedup by remember(listId) { mutableStateOf(emptySet<String>()) }
        val dedup = rememberDedupList(shownSongs, dedupScope, expanded = expandedDedup)
        val dedupOutdated = rememberDedupOutdated(dedupController)
        var dedupSheet by remember { mutableStateOf(false) }
        val playable = remember(shownSongs, dedup) { dedup.queue(shownSongs.filter { !it.unavailable }) }
        val hasDedupOverride = settings.behavior.dedup.overrides.split(',').any { it.startsWith("${dedupScope.setting}:") }

        val selection = remember(listId) { SongSelection() }
        val selectScope = remember(listId) { SelectScope() }
        val selectionRemover: SelectionRemover? =
            if (plain) {
                SelectionRemover(pageTitle, asks = false) { picked ->
                    scope.launch {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            own.playlists.removeAll(listId, picked.mapTo(HashSet()) { it.id })
                        }
                        reordered = null
                    }
                }
            } else null
        LaunchedEffect(listId, controls.query, controls.sort, controls.genreFilter, controls.groupByGenre, controls.songsOnly, controls.downloadKind) {
            selection.clear()
        }

        var rearranging by remember(listId) { mutableStateOf(false) }
        var rearrangeUndo by remember(listId) { mutableStateOf<Pair<String, () -> Unit>?>(null) }
        LaunchedEffect(rearrangeUndo) {
            if (rearrangeUndo != null) {
                delay(8_000)
                rearrangeUndo = null
            }
        }
        LaunchedEffect(controls.songsOnly) { if (controls.songsOnly && rearranging) rearranging = false }
        val rearrangeBase = plain && songs.size > 1 && !controls.songsOnly
        fun reorderTo(order: List<Song>): Boolean {
            val before = reordered ?: rawSongs
            val moved = movedSong(before, order) ?: return false
            val ok = runCatching { own.playlists.reorder(listId, order) }.isSuccess
            if (!ok) {
                songActions.onMessage(tr(R.string.try_again_in_a_moment))
                return false
            }
            reordered = order
            return true
        }
        fun moveSong(songId: String, to: Int) {
            val current = reordered ?: rawSongs
            val from = current.indexOfFirst { it.id == songId }
            if (from < 0) return
            val after = moveSongTo(current, songId, to) ?: return
            if (!reorderTo(after)) return
            rearrangeUndo = tr(R.string.moved, current[from].title) to {
                moveSongTo(reordered ?: rawSongs, songId, from)?.let { reorderTo(it) }
            }
        }
        fun startRearranging() {
            if (rearrangeBlock(plain, list.smart != null, songs, controls.songsOnly, false, false) == RearrangeBlock.NONE) {
                controls.resetForRearrange()
                selection.clear()
                rearranging = true
            }
        }

        val art = list.item().thumbnail
        val shareTarget = collectionShareTarget(
            ShareCollectionType.PRISM, listId, pageTitle,
            art = art, songs = songs,
        )
        var sharing by remember { mutableStateOf(false) }
        var selectionShareTarget by remember { mutableStateOf<ShareTarget?>(null) }
        var menuOpen by remember { mutableStateOf(false) }
        var sortMenuOpen by remember { mutableStateOf(false) }
        val downloadsMap: Map<String, desktop.offline.DownloadInfo> by (
            offline?.downloads?.downloads?.collectAsState()
                ?: remember { mutableStateOf(emptyMap<String, desktop.offline.DownloadInfo>()) }
            )
        val skips by (offline?.downloads?.skips?.collectAsState() ?: remember { mutableStateOf(emptySet<String>()) })
        val downloadable = remember(songs) { songs.filter { !it.unavailable } }
        val allDownloaded = remember(downloadable, downloadsMap, skips) {
            downloadable.isNotEmpty() && com.prism.music.download.PlaylistDownloads.allDownloaded(downloadable, skips, emptyMap()) {
                downloadsMap[it]?.state == desktop.offline.DownloadState.DONE
            }
        }
        val rowSongs = if (grouped) shownSongs else dedup.lines.map { it.song }
        val selectableSongs = rowSongs
        androidx.compose.runtime.SideEffect {
            selectScope.songs = selectableSongs
            selectScope.remover = if (rearranging) null else selectionRemover
        }
        val selectIndexById = remember(selectableSongs) {
            buildMap { selectableSongs.forEachIndexed { i, s -> if (s.id !in this) put(s.id, i) } }
        }
        val genreSections = remember(shownSongs, controls.genres, grouped) {
            if (!grouped) emptyList()
            else shownSongs
                .flatMap { s -> controls.genresOf(s.id).ifEmpty { listOf(tr(R.string.sorting)) }.map { it to s } }
                .groupBy({ it.first }, { it.second }).toList().sortedByDescending { it.second.size }
        }

        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    text = pageTitle,
                    style = MaterialTheme.typography.displaySmall,
                    color = colors.material.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (plain) list.item().subtitle else tr(R.string.smart_playlist) + " · " + trp(R.plurals.n_songs, songs.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.material.onSurfaceVariant,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (playable.isNotEmpty()) {
                    PrimaryActionButton(
                        label = tr(R.string.widget_play),
                        icon = PrismIcons.Play,
                        onClick = { onPlaySongs(playable, 0) },
                        tag = "smart_play",
                        outlined = settings.shapes.playOutlined,
                    )
                    SecondaryActionButton(
                        label = tr(R.string.shuffle),
                        icon = PrismIcons.Shuffle,
                        onClick = { onShuffleSongs?.invoke(playable) ?: onPlaySongs(playable.shuffled(), 0) },
                        tag = "smart_shuffle",
                    )
                }
                desktop.ui.offline.DownloadListButton(downloadable, listId, "smart_download")
                desktop.ui.offline.PlaylistKeepButton(listId, "smart_keep")
                SecondaryActionButton(
                    label = tr(R.string.share),
                    icon = PhoneIcons.named("Share"),
                    onClick = { sharing = true },
                    tag = "smart_share",
                )
                if (!plain) SecondaryActionButton(
                    label = tr(R.string.edit_rules),
                    icon = PrismIcons.Plus,
                    onClick = { editing = true },
                    tag = "smart_edit_rules",
                )
                if (!plain) SecondaryActionButton(
                    label = tr(R.string.delete),
                    icon = PrismIcons.Close,
                    onClick = { confirmDelete = true },
                    tag = "smart_delete",
                )
                Box {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(PrismDesktopTheme.shapes.pill)
                            .border(1.dp, colors.chipBorder, PrismDesktopTheme.shapes.pill)
                            .background(colors.tileSurface)
                            .clickable { menuOpen = true }
                            .testTag("smart_menu"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(PrismIcons.MoreVert, tr(R.string.d_playlist_options), Modifier.size(18.dp), tint = colors.material.onSurface)
                    }
                    val pin = OwnSections.pinFor(false, listId, pageTitle, art)
                    PlayActionsMenu(
                        expanded = menuOpen,
                        onDismiss = { menuOpen = false },
                        onPlay = if (playable.isNotEmpty()) ({ onPlaySongs(playable, 0) }) else null,
                        onShuffle = if (playable.isNotEmpty()) ({ onShuffleSongs?.invoke(playable) ?: onPlaySongs(playable.shuffled(), 0) }) else null,
                        onPlayNext = onPlayNextSongs?.let { f -> { f(playable) } },
                        onAddToQueue = onAddToQueueSongs?.let { f -> { f(playable) } },
                        onAddToPlaylist = onAddToPlaylistSongs?.let { f -> { f(playable) } },
                        onCopyAsPrism = onCopyAsPrism?.let { f -> { f(pageTitle, songs) } },
                        pinToHome = onSetHomeLayout?.let { set ->
                            PlayPinAction(settings.home.layout, pin, set, canTile = OwnSections.canTile(pin.key))
                        },
                        onDownload = if (offline != null && downloadable.isNotEmpty()) {
                            {
                                if (allDownloaded) offline.downloads.removeMany(downloadable.map { it.id })
                                else offline.downloads.downloadAll(downloadable)
                            }
                        } else null,
                        allDownloaded = allDownloaded,
                        onToggleKeepDownloaded = if (offline != null) {
                            { offline.keepPlaylist(listId, !keptNow) }
                        } else null,
                        keptDownloaded = keptNow,
                        share = shareTarget,
                        onShareDialog = { sharing = true },
                        onRearrange = if (rearrangeBase) ({ startRearranging() }) else null,
                        onEditRules = if (!plain) ({ editing = true }) else null,
                        onEditDetails = if (plain) ({ if (onRename != null) onRename(pageTitle) else { renaming = true } }) else null,
                        onDelete = if (!plain) ({ confirmDelete = true }) else null,
                        onExclusions = onToggleExclusion,
                        excluded = excluded,
                        onToggleLibraryPin = onToggleLibraryPin,
                        libraryPinned = libraryPinned,
                        onHideFromLibrary = onHideFromLibrary,
                        onMoveToFolder = onMoveToFolder,
                        onDedupManager = dedupController?.let { { dedupSheet = true } },
                    )
                }
            }
        }

        if (unmeasured > 0) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = tr(R.string.d_smart_unmeasured_note, unmeasured),
                style = MaterialTheme.typography.bodySmall,
                color = colors.material.onSurfaceVariant,
                modifier = Modifier.testTag("smart_playlist_unmeasured"),
            )
        }

        if (selection.selecting) {
            SelectionBar(
                selection = selection,
                modifier = Modifier.padding(top = 6.dp),
                likedIds = songActions.likedIds,
                downloaded = { s -> downloadsMap[s.id]?.state == desktop.offline.DownloadState.DONE },
                onPlayNext = onPlayNextSongs,
                onAddToQueue = onAddToQueueSongs,
                onAddToPlaylist = onAddToPlaylistSongs,
                onAddTag = onAddTagSongs,
                onSetLiked = if (songActions.enabled) {
                    { list2, like -> list2.forEach { s -> if ((s.id in songActions.likedIds) != like) songActions.onToggleLike(s) } }
                } else null,
                onDownload = if (offline != null) {
                    { list2, get -> if (get) offline.downloads.downloadAll(list2) else offline.downloads.removeMany(list2.map { it.id }) }
                } else null,
                onShare = { list2 ->
                    selectionShareTarget = shareTarget.copy(
                        title = pageTitle,
                        subtitle = trp(R.plurals.n_songs, list2.size, list2.size),
                        url = null, songs = list2, playlistId = null, privacy = null,
                    )
                },
                onCopy = { list2 -> SongLinks.toClipboard(SelectionPlan.copyText(list2, settings.shareYoutubeLinks)) },
                youtubeLinks = settings.shareYoutubeLinks,
            )
        }

        Spacer(Modifier.height(spacing.md))

        if (!plain && result == null && songs.isEmpty()) {
            ScreenLoadingState(label = tr(R.string.d_library_loading), tag = "smart_loading", modifier = Modifier.weight(1f))
        } else if (songs.isEmpty()) {
            ScreenEmptyState(
                title = tr(R.string.nothing_found),
                tag = "smart_empty",
                modifier = Modifier.weight(1f),
            )
        } else {
            if (!rearranging) {
                CollectionControlsBar(
                    query = controls.query,
                    onQueryChange = { controls.query = it },
                    searchHint = tr(R.string.search_in, pageTitle),
                    showSearch = true,
                    showSearchField = true,
                    showSortButton = true,
                    sortActive = controls.sort != CollectionSort.DEFAULT || controls.groupByGenre || controls.songsOnly,
                    sortMenuExpanded = sortMenuOpen,
                    onOpenSort = { sortMenuOpen = true },
                    onDismissSort = { sortMenuOpen = false },
                    sortMenu = {
                        CollectionSortMenuContent(
                            sortable = sortable,
                            isDownloads = false,
                            showGenres = showGenres,
                            currentSort = controls.sort,
                            onPickSort = controls::pickSort,
                            groupByGenre = controls.groupByGenre,
                            onToggleGroupByGenre = { controls.toggleGroupByGenre() },
                            onToggleShowGenres = { setShowGenres(!controls.showGenres) },
                            canFilterSongsOnly = true,
                            songsOnly = controls.songsOnly,
                            onToggleSongsOnly = { setSongsOnly(!controls.songsOnly) },
                            showAlbums = controls.showAlbums,
                            onToggleShowAlbums = { setShowAlbums(!controls.showAlbums) },
                            dedupEnabled = dedup.enabled,
                            hasDedupOverride = hasDedupOverride,
                            onToggleDedup = { dedupController?.setOverride(dedupScope, !dedup.enabled) },
                            onInheritDedup = { dedupController?.setOverride(dedupScope, null) },
                            onClose = { sortMenuOpen = false },
                        )
                    },
                )
                if (kindChips) DownloadKindChips(controls.downloadKind, { controls.downloadKind = it })
                CollectionGenreChips(
                    counts = genreCounts,
                    picked = controls.genreFilter,
                    tagPrefix = "smart",
                    onPick = { controls.genreFilter = it },
                )
                if (dedup.enabled && dedupOutdated) DedupOutdatedLine(enabled = true, modifier = Modifier.padding(vertical = 2.dp))
            }
            if (rearrangeUndo != null) {
                RearrangeUndoBar(
                    message = rearrangeUndo!!.first,
                    onUndo = { rearrangeUndo?.second?.invoke(); rearrangeUndo = null },
                    onDismiss = { rearrangeUndo = null },
                    modifier = Modifier.padding(bottom = 4.dp),
                )
            }
            // Only the rows on screen: a phone's playlist can hold thousands.
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("smart_songs"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (rearranging) {
                    item(key = "rearrange_bar") {
                        RearrangeTopBar(onDone = { rearranging = false; rearrangeUndo = null; selection.clear() })
                    }
                    itemsIndexed(songs, key = { i, s -> "r:${s.id}:$i" }) { idx, song ->
                        CollectionTrackRow(
                            index = idx,
                            song = song,
                            showIndex = true,
                            showCover = true,
                            listSize = songs.size,
                            onClick = {
                                val playIdx = playable.indexOfFirst { it.id == song.id }
                                if (playIdx >= 0) tap(playable, playIdx)
                            },
                            onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { onNavigate(Route.Artist(it, ref.name)) } },
                            songActions = songActions,
                            selection = selection,
                            selectIndex = selectIndexById[song.id] ?: idx,
                            selectableSongs = selectableSongs,
                            selectScope = selectScope,
                            reordering = true,
                            canMoveUp = idx > 0,
                            canMoveDown = idx < songs.lastIndex,
                            onMoveUp = { moveSong(song.id, idx - 1) },
                            onMoveDown = { moveSong(song.id, idx + 1) },
                            extraActions = buildList {
                                val current = reordered ?: rawSongs
                                val at = current.indexOfFirst { it.id == song.id }
                                if (at > 0) add(SongMenuExtra(tr(R.string.move_to_top), { moveSong(song.id, 0) }, tag = "song_menu_move_top"))
                                if (at in 0 until current.lastIndex) add(SongMenuExtra(tr(R.string.move_to_bottom), { moveSong(song.id, current.lastIndex) }, tag = "song_menu_move_bottom"))
                            },
                            modifier = Modifier.testTag("smart_song_${song.id}"),
                        )
                    }
                } else if (shownSongs.isEmpty()) {
                    item {
                        ScreenEmptyState(
                            title = if (controls.query.isNotBlank()) tr(R.string.no_matches) else tr(R.string.nothing_found),
                            tag = "smart_no_matches",
                            modifier = Modifier.fillMaxWidth().height(180.dp),
                        )
                    }
                } else if (grouped) {
                    genreSections.forEach { (g, sectionSongs) ->
                        item(key = "h:$g") {
                            Text(
                                text = com.prism.music.data.meta.Genres.shown(g),
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.material.primary,
                                modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
                            )
                        }
                        itemsIndexed(sectionSongs, key = { i, s -> "g:$g:${s.id}:$i" }) { gi, song ->
                            val playIdx = playable.indexOfFirst { it.id == song.id }
                            CollectionTrackRow(
                                index = gi,
                                song = song,
                                showIndex = true,
                                showCover = true,
                                listSize = sectionSongs.size,
                                onClick = { if (playIdx >= 0) tap(playable, playIdx) },
                                onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { onNavigate(Route.Artist(it, ref.name)) } },
                                songActions = songActions,
                                selection = selection,
                                selectIndex = selectIndexById[song.id] ?: gi,
                                selectableSongs = selectableSongs,
                                selectScope = selectScope,
                                modifier = Modifier.testTag("smart_song_${song.id}"),
                            )
                        }
                    }
                } else {
                    itemsIndexed(dedup.lines, key = { i, line -> "${line.song.id}:$i" }) { idx, line ->
                        val song = line.song
                        val remove = if (plain) SongMenuExtra(
                            label = tr(R.string.remove_from_this_playlist),
                            onClick = {
                                scope.launch {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        own.playlists.remove(listId, song.id)
                                    }
                                    reordered = null
                                }
                            },
                            tag = "song_menu_remove_playlist_extra",
                        ) else null
                        val extra = buildList {
                            if (line.isGroup && line.groupId != null) add(
                                SongMenuExtra(
                                    label = line.groupActionLabel(expandedDedup) ?: tr(R.string.dedup_off),
                                    onClick = { expandedDedup = toggleDedupGroup(expandedDedup, line.groupId) },
                                    tag = "dedup_group_action_${song.id}",
                                ),
                            )
                            if (remove != null) add(remove)
                        }
                        val badge = line.badgeText()
                        val badgeTag = when {
                            line.representative && line.groupId != null -> "dedup_expand_${line.groupId}"
                            line.alternative -> "dedup_alternative_${song.id}"
                            else -> ""
                        }
                        val badgeClick: (() -> Unit)? = if (line.isGroup && line.groupId != null) {
                            { expandedDedup = toggleDedupGroup(expandedDedup, line.groupId) }
                        } else null
                        CollectionTrackRow(
                            index = idx,
                            song = song,
                            showIndex = true,
                            showCover = true,
                            listSize = dedup.lines.size,
                            onClick = {
                                val list2 = if (line.alternative) shownSongs.filter { !it.unavailable } else playable
                                val playIdx = list2.indexOfFirst { it.id == song.id }
                                if (playIdx >= 0) tap(list2, playIdx)
                            },
                            onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { onNavigate(Route.Artist(it, ref.name)) } },
                            songActions = songActions,
                            extraActions = extra,
                            showAlbum = controls.showAlbums && !line.alternative && !line.representative,
                            representative = line.representative,
                            badgeText = badge,
                            onBadgeClick = badgeClick,
                            badgeTag = badgeTag,
                            selection = selection,
                            selectIndex = selectIndexById[song.id] ?: idx,
                            selectableSongs = selectableSongs,
                            selectScope = selectScope,
                            modifier = Modifier.testTag("smart_song_${song.id}"),
                        )
                    }
                }
                item { Spacer(Modifier.height(spacing.lg)) }
            }
        }
    }

    if (editing) {
        SmartEditorDialog(
            own = own,
            listId = listId,
            currentSongId = currentSongId,
            onSaved = { editing = false },
            onDismiss = { editing = false },
        )
    }

    if (renaming && list != null) {
        PlaylistNameDialog(
            title = tr(R.string.rename),
            confirmLabel = tr(R.string.save),
            initialName = list.title,
            onConfirm = { newTitle ->
                renaming = false
                scope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        own.playlists.rename(listId, newTitle, list.description)
                    }
                }
            },
            onDismiss = { renaming = false },
        )
    }

    if (confirmDelete && list != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(tr(R.string.delete_playlist)) },
            text = { Text(tr(R.string.d_playlist_delete_confirm, list.title)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        scope.launch {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { own.delete(listId) }
                            onBack()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.material.error,
                        contentColor = colors.material.onError,
                    ),
                    modifier = Modifier.testTag("smart_delete_confirm"),
                ) { Text(tr(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(tr(R.string.cancel)) }
            },
        )
    }
}

/** Tag picker dialog invoked from SongMenu: create new tags and toggle existing tags on [songs]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagPickerDialog(
    own: OwnLibrary,
    songs: List<Song>,
    title: String?,
    onDismiss: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val scope = rememberCoroutineScope()
    val taggable = remember(songs) { songs.filter(TagStore::taggable).distinctBy { it.id } }
    val ids = remember(taggable) { taggable.map { it.id } }
    val allTags by remember(own) { own.tags }.collectAsState(emptyList())
    var tick by remember { mutableIntStateOf(0) }
    val holds by produceState(emptyMap<String, Int>(), ids, tick, allTags) {
        value = if (ids.isEmpty()) emptyMap() else own.holds(ids)
    }
    var typed by remember { mutableStateOf("") }

    fun addTyped() {
        val cleaned = TagStore.clean(typed) ?: return
        typed = ""
        scope.launch {
            own.tag(cleaned, taggable)
            tick++
        }
    }

    fun toggle(tag: String) {
        scope.launch {
            if ((holds[tag] ?: 0) >= ids.size) own.untag(tag, ids) else own.tag(tag, taggable)
            tick++
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_tag_picker"),
        title = { Text(tr(R.string.tags), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!title.isNullOrBlank()) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.material.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it.take(TagStore.MAX_LENGTH) },
                        placeholder = { Text(tr(R.string.new_tag)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("tag_new_input"),
                    )
                    Button(
                        onClick = ::addTyped,
                        enabled = TagStore.clean(typed) != null && taggable.isNotEmpty(),
                        modifier = Modifier.testTag("tag_add_confirm"),
                    ) { Text(tr(R.string.add)) }
                }
                if (allTags.isEmpty()) {
                    Text(
                        text = tr(R.string.tags_are_your_own_labels),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.material.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        allTags.forEach { summary ->
                            val has = holds[summary.tag] ?: 0
                            val active = ids.isNotEmpty() && has >= ids.size
                            FilterPill(
                                label = summary.tag,
                                active = active,
                                onClick = { toggle(summary.tag) },
                                tag = "tag_chip_${summary.tag}",
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(tr(R.string.close)) }
        },
    )
}

/** Tag detail page: lists songs with [tag], lets you play, shuffle, rename, or delete the tag. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagScreen(
    tag: String,
    own: OwnLibrary,
    songActions: SongActions,
    onPlaySongs: (List<Song>, Int) -> Unit,
    onPlayTapped: ((List<Song>, Int) -> Unit)? = null,
    onShuffleSongs: ((List<Song>) -> Unit)? = null,
    onNavigate: (Route) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** The tag has another name now: the page's place in the history takes it too. */
    onRenamed: (String) -> Unit = {},
    listening: desktop.data.ListeningData = desktop.data.ListeningData.None,
    prefs: CollectionPrefs? = null,
    videoSaved: (Song) -> Boolean = { false },
    spellings: Map<String, String> = emptyMap(),
    onPlayNextSongs: ((List<Song>) -> Unit)? = null,
    onAddToQueueSongs: ((List<Song>) -> Unit)? = null,
    onAddToPlaylistSongs: ((List<Song>) -> Unit)? = null,
    onAddTagSongs: ((List<Song>) -> Unit)? = null,
    onCopyAsPrism: ((String, List<Song>) -> Unit)? = null,
) {
    val tap = onPlayTapped ?: onPlaySongs
    val colors = PrismDesktopTheme.colors
    val spacing = PrismDesktopTheme.spacing
    val settings = PrismDesktopTheme.settings
    val settingsRepo = LocalSettingsRepository.current
    val scope = rememberCoroutineScope()
    val offline = desktop.offline.LocalOffline.current
    val dedupController = LocalDedup.current

    var currentTag by remember(tag) { mutableStateOf(tag) }
    // Null until they are read: nothing is said about an empty tag before then.
    val loaded by remember(own, currentTag) { own.tagSongs(currentTag) }.collectAsState(null as List<Song>?)
    val songs = loaded.orEmpty()
    val pageTitle = currentTag
    var renaming by remember(tag) { mutableStateOf(false) }
    var confirmDelete by remember(tag) { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var selectionShareTarget by remember { mutableStateOf<ShareTarget?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var dedupSheet by remember { mutableStateOf(false) }

    val resolvedPrefs = rememberCollectionPrefs(prefs)
    val controls = remember(currentTag, resolvedPrefs) {
        CollectionControlsState(
            sortKey = collectionSortKeyForTag(currentTag),
            prefs = resolvedPrefs,
            initialShowGenres = settings.behavior.playlistGenres,
            initialSongsOnly = settings.behavior.playlistSongsOnly,
            initialShowAlbums = settings.view.downloadsAlbums,
        )
    }
    LaunchedEffect(settings.behavior.playlistGenres) {
        if (controls.showGenres != settings.behavior.playlistGenres) {
            controls.showGenres = settings.behavior.playlistGenres
            if (!controls.showGenres) {
                controls.genreFilter = null
                if (controls.groupByGenre) controls.toggleGroupByGenre()
            }
        }
    }
    LaunchedEffect(settings.behavior.playlistSongsOnly) {
        if (controls.songsOnly != settings.behavior.playlistSongsOnly) controls.songsOnly = settings.behavior.playlistSongsOnly
    }
    fun setShowGenres(on: Boolean) {
        controls.showGenres = on
        if (!on) {
            controls.genreFilter = null
            if (controls.groupByGenre) controls.toggleGroupByGenre()
        }
        settingsRepo?.setPlaylistGenres(on)
    }
    fun setSongsOnly(on: Boolean) {
        controls.songsOnly = on
        settingsRepo?.setPlaylistSongsOnly(on)
    }
    fun setShowAlbums(on: Boolean) {
        controls.showAlbums = on
        settingsRepo?.setDownloadsAlbums(on)
    }
    val genresOn = songs.size > 1 && controls.showGenres
    LaunchedEffect(songs, genresOn) {
        if (!genresOn) {
            controls.genreFilter = null
            return@LaunchedEffect
        }
        var found = emptyMap<String, String>()
        listening.genres(songs) { batch ->
            found = found + batch
            controls.genres = found
        }
    }
    val explicit = settings.behavior.explicitContent
    val kindChips = remember(songs, videoSaved) { desktop.ui.offline.DownloadKind.worthShowing(songs, videoSaved) }
    LaunchedEffect(kindChips) {
        if (!kindChips && controls.downloadKind != desktop.ui.offline.DownloadKind.ALL) {
            controls.downloadKind = desktop.ui.offline.DownloadKind.ALL
        }
    }
    val shownSongs = remember(songs, controls.query, controls.sort, controls.genreFilter, controls.songsOnly, controls.downloadKind, controls.genres, explicit, spellings) {
        visibleCollectionSongs(songs, controls, explicit, videoSaved, spellings)
    }
    val genreCounts = remember(songs, controls.genres, controls.songsOnly) {
        collectionGenreCounts(songs, controls.songsOnly, controls::genresOf)
    }
    val sortable = songs.size > 1
    val showGenres = controls.showGenres
    val grouped = controls.groupByGenre && showGenres
    val dedupScope = DedupScope.PLAYLISTS
    var expandedDedup by remember(currentTag) { mutableStateOf(emptySet<String>()) }
    val dedup = rememberDedupList(shownSongs, dedupScope, expanded = expandedDedup)
    val dedupOutdated = rememberDedupOutdated(dedupController)
    val playable = remember(shownSongs, dedup) { dedup.queue(shownSongs.filter { !it.unavailable }) }
    val hasDedupOverride = settings.behavior.dedup.overrides.split(',').any { it.startsWith("${dedupScope.setting}:") }

    val selection = remember(currentTag) { SongSelection() }
    val selectScope = remember(currentTag) { SelectScope() }
    val selectionRemover = remember(currentTag) {
        SelectionRemover(currentTag, asks = false, label = tr(R.string.remove_this_tag)) { picked ->
            scope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    own.untag(currentTag, picked.map { it.id })
                }
            }
        }
    }
    LaunchedEffect(currentTag, controls.query, controls.sort, controls.genreFilter, controls.groupByGenre, controls.songsOnly, controls.downloadKind) {
        selection.clear()
    }

    val shareTarget = collectionShareTarget(
        ShareCollectionType.TAG, currentTag, pageTitle,
        art = songs.firstOrNull()?.thumbnail, songs = songs,
    )
    val downloadsMap: Map<String, desktop.offline.DownloadInfo> by (
        offline?.downloads?.downloads?.collectAsState()
            ?: remember { mutableStateOf(emptyMap<String, desktop.offline.DownloadInfo>()) }
        )
    val skips by (offline?.downloads?.skips?.collectAsState() ?: remember { mutableStateOf(emptySet<String>()) })
    val downloadable = remember(songs) { songs.filter { !it.unavailable } }
    val allDownloaded = remember(downloadable, downloadsMap, skips) {
        downloadable.isNotEmpty() && com.prism.music.download.PlaylistDownloads.allDownloaded(downloadable, skips, emptyMap()) {
            downloadsMap[it]?.state == desktop.offline.DownloadState.DONE
        }
    }
    val rowSongs = if (grouped) shownSongs else dedup.lines.map { it.song }
    val selectableSongs = rowSongs
    androidx.compose.runtime.SideEffect {
        selectScope.songs = selectableSongs
        selectScope.remover = selectionRemover
    }
    val selectIndexById = remember(selectableSongs) {
        buildMap { selectableSongs.forEachIndexed { i, s -> if (s.id !in this) put(s.id, i) } }
    }
    val genreSections = remember(shownSongs, controls.genres, grouped) {
        if (!grouped) emptyList()
        else shownSongs
            .flatMap { s -> controls.genresOf(s.id).ifEmpty { listOf(tr(R.string.sorting)) }.map { it to s } }
            .groupBy({ it.first }, { it.second }).toList().sortedByDescending { it.second.size }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = spacing.xl, vertical = spacing.md)
            .testTag("screen_tag"),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    text = pageTitle,
                    style = MaterialTheme.typography.displaySmall,
                    color = colors.material.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (loaded != null) trp(R.plurals.n_songs, songs.size) else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.material.onSurfaceVariant,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (playable.isNotEmpty()) {
                    PrimaryActionButton(
                        label = tr(R.string.widget_play),
                        icon = PrismIcons.Play,
                        onClick = { onPlaySongs(playable, 0) },
                        tag = "tag_play",
                        outlined = settings.shapes.playOutlined,
                    )
                    SecondaryActionButton(
                        label = tr(R.string.shuffle),
                        icon = PrismIcons.Shuffle,
                        onClick = { onShuffleSongs?.invoke(playable) ?: onPlaySongs(playable.shuffled(), 0) },
                        tag = "tag_shuffle",
                    )
                }
                desktop.ui.offline.DownloadListButton(downloadable, null, "tag_download")
                SecondaryActionButton(
                    label = tr(R.string.rename),
                    icon = PrismIcons.Plus,
                    onClick = { renaming = true },
                    tag = "tag_rename",
                )
                SecondaryActionButton(
                    label = tr(R.string.delete),
                    icon = PrismIcons.Close,
                    onClick = { confirmDelete = true },
                    tag = "tag_delete",
                )
                SecondaryActionButton(
                    label = tr(R.string.share),
                    icon = PhoneIcons.named("Share"),
                    onClick = { sharing = true },
                    tag = "tag_share",
                )
                Box {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(PrismDesktopTheme.shapes.pill)
                            .border(1.dp, colors.chipBorder, PrismDesktopTheme.shapes.pill)
                            .background(colors.tileSurface)
                            .clickable { menuOpen = true }
                            .testTag("tag_menu"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(PrismIcons.MoreVert, tr(R.string.d_playlist_options), Modifier.size(18.dp), tint = colors.material.onSurface)
                    }
                    PlayActionsMenu(
                        expanded = menuOpen,
                        onDismiss = { menuOpen = false },
                        onPlay = if (playable.isNotEmpty()) ({ onPlaySongs(playable, 0) }) else null,
                        onShuffle = if (playable.isNotEmpty()) ({ onShuffleSongs?.invoke(playable) ?: onPlaySongs(playable.shuffled(), 0) }) else null,
                        onPlayNext = onPlayNextSongs?.let { f -> { f(playable) } },
                        onAddToQueue = onAddToQueueSongs?.let { f -> { f(playable) } },
                        onAddToPlaylist = onAddToPlaylistSongs?.let { f -> { f(playable) } },
                        onCopyAsPrism = onCopyAsPrism?.let { f -> { f(pageTitle, songs) } },
                        onDownload = if (offline != null && downloadable.isNotEmpty()) {
                            {
                                if (allDownloaded) offline.downloads.removeMany(downloadable.map { it.id })
                                else offline.downloads.downloadAll(downloadable)
                            }
                        } else null,
                        allDownloaded = allDownloaded,
                        share = shareTarget,
                        onShareDialog = { sharing = true },
                        onRenameTag = { renaming = true },
                        onDeleteTag = { confirmDelete = true },
                        onDedupManager = dedupController?.let { { dedupSheet = true } },
                    )
                }
            }
        }

        if (selection.selecting) {
            SelectionBar(
                selection = selection,
                modifier = Modifier.padding(top = 6.dp),
                likedIds = songActions.likedIds,
                downloaded = { s -> downloadsMap[s.id]?.state == desktop.offline.DownloadState.DONE },
                onPlayNext = onPlayNextSongs,
                onAddToQueue = onAddToQueueSongs,
                onAddToPlaylist = onAddToPlaylistSongs,
                onAddTag = onAddTagSongs,
                onSetLiked = if (songActions.enabled) {
                    { list2, like -> list2.forEach { s -> if ((s.id in songActions.likedIds) != like) songActions.onToggleLike(s) } }
                } else null,
                onDownload = if (offline != null) {
                    { list2, get -> if (get) offline.downloads.downloadAll(list2) else offline.downloads.removeMany(list2.map { it.id }) }
                } else null,
                onShare = { list2 ->
                    selectionShareTarget = shareTarget.copy(
                        title = pageTitle,
                        subtitle = trp(R.plurals.n_songs, list2.size, list2.size),
                        url = null, songs = list2, playlistId = null, privacy = null,
                    )
                },
                onCopy = { list2 -> SongLinks.toClipboard(SelectionPlan.copyText(list2, settings.shareYoutubeLinks)) },
                youtubeLinks = settings.shareYoutubeLinks,
            )
        }

        Spacer(Modifier.height(spacing.md))
        if (loaded == null) {
            Spacer(Modifier.weight(1f))
        } else if (songs.isEmpty()) {
            ScreenEmptyState(
                title = tr(R.string.nothing_found),
                tag = "tag_empty",
                modifier = Modifier.weight(1f),
            )
        } else {
            CollectionControlsBar(
                query = controls.query,
                onQueryChange = { controls.query = it },
                searchHint = tr(R.string.search_in, pageTitle),
                showSearch = true,
                showSearchField = true,
                showSortButton = true,
                sortActive = controls.sort != CollectionSort.DEFAULT || controls.groupByGenre || controls.songsOnly,
                sortMenuExpanded = sortMenuOpen,
                onOpenSort = { sortMenuOpen = true },
                onDismissSort = { sortMenuOpen = false },
                sortMenu = {
                    CollectionSortMenuContent(
                        sortable = sortable,
                        isDownloads = false,
                        showGenres = showGenres,
                        currentSort = controls.sort,
                        onPickSort = controls::pickSort,
                        groupByGenre = controls.groupByGenre,
                        onToggleGroupByGenre = { controls.toggleGroupByGenre() },
                        onToggleShowGenres = { setShowGenres(!controls.showGenres) },
                        canFilterSongsOnly = true,
                        songsOnly = controls.songsOnly,
                        onToggleSongsOnly = { setSongsOnly(!controls.songsOnly) },
                        showAlbums = controls.showAlbums,
                        onToggleShowAlbums = { setShowAlbums(!controls.showAlbums) },
                        dedupEnabled = dedup.enabled,
                        hasDedupOverride = hasDedupOverride,
                        onToggleDedup = { dedupController?.setOverride(dedupScope, !dedup.enabled) },
                        onInheritDedup = { dedupController?.setOverride(dedupScope, null) },
                        onClose = { sortMenuOpen = false },
                    )
                },
            )
            if (kindChips) DownloadKindChips(controls.downloadKind, { controls.downloadKind = it })
            CollectionGenreChips(
                counts = genreCounts,
                picked = controls.genreFilter,
                tagPrefix = "tag",
                onPick = { controls.genreFilter = it },
            )
            if (dedup.enabled && dedupOutdated) DedupOutdatedLine(enabled = true, modifier = Modifier.padding(vertical = 2.dp))
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("tag_songs"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (shownSongs.isEmpty()) {
                    item {
                        ScreenEmptyState(
                            title = if (controls.query.isNotBlank()) tr(R.string.no_matches) else tr(R.string.nothing_found),
                            tag = "tag_no_matches",
                            modifier = Modifier.fillMaxWidth().height(180.dp),
                        )
                    }
                } else if (grouped) {
                    genreSections.forEach { (g, sectionSongs) ->
                        item(key = "h:$g") {
                            Text(
                                text = com.prism.music.data.meta.Genres.shown(g),
                                style = MaterialTheme.typography.titleMedium,
                                color = colors.material.primary,
                                modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
                            )
                        }
                        itemsIndexed(sectionSongs, key = { i, s -> "g:$g:${s.id}:$i" }) { gi, song ->
                            val playIdx = playable.indexOfFirst { it.id == song.id }
                            CollectionTrackRow(
                                index = gi,
                                song = song,
                                showIndex = true,
                                showCover = true,
                                listSize = sectionSongs.size,
                                onClick = { if (playIdx >= 0) tap(playable, playIdx) },
                                onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { onNavigate(Route.Artist(it, ref.name)) } },
                                songActions = songActions,
                                selection = selection,
                                selectIndex = selectIndexById[song.id] ?: gi,
                                selectableSongs = selectableSongs,
                                selectScope = selectScope,
                                modifier = Modifier.testTag("tag_song_${song.id}"),
                            )
                        }
                    }
                } else {
                    itemsIndexed(dedup.lines, key = { i, line -> "${line.song.id}:$i" }) { idx, line ->
                        val song = line.song
                        val extra = buildList {
                            if (line.isGroup && line.groupId != null) add(
                                SongMenuExtra(
                                    label = line.groupActionLabel(expandedDedup) ?: tr(R.string.dedup_off),
                                    onClick = { expandedDedup = toggleDedupGroup(expandedDedup, line.groupId) },
                                    tag = "dedup_group_action_${song.id}",
                                ),
                            )
                            add(SongMenuExtra(
                                label = tr(R.string.remove_this_tag),
                                onClick = {
                                    scope.launch {
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            own.untag(currentTag, listOf(song.id))
                                        }
                                    }
                                },
                                tag = "song_menu_remove_tag",
                            ))
                        }
                        val badge = line.badgeText()
                        val badgeTag = when {
                            line.representative && line.groupId != null -> "dedup_expand_${line.groupId}"
                            line.alternative -> "dedup_alternative_${song.id}"
                            else -> ""
                        }
                        val badgeClick: (() -> Unit)? = if (line.isGroup && line.groupId != null) {
                            { expandedDedup = toggleDedupGroup(expandedDedup, line.groupId) }
                        } else null
                        CollectionTrackRow(
                            index = idx,
                            song = song,
                            showIndex = true,
                            showCover = true,
                            listSize = dedup.lines.size,
                            onClick = {
                                val list2 = if (line.alternative) shownSongs.filter { !it.unavailable } else playable
                                val playIdx = list2.indexOfFirst { it.id == song.id }
                                if (playIdx >= 0) tap(list2, playIdx)
                            },
                            onArtistClick = { ref -> ref.id?.takeIf { it.isNotBlank() }?.let { onNavigate(Route.Artist(it, ref.name)) } },
                            songActions = songActions,
                            extraActions = extra,
                            showAlbum = controls.showAlbums && !line.alternative && !line.representative,
                            representative = line.representative,
                            badgeText = badge,
                            onBadgeClick = badgeClick,
                            badgeTag = badgeTag,
                            selection = selection,
                            selectIndex = selectIndexById[song.id] ?: idx,
                            selectableSongs = selectableSongs,
                            selectScope = selectScope,
                            modifier = Modifier.testTag("tag_song_${song.id}"),
                        )
                    }
                }
                item { Spacer(Modifier.height(spacing.lg)) }
            }
        }
    }

    if (renaming) {
        PlaylistNameDialog(
            title = tr(R.string.rename),
            confirmLabel = tr(R.string.save),
            initialName = currentTag,
            onConfirm = { newName ->
                renaming = false
                scope.launch {
                    val renamed = own.renameTag(currentTag, newName)
                    if (renamed != null) {
                        currentTag = renamed
                        onRenamed(renamed)
                    }
                }
            },
            onDismiss = { renaming = false },
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(tr(R.string.delete)) },
            text = { Text(tr(R.string.d_tag_delete_confirm, currentTag)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        scope.launch {
                            own.deleteTag(currentTag)
                            onBack()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.material.error,
                        contentColor = colors.material.onError,
                    ),
                    modifier = Modifier.testTag("tag_delete_confirm"),
                ) { Text(tr(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(tr(R.string.cancel)) }
            },
        )
    }

    if (sharing) ShareDialog(shareTarget, onDismiss = { sharing = false })
    selectionShareTarget?.let { target -> ShareDialog(target, onDismiss = { selectionShareTarget = null }) }
    if (dedupSheet && dedupController != null) DedupManagerDialog(dedupController, onDismiss = { dedupSheet = false })
}
