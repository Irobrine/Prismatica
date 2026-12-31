package desktop.scan

import com.prism.music.R
import com.prism.music.tr

/**
 * The sets of songs a scan can walk, as the phone's `MeasureScope` lists them: the listener's own songs (liked, played
 * or tagged: the songs table's Library), their downloads, the music files on this computer, and their liked songs.
 * Desktop adaptation of the phone's enum (which lives in a Compose screen file there).
 */
enum class MeasureScope {
    LIBRARY,
    DOWNLOADED,
    PHONE,
    LIKED;

    /** The set's name as the picker and the scans' rows write it. */
    val title: String
        get() = when (this) {
            LIBRARY -> tr(R.string.library)
            DOWNLOADED -> tr(R.string.downloaded)
            PHONE -> tr(R.string.d_on_this_computer)
            LIKED -> tr(R.string.liked_songs)
        }

    companion object {
        fun of(name: String): MeasureScope? = entries.firstOrNull { it.name == name }
    }
}
