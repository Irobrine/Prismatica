package desktop.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.ShareLinks
import com.prism.music.data.model.Song
import com.prism.music.data.model.songCount
import com.prism.music.tr
import com.prism.music.ui.theme.LocalAppSettings

/** Something to share on the desktop: a song, album, playlist, mix, tag or one of Prism's own lists. */
data class ShareTarget(
    val title: String,
    val subtitle: String,
    /** "Song", "Album", "Playlist", "Artist"… shown over the title. */
    val kind: String,
    val art: String?,
    /** The music.youtube.com link; null for lists that only exist in Prism (Liked songs, Downloads, Prism playlists, tags). */
    val url: String?,
    val round: Boolean = false,
    /** For lists without a link: shared as a track list instead. */
    val songs: List<Song> = emptyList(),
    /** An owned playlist's id and visibility, so a private one can be made shareable from here. */
    val playlistId: String? = null,
    val privacy: String? = null,
)

/** The link as sent: YouTube Music's, or YouTube's when "Links you share" asks for it ([youtubeLinks]). */
fun shareLink(target: ShareTarget, youtubeLinks: Boolean): String? =
    target.url?.let { if (youtubeLinks) ShareLinks.asYouTube(it) else it }

/** The plain-text track list used when a collection has no link to copy (the phone's ShareSheet.trackList). */
fun trackListText(
    target: ShareTarget,
    andMore: (Int) -> String = { tr(R.string.and_more, it) },
): String = buildString {
    append(target.title)
    if (target.subtitle.isNotBlank()) append(" · ").append(target.subtitle)
    append('\n')
    target.songs.take(50).forEachIndexed { i, s -> append("${i + 1}. ${s.title} — ${s.artistText}\n") }
    if (target.songs.size > 50) append(andMore(target.songs.size - 50))
}.trim()

/** The kinds of collection a share target can be made for (the phone's CollectionType shareTarget mapping). */
enum class ShareCollectionType { ALBUM, PLAYLIST, LIKED, DOWNLOADS, MIX, PRISM, TAG }

/**
 * Builds a [ShareTarget] with the phone's rules: music.youtube.com links from [ShareLinks] for albums and YouTube
 * playlists, no link (track list instead) for Prism's own lists, tags, liked songs, downloads and mixes.
 */
fun collectionShareTarget(
    type: ShareCollectionType,
    id: String,
    title: String,
    subtitle: String = "",
    artists: List<String> = emptyList(),
    releaseKind: String? = null,
    art: String? = null,
    owned: Boolean = false,
    privacy: String? = null,
    songs: List<Song> = emptyList(),
): ShareTarget = when (type) {
    ShareCollectionType.ALBUM -> ShareTarget(
        title,
        artists.joinToString(", ").ifBlank { subtitle },
        releaseKind ?: tr(R.string.album),
        art,
        ShareLinks.album(id),
    )
    ShareCollectionType.PLAYLIST -> ShareTarget(
        title,
        subtitle.removePrefix("Playlist • "),
        tr(R.string.playlist),
        art,
        ShareLinks.playlist(id),
        playlistId = id.takeIf { owned },
        privacy = privacy.takeIf { owned },
    )
    ShareCollectionType.LIKED -> ShareTarget(
        tr(R.string.liked_songs),
        songCount(songs.size),
        tr(R.string.playlist),
        art,
        null,
        songs = songs,
    )
    ShareCollectionType.DOWNLOADS -> ShareTarget(
        tr(R.string.downloads),
        songCount(songs.size),
        tr(R.string.playlist),
        art,
        null,
        songs = songs,
    )
    ShareCollectionType.MIX -> ShareTarget(title, subtitle, tr(R.string.mix_2), art, null, songs = songs)
    ShareCollectionType.PRISM, ShareCollectionType.TAG -> ShareTarget(
        title,
        songCount(songs.size),
        tr(R.string.playlist),
        art,
        null,
        songs = songs,
    )
}

/**
 * Desktop Share dialog: the link to copy (or the track list when the list only exists in Prism), respecting
 * Settings → Accounts & sharing → "Links you share" (`share_youtube_links`). No Android intents or image story card.
 */
@Composable
fun ShareDialog(
    target: ShareTarget,
    onDismiss: () -> Unit,
    copyText: (String) -> Unit = SongLinks::toClipboard,
) {
    val youtubeLinks = LocalAppSettings.current.shareYoutubeLinks
    val link = shareLink(target, youtubeLinks)
    val tracks = trackListText(target)
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("share_dialog"),
        title = { Text(tr(R.string.share), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(target.title, style = MaterialTheme.typography.titleMedium)
                if (target.subtitle.isNotBlank()) {
                    Text(
                        target.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (link != null) {
                    Text(
                        link,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("share_link_text"),
                    )
                } else {
                    Text(
                        tr(R.string.lives_in_prism_so_there_s, target.title),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("share_no_link_text"),
                    )
                }
                if (target.songs.isNotEmpty()) {
                    Text(
                        com.prism.music.trp(R.plurals.n_songs, target.songs.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp).testTag("share_song_count"),
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (link != null) {
                    TextButton(
                        onClick = { copyText(link) },
                        modifier = Modifier.testTag("share_copy_link"),
                    ) { Text(tr(R.string.copy_link)) }
                }
                if (target.songs.isNotEmpty()) {
                    TextButton(
                        onClick = { copyText(tracks) },
                        modifier = Modifier.testTag("share_copy_tracks"),
                    ) { Text(tr(R.string.track_list)) }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("share_close")) {
                Text(tr(R.string.close))
            }
        },
    )
}
