package desktop.scan

import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr

/**
 * The catalogues a video walk can run over, as "Measure songs now" lists the sets of songs it can walk: the Library,
 * downloaded items, this computer's own files, and Liked songs. Each gives its music videos now, so the picker can say
 * how many each holds and the walk runs over exactly that set.
 *
 * Desktop adaptation of the phone's `VideoScope`: the sets come from [ScanWorld] instead of the phone's container.
 * The desktop downloads are audio-only, so DOWNLOADED has only a music video whose song happens to have come down;
 * PHONE is empty by the same rule as the phone (a local file has no YouTube video to match: `!isLocal` is filtered out).
 */
enum class VideoScope {
    LIBRARY,
    DOWNLOADED,
    PHONE,
    LIKED;

    val title: String
        get() = when (this) {
            LIBRARY -> tr(R.string.library)
            DOWNLOADED -> tr(R.string.downloaded)
            PHONE -> tr(R.string.d_on_this_computer)
            LIKED -> tr(R.string.liked_songs)
        }

    /** The music videos of this catalogue now. */
    suspend fun videos(world: ScanWorld): List<Song> {
        val all = when (this) {
            // The whole Library, liked/played/tagged songs: the desktop's catalogue of the listener's own songs.
            LIBRARY -> world.songs(MeasureScope.LIBRARY)
            // The Library's music videos that are downloaded here (desktop downloads are audio only: effectively empty
            // until a video itself is downloaded).
            DOWNLOADED -> world.songs(MeasureScope.DOWNLOADED).filter { it.isVideo }
            PHONE -> world.songs(MeasureScope.PHONE)
            LIKED -> world.songs(MeasureScope.LIKED)
        }
        return all.filter { it.isVideo && !it.isLive && !it.isEpisode && !it.isLocal && !it.isRss }.distinctBy { it.id }
    }
}
