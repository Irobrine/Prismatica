package com.prism.music.ui.screens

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.foryou.CustomGenreLogic
import com.prism.music.data.foryou.CustomGenrePlaylist
import com.prism.music.data.foryou.Mix
import com.prism.music.data.meta.GenreCatalog
import com.prism.music.data.meta.GenreCatalogLogic
import com.prism.music.data.meta.Genres
import com.prism.music.tr
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Routes
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismChip
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.components.PrismSpinner
import com.prism.music.ui.components.PrismTextField
import com.prism.music.ui.components.RoundAction
import com.prism.music.ui.components.SubPage
import com.prism.music.ui.components.pane
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.launch

/**
 * Manage customizable genre playlists that appear in Home's "Made for you".
 * Users can designate any number of playlists using MusicBrainz's curated genre catalog.
 */
@Composable
fun GenrePlaylistsScreen(bottomPadding: Dp, initialEditId: String? = null) {
    val c = LocalContainer.current
    val nav = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val playlists by c.customGenrePlaylists.playlists.collectAsState()
    val mixes by c.forYou.mixes.collectAsState()
    val building by c.forYou.buildingCustomIds.collectAsState()
    val catalog by c.genreCatalog.state.collectAsState()

    val mixById = remember(mixes) { mixes.orEmpty().associateBy { it.id } }

    var editing by remember { mutableStateOf<CustomGenrePlaylist?>(null) }
    var creating by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        c.genreCatalog.ensureLoaded()
    }
    LaunchedEffect(initialEditId) {
        if (!initialEditId.isNullOrBlank()) {
            c.customGenrePlaylists.byId(initialEditId)?.let { editing = it }
        }
    }

    SubPage(
        title = tr(R.string.genre_playlists_title),
        bottomPadding = bottomPadding,
        subtitle = tr(R.string.genre_playlists_subtitle),
        actions = {
            RoundAction(PrismIcons.Add, tr(R.string.genre_playlists_add), glass = true) {
                editing = null
                creating = true
            }
        },
    ) {
        if (playlists.isEmpty()) {
            item("empty") {
                Column(
                    Modifier
                        .padding(horizontal = 20.dp, vertical = 20.dp)
                        .fillMaxWidth()
                        .pane(LocalUi.current.card)
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(PrismIcons.Category, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                    Text(
                        tr(R.string.genre_playlists_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PrismButton({ editing = null; creating = true }, Modifier.fillMaxWidth()) {
                        Icon(PrismIcons.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(tr(R.string.genre_playlists_add))
                    }
                }
            }
        } else {
            items(playlists, key = { it.id }) { pl ->
                val mix = mixById[pl.mixId]
                val isBuilding = pl.id in building
                GenrePlaylistRow(
                    playlist = pl,
                    mix = mix,
                    building = isBuilding,
                    onOpen = {
                        if (mix != null && mix.songs.isNotEmpty()) nav.go(Routes.mix(mix.id))
                        else { creating = false; editing = pl }
                    },
                    onEdit = { creating = false; editing = pl },
                    onRefresh = { c.scope.launch { c.forYou.refreshCustomGenre(pl.id, freshDraw = true) } },
                    onDelete = { scope.launch { c.forYou.deleteCustomGenre(pl.id) } },
                )
            }
            item("add_more") {
                Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
                    PrismButton({ editing = null; creating = true }, Modifier.fillMaxWidth()) {
                        Icon(PrismIcons.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(tr(R.string.genre_playlists_add))
                    }
                }
            }
        }
    }

    if (creating || editing != null) {
        GenrePlaylistEditorSheet(
            initial = editing,
            catalog = catalog,
            onDismiss = { creating = false; editing = null },
            onSave = { updated ->
                val saved = c.customGenrePlaylists.save(updated)
                creating = false
                editing = null
                c.scope.launch { c.forYou.refreshCustomGenre(saved.id, freshDraw = true) }
            },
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
    val ui = LocalUi.current
    val title = playlist.resolvedTitle { g -> tr(R.string.genre_mix_default, Genres.shown(g)) }
    val balanceLabel = when {
        playlist.freshShare <= 0.05 -> tr(R.string.genre_playlists_balance_library)
        playlist.freshShare >= 0.7 -> tr(R.string.genre_playlists_balance_discovery)
        else -> tr(R.string.genre_playlists_balance_balanced)
    }
    val subtitle = if (building) tr(R.string.genre_playlists_building)
    else "${playlist.genres.joinToString(", ") { Genres.shown(it) }} · $balanceLabel"

    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(56.dp).clip(ui.art).background(Color(playlist.resolvedColor())),
            contentAlignment = Alignment.Center,
        ) {
            if (mix != null && mix.covers.isNotEmpty() && !building) {
                MixCover(mix, Modifier.size(56.dp), showTitle = false)
            } else if (building) {
                PrismSpinner(Modifier.size(22.dp), stroke = 2.dp)
            } else {
                Icon(PrismIcons.Category, null, tint = Color.White, modifier = Modifier.size(24.dp))
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onRefresh, enabled = !building) {
            Icon(PrismIcons.Refresh, tr(R.string.genre_playlists_refresh), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onEdit) {
            Icon(PrismIcons.Edit, tr(R.string.genre_playlists_edit), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onDelete) {
            Icon(PrismIcons.Delete, tr(R.string.genre_playlists_delete), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GenrePlaylistEditorSheet(
    initial: CustomGenrePlaylist?,
    catalog: GenreCatalog.State,
    onDismiss: () -> Unit,
    onSave: (CustomGenrePlaylist) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    val selected = remember(initial) { mutableStateListOf<String>().apply { initial?.genres?.let(::addAll) } }
    var query by remember { mutableStateOf("") }
    var freshShare by remember(initial) { mutableDoubleStateOf(initial?.freshShare ?: 0.5) }
    var color by remember(initial) { mutableIntStateOf(initial?.color ?: 0) }

    val selectedKeys = remember(selected.toList()) { selected.map(GenreCatalogLogic::normKey).toSet() }
    val filtered = remember(catalog.genres, query) { GenreCatalogLogic.filter(catalog.genres, query, limit = 80) }
    val autoTitle = remember(selected.toList()) {
        if (selected.isEmpty()) tr(R.string.genre_playlists_name_label)
        else CustomGenreLogic.defaultTitle(selected.toList()) { g -> tr(R.string.genre_mix_default, Genres.shown(g)) }
    }

    fun toggleGenre(g: String) {
        val k = GenreCatalogLogic.normKey(g)
        val idx = selected.indexOfFirst { GenreCatalogLogic.normKey(it) == k }
        if (idx >= 0) selected.removeAt(idx) else selected.add(g)
    }

    PrismSheet(onDismiss = onDismiss) { close ->
        Column(
            Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                if (initial == null) tr(R.string.genre_playlists_add) else tr(R.string.genre_playlists_edit),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Medium,
            )

            PrismTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text(autoTitle) },
            )

            if (selected.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    selected.toList().forEach { g ->
                        PrismChip(
                            selected = true,
                            onClick = { toggleGenre(g) },
                            label = Genres.shown(g),
                            icon = PrismIcons.Close,
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr(R.string.genre_playlists_pick_genres), style = MaterialTheme.typography.titleSmall)
                PrismTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(tr(R.string.genre_playlists_search_hint)) },
                    leadingIcon = { Icon(PrismIcons.Search, null) },
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (catalog.loading) PrismSpinner(Modifier.size(12.dp), stroke = 1.5.dp)
                    val catalogStatus = when {
                        catalog.loading -> tr(R.string.genre_playlists_catalog_loading)
                        catalog.fromMusicBrainz -> tr(R.string.genre_playlists_catalog_mb, catalog.genres.size)
                        else -> tr(R.string.genre_playlists_catalog_builtin, catalog.genres.size)
                    }
                    Text(catalogStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            PrismChip(
                                selected = false,
                                onClick = {
                                    toggleGenre(GenreCatalogLogic.formatGenreName(trimmed))
                                    query = ""
                                },
                                label = tr(R.string.genre_playlists_add_custom, trimmed),
                                icon = PrismIcons.Add,
                            )
                        }
                        filtered.forEach { g ->
                            val isSelected = GenreCatalogLogic.normKey(g) in selectedKeys
                            PrismChip(
                                selected = isSelected,
                                onClick = { toggleGenre(g) },
                                label = Genres.shown(g),
                                icon = if (isSelected) PrismIcons.Check else null,
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr(R.string.genre_playlists_balance), style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val options = listOf(
                        0.0 to tr(R.string.genre_playlists_balance_library),
                        0.5 to tr(R.string.genre_playlists_balance_balanced),
                        0.85 to tr(R.string.genre_playlists_balance_discovery),
                    )
                    options.forEach { (share, label) ->
                        val active = kotlin.math.abs(freshShare - share) < 0.1
                        PrismChip(selected = active, onClick = { freshShare = share }, label = label)
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr(R.string.genre_playlists_color), style = MaterialTheme.typography.titleSmall)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PrismChip(selected = color == 0, onClick = { color = 0 }, label = tr(R.string.genre_playlists_color_auto))
                    CustomGenreLogic.PALETTE.forEach { argb ->
                        val picked = color == argb
                        Box(
                            Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(Color(argb))
                                .then(if (picked) Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                                .clickable { color = argb },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (picked) Icon(PrismIcons.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))
            PrismButton(
                onClick = {
                    if (selected.isNotEmpty()) {
                        val updated = (initial ?: CustomGenrePlaylist(genres = selected.toList())).copy(
                            genres = selected.toList(),
                            title = name.trim(),
                            color = color,
                            freshShare = freshShare,
                        )
                        close { onSave(updated) }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = selected.isNotEmpty(),
            ) {
                Text(tr(R.string.done))
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
