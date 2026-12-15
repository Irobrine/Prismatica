package com.prism.music.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import com.prism.music.data.model.hiRes

const val EXTRA_SONG = "prism.song"
const val EXTRA_VIDEO = "prism.video"
/** The item's local-file (or no-file) choice is already made: the media source factory needn't match it again. */
const val EXTRA_LOCAL_READY = "prism.localReady"
/** I111: set on a copy the listener put in the queue (Play next, Add to queue), see [QueueEdit.queuedByListener]. */
const val EXTRA_QUEUED = "prism.queued"

/**
 * prism://audio/<id>[?video=<videoId>] – resolved to a real stream URL at load time.
 * Live streams are prism://live/<id>, resolved to their HLS manifest, which carries the picture too: their video mode
 * keeps the same URI (so switching doesn't reload the stream) and only turns the video track on.
 *
 * [localFile] is the file on the phone the song plays from, when the queue was built off the main thread ([localReady]):
 * the item then carries the file's own URI, and the factory doesn't have to match (and normalise) every song in a
 * thousand-song queue on the main thread just to add it.
 */
fun Song.toMediaItem(videoId: String? = null, localFile: Uri? = null, localReady: Boolean = false): MediaItem {
    val uri = localFile ?: if (isLive) Uri.Builder().scheme("prism").authority("live").appendPath(id).build()
    else Uri.Builder().scheme("prism").authority("audio").appendPath(id).apply {
        if (videoId != null) appendQueryParameter("video", videoId)
        // The listener's own upload (#101): asked for as their account from the start.
        if (isUpload) appendQueryParameter("upload", "1")
    }.build()
    val extras = Bundle().apply {
        putString(EXTRA_SONG, InnerTube.json.encodeToString(Song.serializer(), this@toMediaItem))
        if (videoId != null) putString(EXTRA_VIDEO, videoId)
        if (localReady) putBoolean(EXTRA_LOCAL_READY, true)
    }
    // #328: shown as the version picked to play in its place (the item itself stays the song, for history and likes).
    val shown = com.prism.music.data.SongVersions.shownOf(this)
    return MediaItem.Builder()
        .setMediaId(id)
        .setUri(uri)
        .apply { if (localFile == null) setCustomCacheKey(id) }
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(shown.title)
                .setArtist(shown.artistText)
                .setAlbumTitle(shown.album?.title)
                // The cover picked for the song or its album (#305), or a file's own (#350), through the artwork provider:
                // a car or a watch can't open Prism's files, nor Android's album art without its own permission.
                .setArtworkUri(com.prism.music.data.PlaylistCovers.artOf(this@toMediaItem).let { art ->
                    if (art != null && (art.startsWith("file:") || art.startsWith(ArtworkProvider.LOCAL_ALBUM_ART))) ArtworkProvider.contentUri(art)
                    else hiRes(art, 544)?.let(Uri::parse)
                })
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setMediaType(if (isEpisode) MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE else MediaMetadata.MEDIA_TYPE_MUSIC)
                .setExtras(extras)
                .build()
        )
        .build()
}

/**
 * The [Song] carried by a media item. The same item is read again and again (the queue is mirrored on every player event),
 * so its decoded song is kept by the text it came from: a queue of thousands is decoded once, not on every update.
 */
fun MediaItem.toSong(): Song? {
    val text = mediaMetadata.extras?.getString(EXTRA_SONG) ?: return null
    decodedSongs[text]?.let { return it.withLocalArt() }
    val song = runCatching { InnerTube.json.decodeFromString(Song.serializer(), text) }.getOrNull()?.trusted() ?: return null
    decodedSongs[text] = song
    return song.withLocalArt()
}

/** Decoded songs by their own JSON, the text a media item keeps ([toSong]). */
private val decodedSongs = java.util.concurrent.ConcurrentHashMap<String, Song>()

/**
 * A file's own cover, taken from the scan by the song's id. [trusted] drops every cover address but YouTube's, since
 * another app may have set the item: a local song's (Android's album art, or the cover read out of the file) went with
 * them, so the player and the mini player — which draw the song off its item — had none, while the lists (which draw the
 * scan's own songs) showed it. The address comes from Prism's own scan, never from the item, so nothing new is trusted.
 */
private fun Song.withLocalArt(): Song {
    if (thumbnail != null || !isLocal) return this
    val own = com.prism.music.data.local.LocalMusic.shared?.track(id)?.song?.thumbnail ?: return this
    return copy(thumbnail = own)
}

private val SONG_IMAGE_HOSTS = listOf("ytimg.com", "ggpht.com", "googleusercontent.com", "gstatic.com")

/**
 * A song a controller sent, with anything that could reach somewhere else taken out. An app that isn't Prism can set a
 * media item: a made-up id or a cover address of its own would otherwise be fetched or played as if it were the library's.
 */
internal fun Song.trusted(): Song? {
    if (id.isEmpty() || id.length > 200 || id.contains('/') || id.contains('\\') || id.any { it.code < 0x20 }) return null
    val safeThumb = thumbnail?.takeIf { url ->
        url.startsWith("https://") && runCatching { Uri.parse(url).host?.lowercase() }.getOrNull()?.let { h ->
            SONG_IMAGE_HOSTS.any { d -> h == d || h.endsWith(".$d") }
        } == true
    }
    return if (safeThumb == thumbnail) this else copy(thumbnail = safeThumb)
}

val MediaItem.videoModeId: String? get() = mediaMetadata.extras?.getString(EXTRA_VIDEO)

/**
 * The id of the sound this item plays, as the normalizer knows it: the music video's while watching it, else the song's.
 * It names the item's sound for [NormalizerProcessor]'s per-song gain (D62), not the loudness figure used: since 1.1.3
 * that's the form's ([Loudness.formId], which also follows the version picked for a song).
 */
val MediaItem.audioId: String get() = videoModeId ?: mediaId

/** I111: this item is a copy the listener put in the queue. */
val MediaItem.queuedMark: Boolean get() = mediaMetadata.extras?.getBoolean(EXTRA_QUEUED) == true

/** I111: the item with its queued mark set or taken off (the key stays, so a replacement knows it was meant). */
fun MediaItem.withQueuedMark(on: Boolean): MediaItem {
    val extras = Bundle(mediaMetadata.extras ?: Bundle()).apply { putBoolean(EXTRA_QUEUED, on) }
    return buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setExtras(extras).build()).build()
}

/**
 * I111: which of the queue's indices the listener lined up ([queued]: their song ids), judged among [ahead], the indices
 * still to come.
 */
fun androidx.media3.common.Player.queuedTest(queued: Set<String>, ahead: Collection<Int>): (Int) -> Boolean {
    val marked = ahead.map { getMediaItemAt(it) }.filter { it.queuedMark }.mapTo(HashSet()) { it.mediaId }
    return { i -> getMediaItemAt(i).let { QueueEdit.queuedByListener(it.mediaId, it.queuedMark, queued, marked) } }
}

/**
 * I111: an added copy of song [id] is still to come after the one playing (in play order, shuffled or not). When the
 * song starts playing, from the list's copy or from one of two added, it stays in "Next in queue" while one is.
 */
fun androidx.media3.common.Player.addedCopyComing(id: String): Boolean {
    val t = currentTimeline
    var i = currentMediaItemIndex
    if (i !in 0 until t.windowCount) return false
    repeat(t.windowCount) {
        i = t.getNextWindowIndex(i, androidx.media3.common.Player.REPEAT_MODE_OFF, shuffleModeEnabled)
        if (i == androidx.media3.common.C.INDEX_UNSET) return false
        if (getMediaItemAt(i).let { it.mediaId == id && it.queuedMark }) return true
    }
    return false
}
