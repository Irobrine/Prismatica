package desktop.data

import kotlinx.serialization.Serializable

/**
 * An artist the listener starred, matching the phone's `com.prism.music.data.FavoriteArtist` field for field so
 * `artist_prefs` JSON and sync/backups carry it between the two as they are (id, name, thumbnail?, at).
 */
@Serializable
data class FavoriteArtist(val id: String, val name: String, val thumbnail: String? = null, val at: Long = 0)
