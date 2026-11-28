package com.prism.music.data

import androidx.media3.exoplayer.offline.Download
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.download.forRow
import com.prism.music.data.model.Song
import com.prism.music.tr

/**
 * The catalogues a video walk can run over, as "Measure songs now" lists the sets of songs it can walk: the Library,
 * downloaded items, the phone's own files, and Liked songs. Each gives its music videos now, so the picker can say how
 * many each holds and the walk runs over exactly that set.
 *
 * The Library is the one Library → Songs shows: liked songs and the playlists picked under "From" (their copies on the
 * phone), once each — so those playlists' videos are updated too.
 */
enum class VideoScope(val title: String) {
    LIBRARY(tr(R.string.library)),
    DOWNLOADED(tr(R.string.downloaded)),
    PHONE(tr(R.string.on_this_phone)),
    LIKED(tr(R.string.liked_songs)),
    ;

    /** The music videos of this catalogue now. */
    suspend fun videos(c: AppContainer): List<Song> {
        val all = when (this) {
            // The whole Library → Songs, exactly as that tab builds it (liked, the playlists picked there, the phone's files).
            LIBRARY -> c.librarySongs(SongsFrom.decode(c.library.sortOf(SongsFrom.KEY)))
            // The Library's music videos that are here offline: their own download, or the song lists show for them.
            DOWNLOADED -> {
                val done = c.downloadState.value
                val standIns = c.downloadStandIns.value
                val saved = c.videoState.value
                c.librarySongs(SongsFrom.decode(c.library.sortOf(SongsFrom.KEY))).filter { s ->
                    done.forRow(s.id, standIns)?.state == Download.STATE_COMPLETED || saved[s.id]?.state == Download.STATE_COMPLETED
                }
            }
            PHONE -> c.localMusic.tracks.value.map { it.song }
            LIKED -> c.library.likedShown.value
        }
        return all.filter { it.isVideo && !it.isLive && !it.isEpisode && !it.isLocal && !it.isRss }.distinctBy { it.id }
    }
}
