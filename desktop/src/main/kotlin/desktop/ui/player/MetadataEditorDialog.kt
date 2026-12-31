package desktop.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.SongMetadata
import com.prism.music.data.SongMetadataEdit
import com.prism.music.data.SongVersions
import com.prism.music.data.model.Song
import com.prism.music.data.model.UNKNOWN_ARTIST
import com.prism.music.tr

/** Tags for tests. */
object MetadataEditorTags {
    const val DIALOG = "metadataSheet"
    const val TITLE = "metadataTitle"
    const val ARTIST = "metadataArtist"
    const val ALBUM = "metadataAlbum"
    const val GENRE = "metadataGenre"
    const val RESET = "metadataReset"
    const val SAVE = "metadataSave"
    const val CANCEL = "metadataCancel"
}

/**
 * Title, artist, album and genre for the song playing (the phone's MetadataEditorSheet, for a window): each field
 * begins with what the song shows now and edits go into the shared [SongMetadata] store, so they show everywhere on
 * this computer without changing the file or YouTube Music. [loadGenres] fills in a genre known from earlier lookups.
 */
@Composable
fun MetadataEditorDialog(
    song: Song,
    metadata: SongMetadata,
    onDismiss: () -> Unit,
    loadGenres: (suspend (List<Song>, (Map<String, String>) -> Unit) -> Unit)? = null,
    onMessage: (String) -> Unit = {},
) {
    val edit by metadata.edits.collectAsState()
    val current = edit[song.id]
    val shown = remember(song, current) { if (current == null) SongVersions.shownOf(song) else song }
    val initialTitle = current?.title ?: shown.title
    val initialArtist = current?.artist ?: shown.artistText.takeUnless { it == UNKNOWN_ARTIST }.orEmpty()
    val initialAlbum = current?.album ?: shown.album?.title.orEmpty()

    var knownGenre by remember(song.id) { mutableStateOf("") }
    LaunchedEffect(song.id) {
        if (loadGenres != null) runCatching { loadGenres(listOf(song)) { batch -> batch[song.id]?.let { knownGenre = it } } }
    }
    val initialGenre = current?.genre ?: knownGenre
    var title by remember(song.id) { mutableStateOf(initialTitle) }
    var artist by remember(song.id) { mutableStateOf(initialArtist) }
    var album by remember(song.id) { mutableStateOf(initialAlbum) }
    var genre by remember(song.id) { mutableStateOf(initialGenre) }
    var genreEdited by remember(song.id) { mutableStateOf(false) }
    LaunchedEffect(initialGenre) { if (!genreEdited) genre = initialGenre }

    val titleChanged = title.trim() != initialTitle.trim()
    val artistChanged = artist.trim() != initialArtist.trim()
    val albumChanged = album.trim() != initialAlbum.trim()
    val genreChanged = genre.trim() != initialGenre.trim()
    val changed = titleChanged || artistChanged || albumChanged || genreChanged

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.widthIn(min = 420.dp, max = 560.dp).testTag(MetadataEditorTags.DIALOG),
        title = {
            Column {
                Text(tr(R.string.edit_metadata), style = MaterialTheme.typography.titleLarge)
                Text(
                    shown.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    title, { title = it.take(SongMetadataEdit.MAX_LENGTH) },
                    modifier = Modifier.fillMaxWidth().testTag(MetadataEditorTags.TITLE),
                    label = { Text(tr(R.string.title)) }, singleLine = true,
                )
                OutlinedTextField(
                    artist, { artist = it.take(SongMetadataEdit.MAX_LENGTH) },
                    modifier = Modifier.fillMaxWidth().testTag(MetadataEditorTags.ARTIST),
                    label = { Text(tr(R.string.artist)) }, singleLine = true,
                )
                OutlinedTextField(
                    album, { album = it.take(SongMetadataEdit.MAX_LENGTH) },
                    modifier = Modifier.fillMaxWidth().testTag(MetadataEditorTags.ALBUM),
                    label = { Text(tr(R.string.album)) }, singleLine = true,
                )
                OutlinedTextField(
                    genre, { genre = it.take(SongMetadataEdit.MAX_LENGTH); genreEdited = true },
                    modifier = Modifier.fillMaxWidth().testTag(MetadataEditorTags.GENRE),
                    label = { Text(tr(R.string.genre)) },
                    placeholder = { Text(tr(R.string.genre_example)) }, singleLine = true,
                )
                Text(
                    tr(R.string.metadata_leave_blank), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (current != null) TextButton(
                    onClick = {
                        metadata.clear(listOf(song.id))
                        onMessage(tr(R.string.metadata_reset))
                        onDismiss()
                    },
                    modifier = Modifier.testTag(MetadataEditorTags.RESET),
                ) { Text(tr(R.string.reset_metadata)) }
                Spacer(Modifier.height(1.dp))
                TextButton(
                    onClick = {
                        metadata.set(
                            listOf(song.id),
                            title = title.takeIf { titleChanged },
                            artist = artist.takeIf { artistChanged },
                            album = album.takeIf { albumChanged },
                            genre = genre.takeIf { genreChanged },
                        )
                        onMessage(tr(R.string.metadata_saved))
                        onDismiss()
                    },
                    enabled = changed, modifier = Modifier.testTag(MetadataEditorTags.SAVE),
                ) { Text(tr(R.string.save)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(MetadataEditorTags.CANCEL)) { Text(tr(R.string.cancel)) }
        },
    )
}
