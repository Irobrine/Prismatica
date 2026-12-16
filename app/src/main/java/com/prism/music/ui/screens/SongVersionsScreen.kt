package com.prism.music.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr
import com.prism.music.ui.components.Artwork
import com.prism.music.ui.components.EmptyState
import com.prism.music.ui.components.PrismOutlinedButton
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.components.SongVersionsSheet
import com.prism.music.ui.components.SubPage
import com.prism.music.ui.components.pane
import com.prism.music.ui.components.versionLabel
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SongVersionsScreen(bottomPadding: Dp) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val ui = LocalUi.current
    val picks by c.versions.picks.collectAsState()
    var editingSong by remember { mutableStateOf<Song?>(null) }
    val originals by produceState<Map<String, Song>>(emptyMap(), picks.keys) {
        val current = picks
        value = withContext(Dispatchers.IO) {
            val resolved = HashMap<String, Song>()
            val missing = mutableListOf<String>()
            for ((songId, pick) in current) {
                val original = pick.original
                if (original != null) resolved[songId] = original else missing += songId
            }
            if (missing.isNotEmpty()) {
                val fromDb = runCatching { c.db.songs().getAll(missing) }.getOrDefault(emptyList()).associate { it.id to it.toSong() }
                val downloads = c.downloads.downloads.value
                val queue = c.player.queue.value
                for (id in missing) {
                    val found = fromDb[id]
                        ?: downloads[id]?.song
                        ?: c.localMusic.track(id)?.song
                        ?: queue.firstOrNull { it.song.id == id }?.song
                    if (found != null) {
                        resolved[id] = found
                        continue
                    }
                    if (!id.startsWith(Song.LOCAL_PREFIX)) {
                        val online = runCatching { c.ytm.next(id, queue = false).songs.firstOrNull { it.id == id } }.getOrNull()
                        if (online != null) {
                            resolved[id] = online
                            continue
                        }
                    }
                    resolved[id] = Song(id = id, title = id, artists = emptyList(), album = null, durationSec = 0)
                }
            }
            resolved
        }
    }
    val entries = picks.keys.map { id ->
        val original = originals[id] ?: Song(id = id, title = id, artists = emptyList(), album = null, durationSec = 0)
        id to original
    }.sortedBy { it.second.title.lowercase() }

    SubPage(title = tr(R.string.replaced_versions), bottomPadding = bottomPadding) {
        if (picks.isEmpty()) item("versions:empty") {
            EmptyState(
                PrismIcons.SwapVertical,
                tr(R.string.replaced_versions_empty),
                tr(R.string.replaced_versions_empty_detail),
            )
        } else items(entries, key = { it.first }) { (songId, original) ->
            val pick = picks[songId] ?: return@items
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .pane(ui.card)
                    .padding(14.dp)
                    .testTag("versions:item:$songId"),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.version_original), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Artwork(original.thumbnail, Modifier.size(44.dp), shape = ui.art, size = 120)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    original.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    versionLabel(original),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Icon(
                        PrismIcons.ArrowForward,
                        null,
                        Modifier.padding(horizontal = 6.dp).size(18.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.version_replacement), style = MaterialTheme.typography.labelSmall, color = scheme.primary)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Artwork(pick.song?.thumbnail, Modifier.size(44.dp), shape = ui.art, size = 120)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    pick.song?.title ?: pick.id,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    pick.label.ifBlank { pick.song?.let(::versionLabel).orEmpty() },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PrismOutlinedButton(
                        onClick = {
                            c.pickVersion(original, null)
                            Toast.makeText(context, tr(R.string.plays_as_itself_again), Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.testTag("versions:revert:$songId"),
                    ) {
                        Icon(PrismIcons.Undo, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr(R.string.revert))
                    }
                    PrismTextButton(
                        onClick = { editingSong = original },
                        modifier = Modifier.weight(1f, fill = false).testTag("versions:change:$songId"),
                    ) {
                        Icon(PrismIcons.SwapVertical, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr(R.string.play_a_different_version), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    editingSong?.let { song ->
        SongVersionsSheet(song = song, onDismiss = { editingSong = null })
    }
}
