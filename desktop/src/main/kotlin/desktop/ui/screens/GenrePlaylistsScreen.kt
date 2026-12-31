package desktop.ui.screens

import android.content.MemoryPrefs
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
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
import com.prism.music.R
import com.prism.music.data.foryou.Mix
import com.prism.music.data.meta.Genres
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons
import desktop.foryou.CustomGenreLogic
import desktop.foryou.CustomGenrePlaylist
import desktop.foryou.CustomGenrePlaylists
import desktop.foryou.ForYouService
import desktop.foryou.GenreCatalog
import desktop.foryou.GenreCatalogLogic
import desktop.ui.components.CoverArt
import desktop.ui.components.SecondaryActionButton
import desktop.ui.library.LibraryChip
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Test tags for the desktop Genre playlists page and its editor. */
object GenrePlaylistsTags {
    const val SCREEN = "genre_playlists"
    const val BACK = "genre_playlists_back"
    const val ADD = "genre_playlists_add"
    const val ADD_MORE = "genre_playlists_add_more"
    const val EMPTY = "genre_playlists_empty"
    const val EMPTY_ADD = "genre_playlists_empty_add"
    const val LIST = "genre_playlists_list"

    fun row(id: String) = "genre_playlists_row_$id"
    fun cover(id: String) = "genre_playlists_cover_$id"
    fun building(id: String) = "genre_playlists_building_$id"
    fun refresh(id: String) = "genre_playlists_refresh_$id"
    fun edit(id: String) = "genre_playlists_edit_$id"
    fun delete(id: String) = "genre_playlists_delete_$id"

    const val EDITOR = "genre_playlists_editor"
    const val EDITOR_NAME = "genre_playlists_name"
    const val EDITOR_QUERY = "genre_playlists_query"
    const val EDITOR_DONE = "genre_playlists_done"
    const val EDITOR_DELETE = "genre_playlists_editor_delete"
    const val EDITOR_CANCEL = "genre_playlists_editor_cancel"
    const val CATALOG_LOADING = "genre_playlists_catalog_loading"
    const val CATALOG_SOURCE = "genre_playlists_catalog_source"
    const val CATALOG_ERROR = "genre_playlists_catalog_error"
    const val CATALOG_RETRY = "genre_playlists_catalog_retry"
    const val ADD_CUSTOM = "genre_playlists_add_custom"

    const val BALANCE_LIBRARY = "genre_playlists_balance_library"
    const val BALANCE_BALANCED = "genre_playlists_balance_balanced"
    const val BALANCE_DISCOVERY = "genre_playlists_balance_discovery"
    const val COLOR_AUTO = "genre_playlists_color_auto"

    fun genreChip(genre: String) = "genre_playlists_genre_${tagKey(genre)}"
    fun selectedGenre(genre: String) = "genre_playlists_selected_${tagKey(genre)}"
    fun color(index: Int) = "genre_playlists_color_$index"

    private fun tagKey(genre: String) = GenreCatalogLogic.normKey(genre).replace(' ', '_')
}

/** The string resource for a playlist's mix balance (the phone's GenrePlaylistRow labels). */
fun genreBalanceLabelRes(freshShare: Double): Int = when {
    freshShare <= 0.05 -> R.string.genre_playlists_balance_library
    freshShare >= 0.7 -> R.string.genre_playlists_balance_discovery
    else -> R.string.genre_playlists_balance_balanced
}

/** The playlist's automatic title, with Prism's genre names shown in the listener's language. */
fun genrePlaylistTitle(playlist: CustomGenrePlaylist): String =
    playlist.resolvedTitle { g -> tr(R.string.genre_mix_default, Genres.shown(g)) }

/**
 * Custom genre playlists in "Made for you" on the desktop (the phone's GenrePlaylistsScreen): the list with each
 * playlist's cover/build state and refresh/edit/delete actions, and the editor dialog over [CustomGenrePlaylists] and
 * [GenreCatalog]. [forYou] supplies the mix list, building ids and refresh/delete work; [prefs] and [genreCatalog] can be
 * passed directly (defaults: [forYou]'s own stores, else an in-memory store and the built-in genre catalogue).
 *
 * [onOpenMix] gets the built mix when the row is opened and the mix has songs; otherwise the row opens the editor (the
 * phone's behaviour). [onMessage] receives failure words for the host's status line or toast. [initialEditId] opens one
 * playlist for editing (Settings → Genre playlists from a deep link).
 */
@Composable
fun GenrePlaylistsScreen(
    prefs: CustomGenrePlaylists? = null,
    forYou: ForYouService? = null,
    genreCatalog: GenreCatalog? = null,
    onOpenMix: (Mix) -> Unit = {},
    onBack: (() -> Unit)? = null,
    onMessage: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    initialEditId: String? = null,
) {
    val scope = rememberCoroutineScope()
    val fallbackStore = remember { CustomGenrePlaylists(MemoryPrefs()) }
    val store = prefs ?: forYou?.customGenrePlaylists ?: fallbackStore
    val catalog = genreCatalog ?: forYou?.genreCatalog

    val playlists by store.playlists.collectAsState()
    val fallbackMixes = remember { MutableStateFlow<List<Mix>?>(emptyList()) }
    val fallbackBuilding = remember { MutableStateFlow<Set<String>>(emptySet()) }
    val mixes by (forYou?.mixes ?: fallbackMixes).collectAsState()
    val building by (forYou?.buildingCustomIds ?: fallbackBuilding).collectAsState()
    val fallbackCatalog = remember {
        MutableStateFlow(GenreCatalog.State(GenreCatalogLogic.BUILTIN_GENRES, fromMusicBrainz = false))
    }
    val catalogState by (catalog?.state ?: fallbackCatalog).collectAsState()

    LaunchedEffect(catalog) {
        runCatching { catalog?.ensureLoaded() }
    }

    GenrePlaylistsScreenContent(
        playlists = playlists,
        mixes = mixes,
        building = building,
        catalog = catalogState,
        onSave = { updated ->
            runCatching { store.save(updated) }
                .onSuccess { saved ->
                    scope.launch {
                        forYou?.let { service ->
                            runCatching { service.refreshCustomGenre(saved.id, freshDraw = true) }
                                .onFailure { onMessage(it.message ?: tr(R.string.failed)) }
                        }
                    }
                }
                .onFailure { onMessage(it.message ?: tr(R.string.failed)) }
        },
        onRefresh = { playlist ->
            val service = forYou
            if (service != null && playlist.id !in building) {
                scope.launch {
                    runCatching { service.refreshCustomGenre(playlist.id, freshDraw = true) }
                        .onFailure { onMessage(it.message ?: tr(R.string.failed)) }
                }
            }
        },
        onDelete = { playlist ->
            val service = forYou
            scope.launch {
                runCatching {
                    if (service != null) service.deleteCustomGenre(playlist.id) else store.delete(playlist.id)
                }.onFailure { onMessage(it.message ?: tr(R.string.failed)) }
            }
        },
        onReloadCatalog = {
            scope.launch { runCatching { catalog?.ensureLoaded(force = true) } }
        },
        onOpenMix = onOpenMix,
        onBack = onBack,
        modifier = modifier,
        initialEditId = initialEditId,
    )
}

/**
 * The screen's UI without a store, for hosts that drive it from their own state and for tests: [playlists], the built
 * [mixes], the [building] ids and [catalog] state in; save/refresh/delete/reload callbacks out.
 */
@Composable
internal fun GenrePlaylistsScreenContent(
    playlists: List<CustomGenrePlaylist>,
    mixes: List<Mix>?,
    building: Set<String>,
    catalog: GenreCatalog.State,
    onSave: (CustomGenrePlaylist) -> Unit,
    onRefresh: (CustomGenrePlaylist) -> Unit,
    onDelete: (CustomGenrePlaylist) -> Unit,
    onReloadCatalog: () -> Unit,
    onOpenMix: (Mix) -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    initialEditId: String? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val mixById = remember(mixes) { mixes.orEmpty().associateBy { it.id } }

    var editing by remember { mutableStateOf<CustomGenrePlaylist?>(null) }
    var creating by remember { mutableStateOf(false) }
    var appliedInitial by remember { mutableStateOf(false) }

    LaunchedEffect(initialEditId, playlists) {
        if (!appliedInitial && !initialEditId.isNullOrBlank()) {
            appliedInitial = true
            playlists.firstOrNull { it.id == initialEditId }?.let { editing = it }
        }
    }

    Column(modifier.fillMaxSize().testTag(GenrePlaylistsTags.SCREEN)) {
        Row(
            Modifier.fillMaxWidth().padding(
                start = if (onBack != null) 12.dp else 24.dp,
                end = 24.dp,
                top = 16.dp,
                bottom = 8.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.testTag(GenrePlaylistsTags.BACK)) {
                    Icon(PrismIcons.ArrowBack, tr(R.string.back), Modifier.size(20.dp))
                }
            }
            Column(Modifier.weight(1f).padding(start = if (onBack != null) 4.dp else 0.dp)) {
                Text(
                    tr(R.string.genre_playlists_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.material.onSurface,
                )
                Text(
                    tr(R.string.genre_playlists_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.material.onSurfaceVariant,
                )
            }
            SecondaryActionButton(
                label = tr(R.string.genre_playlists_add),
                icon = PrismIcons.named("Add"),
                onClick = { editing = null; creating = true },
                tag = GenrePlaylistsTags.ADD,
            )
        }

        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
        ) {
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().testTag(GenrePlaylistsTags.LIST)) {
                if (playlists.isEmpty()) {
                    Column(
                        Modifier.fillMaxWidth().clip(shapes.card).background(colors.tileSurface)
                            .padding(20.dp).testTag(GenrePlaylistsTags.EMPTY),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            PrismIcons.named("Category"), null,
                            tint = colors.material.primary, modifier = Modifier.size(28.dp),
                        )
                        Text(
                            tr(R.string.genre_playlists_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.material.onSurfaceVariant,
                        )
                        Button(
                            onClick = { editing = null; creating = true },
                            modifier = Modifier.fillMaxWidth().testTag(GenrePlaylistsTags.EMPTY_ADD),
                        ) {
                            Icon(PrismIcons.named("Add"), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(tr(R.string.genre_playlists_add))
                        }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        playlists.forEach { pl ->
                            key(pl.id) {
                                val mix = mixById[pl.mixId]
                                val isBuilding = pl.id in building
                                GenrePlaylistRow(
                                    playlist = pl,
                                    mix = mix,
                                    building = isBuilding,
                                    onOpen = {
                                        if (mix != null && mix.songs.isNotEmpty()) onOpenMix(mix)
                                        else { creating = false; editing = pl }
                                    },
                                    onEdit = { creating = false; editing = pl },
                                    onRefresh = { onRefresh(pl) },
                                    onDelete = { onDelete(pl) },
                                )
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                        SecondaryActionButton(
                            label = tr(R.string.genre_playlists_add),
                            icon = PrismIcons.named("Add"),
                            onClick = { editing = null; creating = true },
                            tag = GenrePlaylistsTags.ADD_MORE,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    if (creating || editing != null) {
        GenrePlaylistEditorDialog(
            initial = editing,
            catalog = catalog,
            onDismiss = { creating = false; editing = null },
            onSave = { updated ->
                onSave(updated)
                creating = false
                editing = null
            },
            onDelete = editing?.let { pl ->
                {
                    onDelete(pl)
                    creating = false
                    editing = null
                }
            },
            onReloadCatalog = onReloadCatalog,
        )
    }
}

@Composable
private fun GenrePlaylistRow(
    playlist: CustomGenrePlaylist,
    mix: Mix?,
    building: Boolean,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val title = genrePlaylistTitle(playlist)
    val balanceLabel = tr(genreBalanceLabelRes(playlist.freshShare))
    val subtitle = if (building) tr(R.string.genre_playlists_building)
    else "${playlist.genres.joinToString(", ") { Genres.shown(it) }} · $balanceLabel"

    Row(
        Modifier.fillMaxWidth().clip(shapes.rounded(12.dp)).clickable(onClick = onOpen)
            .padding(horizontal = 8.dp, vertical = 8.dp).testTag(GenrePlaylistsTags.row(playlist.id)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(56.dp).clip(shapes.art).background(Color(playlist.resolvedColor()))
                .testTag(GenrePlaylistsTags.cover(playlist.id)),
            contentAlignment = Alignment.Center,
        ) {
            if (mix != null && mix.covers.isNotEmpty() && !building) {
                CoverArt(
                    thumbnail = mix.covers.first(),
                    seedKey = mix.id,
                    shape = shapes.art,
                    modifier = Modifier.fillMaxSize(),
                    contentDescription = title,
                )
            } else if (building) {
                CircularProgressIndicator(
                    Modifier.size(22.dp).testTag(GenrePlaylistsTags.building(playlist.id)),
                    strokeWidth = 2.dp,
                    color = Color.White,
                )
            } else {
                Icon(PrismIcons.named("Category"), null, tint = Color.White, modifier = Modifier.size(24.dp))
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = colors.material.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.material.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = onRefresh,
            enabled = !building,
            modifier = Modifier.testTag(GenrePlaylistsTags.refresh(playlist.id)),
        ) {
            Icon(
                PrismIcons.Refresh, tr(R.string.genre_playlists_refresh),
                tint = if (building) colors.material.onSurfaceVariant.copy(alpha = 0.4f) else colors.material.onSurfaceVariant,
            )
        }
        IconButton(onClick = onEdit, modifier = Modifier.testTag(GenrePlaylistsTags.edit(playlist.id))) {
            Icon(PrismIcons.Edit, tr(R.string.genre_playlists_edit), tint = colors.material.onSurfaceVariant)
        }
        IconButton(onClick = onDelete, modifier = Modifier.testTag(GenrePlaylistsTags.delete(playlist.id))) {
            Icon(PrismIcons.Delete, tr(R.string.genre_playlists_delete), tint = colors.material.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GenrePlaylistEditorDialog(
    initial: CustomGenrePlaylist?,
    catalog: GenreCatalog.State,
    onDismiss: () -> Unit,
    onSave: (CustomGenrePlaylist) -> Unit,
    onDelete: (() -> Unit)?,
    onReloadCatalog: () -> Unit,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    var name by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    val selected = remember(initial) { mutableStateListOf<String>().apply { initial?.genres?.let(::addAll) } }
    val selectedList = selected.toList()
    var query by remember(initial) { mutableStateOf("") }
    var freshShare by remember(initial) { mutableDoubleStateOf(initial?.freshShare ?: 0.5) }
    var color by remember(initial) { mutableIntStateOf(initial?.color ?: 0) }

    val selectedKeys = remember(selectedList) { selectedList.map(GenreCatalogLogic::normKey).toSet() }
    val filtered = remember(catalog.genres, query) { GenreCatalogLogic.filter(catalog.genres, query, limit = 80) }
    val autoTitle = remember(selectedList) {
        if (selectedList.isEmpty()) tr(R.string.genre_playlists_name_label)
        else CustomGenreLogic.defaultTitle(selectedList) { g -> tr(R.string.genre_mix_default, Genres.shown(g)) }
    }

    fun toggleGenre(g: String) {
        val k = GenreCatalogLogic.normKey(g)
        val idx = selected.indexOfFirst { GenreCatalogLogic.normKey(it) == k }
        if (idx >= 0) selected.removeAt(idx) else selected.add(g)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(GenrePlaylistsTags.EDITOR),
        title = {
            Text(
                if (initial == null) tr(R.string.genre_playlists_add) else tr(R.string.genre_playlists_edit),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
            )
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth().testTag(GenrePlaylistsTags.EDITOR_NAME),
                    singleLine = true,
                    placeholder = { Text(autoTitle) },
                )

                if (selectedList.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        selectedList.forEach { g ->
                            LibraryChip(
                                label = Genres.shown(g),
                                active = true,
                                onClick = { toggleGenre(g) },
                                tag = GenrePlaylistsTags.selectedGenre(g),
                                icon = PrismIcons.Close,
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        tr(R.string.genre_playlists_pick_genres),
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.material.onSurface,
                    )
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth().testTag(GenrePlaylistsTags.EDITOR_QUERY),
                        singleLine = true,
                        placeholder = { Text(tr(R.string.genre_playlists_search_hint)) },
                        leadingIcon = { Icon(PrismIcons.Search, null) },
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (catalog.loading) {
                            CircularProgressIndicator(
                                Modifier.size(12.dp).testTag(GenrePlaylistsTags.CATALOG_LOADING),
                                strokeWidth = 1.5.dp,
                                color = colors.material.primary,
                            )
                        }
                        val catalogStatus = when {
                            catalog.loading -> tr(R.string.genre_playlists_catalog_loading)
                            catalog.fromMusicBrainz -> tr(R.string.genre_playlists_catalog_mb, catalog.genres.size)
                            else -> tr(R.string.genre_playlists_catalog_builtin, catalog.genres.size)
                        }
                        Text(
                            catalogStatus,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.material.onSurfaceVariant,
                            modifier = Modifier.testTag(GenrePlaylistsTags.CATALOG_SOURCE),
                        )
                        if (catalog.failed && !catalog.loading) {
                            Text(
                                " · " + tr(R.string.failed),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.material.error,
                                modifier = Modifier.testTag(GenrePlaylistsTags.CATALOG_ERROR),
                            )
                            TextButton(
                                onClick = onReloadCatalog,
                                modifier = Modifier.testTag(GenrePlaylistsTags.CATALOG_RETRY),
                            ) {
                                Text(tr(R.string.try_again), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    Box(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val trimmed = query.trim()
                            if (trimmed.isNotEmpty() && GenreCatalogLogic.normKey(trimmed) !in selectedKeys &&
                                filtered.none { GenreCatalogLogic.normKey(it) == GenreCatalogLogic.normKey(trimmed) }
                            ) {
                                LibraryChip(
                                    label = tr(R.string.genre_playlists_add_custom, trimmed),
                                    active = false,
                                    onClick = {
                                        toggleGenre(GenreCatalogLogic.formatGenreName(trimmed))
                                        query = ""
                                    },
                                    tag = GenrePlaylistsTags.ADD_CUSTOM,
                                    icon = PrismIcons.named("Add"),
                                )
                            }
                            filtered.forEach { g ->
                                val isSelected = GenreCatalogLogic.normKey(g) in selectedKeys
                                LibraryChip(
                                    label = Genres.shown(g),
                                    active = isSelected,
                                    onClick = { toggleGenre(g) },
                                    tag = GenrePlaylistsTags.genreChip(g),
                                    icon = if (isSelected) PrismIcons.Check else null,
                                )
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr(R.string.genre_playlists_balance),
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.material.onSurface,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val options = listOf(
                            Triple(0.0, R.string.genre_playlists_balance_library, GenrePlaylistsTags.BALANCE_LIBRARY),
                            Triple(0.5, R.string.genre_playlists_balance_balanced, GenrePlaylistsTags.BALANCE_BALANCED),
                            Triple(0.85, R.string.genre_playlists_balance_discovery, GenrePlaylistsTags.BALANCE_DISCOVERY),
                        )
                        options.forEach { (share, labelRes, tag) ->
                            LibraryChip(
                                label = tr(labelRes),
                                active = abs(freshShare - share) < 0.1,
                                onClick = { freshShare = share },
                                tag = tag,
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr(R.string.genre_playlists_color),
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.material.onSurface,
                    )
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LibraryChip(
                            label = tr(R.string.genre_playlists_color_auto),
                            active = color == 0,
                            onClick = { color = 0 },
                            tag = GenrePlaylistsTags.COLOR_AUTO,
                        )
                        CustomGenreLogic.PALETTE.forEachIndexed { index, argb ->
                            val picked = color == argb
                            Box(
                                Modifier.size(32.dp).clip(CircleShape).background(Color(argb))
                                    .then(
                                        if (picked) Modifier.border(2.5.dp, colors.material.onSurface, CircleShape)
                                        else Modifier,
                                    )
                                    .clickable { color = argb }
                                    .testTag(GenrePlaylistsTags.color(index)),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (picked) {
                                    Icon(
                                        PrismIcons.Check, null,
                                        tint = Color.White, modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (selectedList.isNotEmpty()) {
                        val updated = (initial ?: CustomGenrePlaylist(genres = selectedList)).copy(
                            genres = selectedList,
                            title = name.trim(),
                            color = color,
                            freshShare = freshShare,
                        )
                        onSave(updated)
                    }
                },
                enabled = selectedList.isNotEmpty(),
                modifier = Modifier.testTag(GenrePlaylistsTags.EDITOR_DONE),
            ) {
                Text(tr(R.string.done))
            }
        },
        dismissButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onDelete != null) {
                    TextButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag(GenrePlaylistsTags.EDITOR_DELETE),
                    ) {
                        Text(tr(R.string.genre_playlists_delete), color = colors.material.error)
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag(GenrePlaylistsTags.EDITOR_CANCEL),
                ) {
                    Text(tr(R.string.cancel))
                }
            }
        },
    )
}
