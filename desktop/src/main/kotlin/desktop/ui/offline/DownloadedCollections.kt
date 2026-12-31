package desktop.ui.offline

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.PrismLibrary
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import com.prism.music.download.PlaylistDownloads
import com.prism.music.tr
import desktop.data.libraryHaystack
import desktop.data.libraryWords
import desktop.offline.DownloadState
import desktop.offline.LocalOffline
import desktop.ui.components.CoverArt
import desktop.ui.components.PlayActionsMenu
import desktop.ui.screens.CollectionSort
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import com.prism.music.ui.theme.PrismIcons as PhoneIcons

/** The albums and playlists shown above Downloads' songs, with the songs each card stands for (for Play actions). */
data class DownloadedCollectionsData(
    val albums: List<AlbumItem> = emptyList(),
    val playlists: List<PlaylistItem> = emptyList(),
    val albumSongs: Map<String, List<Song>> = emptyMap(),
    val playlistSongs: Map<String, List<Song>> = emptyMap(),
) {
    val isEmpty: Boolean get() = albums.isEmpty() && playlists.isEmpty()
}

/**
 * The phone's Downloads → DownloadedCollections grouping, pure and testable:
 * - kept album/playlist pages fully downloaded (via [PlaylistDownloads.allDownloaded] with the skipped songs and
 *   empty stand-ins; pages with fewer than 2 songs or not matching the search are left out);
 * - albums from two or more completed songs sharing title + primary artist (the most common album id opens);
 * - deduplicated by title + artist, sorted like the phone's cards (TITLE/ALBUM by title, ARTIST by artist, OLDEST reversed).
 */
fun downloadedCollectionsData(
    keptPages: List<Pair<String, CollectionPage>>,
    completedSongs: List<Song>,
    visible: List<Song> = completedSongs,
    filtered: Boolean = false,
    sort: CollectionSort = CollectionSort.DEFAULT,
    query: String = "",
    spellings: Map<String, String> = emptyMap(),
    done: Set<String>,
    skipped: Set<String> = emptySet(),
    standIns: Map<String, String> = emptyMap(),
    downloadedLabel: (Int) -> String = { tr(R.string.downloaded_2, it) },
): DownloadedCollectionsData {
    val words = libraryWords(query)
    fun matches(p: CollectionPage): Boolean =
        words.isEmpty() || words.all { it in libraryHaystack(listOf(p.title) + p.artists.map { a -> a.name }, spellings) }

    val (keptAlbums, keptPlaylists) = keptPages
        .filter { (_, p) ->
            p.songs.size >= 2 &&
                PlaylistDownloads.allDownloaded(
                    p.songs.filter { !it.unavailable }.ifEmpty { p.songs }, skipped, standIns,
                ) { it in done || standIns[it] in done } &&
                matches(p)
        }
        .distinctBy { it.second.id }
        .partition { it.second.kind == CollectionKind.ALBUM }

    val pool = if (filtered) visible.filter { it.id in done } else completedSongs
    val fromSongs = pool.filter { it.album?.id != null }
        .groupBy { it.album!!.title.lowercase() to it.primaryArtist.lowercase() }
        .values.filter { it.size >= 2 }
        .map { songs ->
            val id = songs.groupingBy { it.album!!.id!! }.eachCount().maxBy { it.value }.key
            id to AlbumItem(
                id,
                songs.first().album!!.title,
                listOf(songs.first().primaryArtist, downloadedLabel(songs.size)).joinToString(" • "),
                songs.first().thumbnail,
            )
        }
    val fromSongsById = fromSongs.associate { it.first to it.second }
    val fromSongsSongs = fromSongs.associate { (id, _) ->
        id to pool.filter { it.album?.id == id || it.album?.title.equals(fromSongsById[id]?.title, ignoreCase = true) }
    }
    val keptAlbumItems = keptAlbums.map { (id, p) ->
        val item = AlbumItem(
            id,
            p.title,
            listOfNotNull(p.artists.firstOrNull()?.name, songCount(p.songs.size)).joinToString(" • "),
            p.thumbnail,
        )
        item to p.songs
    }
    val albumsBeforeDedup = fromSongs.map { it.second } + keptAlbumItems.map { it.first }
    val albumSongsRaw = fromSongsSongs + keptAlbumItems.associate { it.first.id to it.second }
    val albums = albumsBeforeDedup.distinctBy {
        it.title.lowercase() to it.subtitle.substringBefore(" • ").lowercase()
    }
    val albumSongs = albums.associate { a ->
        a.id to (albumSongsRaw[a.id] ?: completedSongs.filter { it.album?.id == a.id || it.album?.title.equals(a.title, ignoreCase = true) })
    }
    val playlists = keptPlaylists.map { (id, p) -> PlaylistItem(id, p.title, songCount(p.songs.size), p.thumbnail) }
    val playlistSongs = keptPlaylists.associate { (id, p) -> id to p.songs }

    fun <T : com.prism.music.data.model.BrowseItem> ordered(items: List<T>): List<T> = when (sort) {
        CollectionSort.TITLE, CollectionSort.ALBUM -> items.sortedBy { it.title.lowercase() }
        CollectionSort.ARTIST -> items.sortedBy { it.subtitle.substringBefore(" • ").lowercase() }
        CollectionSort.OLDEST -> items.asReversed()
        else -> items
    }
    return DownloadedCollectionsData(
        albums = ordered(albums),
        playlists = ordered(playlists),
        albumSongs = albumSongs,
        playlistSongs = playlistSongs,
    )
}

/**
 * Downloads' Downloaded collections section (phone CollectionScreen.DownloadedCollections), desktop-native: kept
 * album/playlist pages fully downloaded and albums made from two or more completed songs, as cards that open their
 * pages. Uses [LocalOffline]'s downloads, skips, completedSongs and kept pages; no video-state fallback. Renders
 * nothing when empty, so the Downloads screen can place it directly above its songs.
 */
@Composable
fun DownloadedCollections(
    visible: List<Song>,
    sort: CollectionSort = CollectionSort.DEFAULT,
    query: String = "",
    filtered: Boolean = false,
    onNavigate: (Route) -> Unit,
    modifier: Modifier = Modifier,
    tagPrefix: String = "downloads",
    spellings: Map<String, String> = emptyMap(),
    onPlay: ((List<Song>) -> Unit)? = null,
    onShuffle: ((List<Song>) -> Unit)? = null,
    onPlayNext: ((List<Song>) -> Unit)? = null,
    onAddToQueue: ((List<Song>) -> Unit)? = null,
) {
    val offline = LocalOffline.current ?: return
    val all by offline.downloads.downloads.collectAsState()
    val skipped by offline.downloads.skips.collectAsState()
    // Only finished downloads matter here, so progress ticks don't regroup the cards.
    val done = remember(all) {
        all.values.filter { it.state == DownloadState.DONE }.mapTo(HashSet()) { it.song.id } +
            all.values.filter { it.state == DownloadState.DONE }.mapTo(HashSet()) { it.keyOrSongId() }
    }
    val completed = remember(all) { offline.downloads.completedSongs() }
    val kept by produceState<List<Pair<String, CollectionPage>>?>(null, offline) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { offline.pages.pages() }.getOrDefault(emptyList())
        }
    }
    val data = remember(kept, completed, visible, sort, query, filtered, skipped, done, spellings) {
        downloadedCollectionsData(
            keptPages = kept.orEmpty(),
            completedSongs = completed,
            visible = visible,
            filtered = filtered || query.isNotBlank(),
            sort = sort,
            query = query,
            spellings = spellings,
            done = done,
            skipped = skipped,
            standIns = emptyMap(),
        )
    }
    if (data.isEmpty) return
    val colors = PrismDesktopTheme.colors
    Column(modifier.fillMaxWidth().testTag("${tagPrefix}_collections")) {
        if (data.albums.isNotEmpty()) {
            Text(
                tr(R.string.albums),
                style = MaterialTheme.typography.titleMedium,
                color = colors.material.onSurface,
                modifier = Modifier.padding(vertical = 6.dp).testTag("${tagPrefix}_collections_albums_header"),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("${tagPrefix}_collections_albums"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                data.albums.forEach { album ->
                    DownloadedCollectionCard(
                        id = album.id,
                        title = album.title,
                        subtitle = album.subtitle,
                        thumbnail = album.thumbnail,
                        tag = "${tagPrefix}_collection_album_${album.id}",
                        menuTag = "${tagPrefix}_collection_album_menu_${album.id}",
                        onClick = { onNavigate(Route.Album(album.id, album.title)) },
                        songs = data.albumSongs[album.id].orEmpty(),
                        onPlay = onPlay,
                        onShuffle = onShuffle,
                        onPlayNext = onPlayNext,
                        onAddToQueue = onAddToQueue,
                    )
                }
            }
        }
        if (data.playlists.isNotEmpty()) {
            Text(
                tr(R.string.playlists),
                style = MaterialTheme.typography.titleMedium,
                color = colors.material.onSurface,
                modifier = Modifier.padding(top = 10.dp, bottom = 6.dp).testTag("${tagPrefix}_collections_playlists_header"),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("${tagPrefix}_collections_playlists"),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                data.playlists.forEach { p ->
                    DownloadedCollectionCard(
                        id = p.id,
                        title = p.title,
                        subtitle = p.subtitle,
                        thumbnail = p.thumbnail,
                        tag = "${tagPrefix}_collection_playlist_${p.id}",
                        menuTag = "${tagPrefix}_collection_playlist_menu_${p.id}",
                        onClick = {
                            onNavigate(
                                if (PrismLibrary.isPrismList(p.id)) Route.SmartPlaylist(p.id, p.title)
                                else Route.PlaylistPage(p.id, p.title),
                            )
                        },
                        songs = data.playlistSongs[p.id].orEmpty(),
                        onPlay = onPlay,
                        onShuffle = onShuffle,
                        onPlayNext = onPlayNext,
                        onAddToQueue = onAddToQueue,
                    )
                }
            }
        }
    }
}

private fun desktop.offline.DownloadInfo.keyOrSongId(): String = song.id

@Composable
private fun DownloadedCollectionCard(
    id: String,
    title: String,
    subtitle: String,
    thumbnail: String?,
    tag: String,
    menuTag: String,
    onClick: () -> Unit,
    songs: List<Song>,
    onPlay: ((List<Song>) -> Unit)?,
    onShuffle: ((List<Song>) -> Unit)?,
    onPlayNext: ((List<Song>) -> Unit)?,
    onAddToQueue: ((List<Song>) -> Unit)?,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val hasMenu = songs.isNotEmpty() && (onPlay != null || onShuffle != null || onPlayNext != null || onAddToQueue != null)
    var menuOpen by remember(id) { mutableStateOf(false) }
    Box(Modifier.width(154.dp)) {
        Column(
            modifier = Modifier
                .width(154.dp)
                .clip(shapes.rounded(10.dp))
                .clickable(onClick = onClick)
                .padding(bottom = 4.dp)
                .testTag(tag),
        ) {
            CoverArt(
                thumbnail = thumbnail,
                seedKey = id.ifBlank { title },
                shape = shapes.tile,
                modifier = Modifier.size(154.dp),
                contentDescription = title,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = colors.material.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.material.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (hasMenu) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .clickable { menuOpen = true }
                    .testTag(menuTag),
                contentAlignment = Alignment.Center,
            ) {
                Icon(PhoneIcons.named("More"), null, Modifier.size(15.dp), tint = colors.material.onSurface)
            }
            PlayActionsMenu(
                expanded = menuOpen,
                onDismiss = { menuOpen = false },
                onPlay = onPlay?.let { f -> { f(songs) } },
                onShuffle = onShuffle?.let { f -> { f(songs) } },
                onPlayNext = onPlayNext?.let { f -> { f(songs) } },
                onAddToQueue = onAddToQueue?.let { f -> { f(songs) } },
            )
        }
    }
}
