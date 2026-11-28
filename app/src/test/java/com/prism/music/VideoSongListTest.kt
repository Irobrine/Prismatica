package com.prism.music

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.SongVersions
import com.prism.music.data.listShown
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * With "Songs, not videos" → Everywhere, a music video the player found a song for shows as that song in lists (a
 * playlist, a library): its title, artists, album, cover and length, as a picked version shows its own (#328). The row
 * keeps its own id, so likes, downloads and the playlist's own entry stay the video's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class VideoSongListTest {
    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("video_list_test", Context.MODE_PRIVATE)
    private val video = Song(
        "vid", "Feel Good Inc. (Official Video)", listOf(ArtistRef("Gorillaz")), AlbumRef("Demon Days (Deluxe)"),
        durationSec = 250, thumbnail = "video.jpg", isVideo = true,
    )
    private val song = Song(
        "song", "Feel Good Inc.", listOf(ArtistRef("Gorillaz"), ArtistRef("De La Soul")), AlbumRef("Demon Days", "MPREb_1"),
        durationSec = 222, thumbnail = "song.jpg", explicit = true,
    )

    private fun fresh(): SongVersions {
        prefs.edit().clear().commit()
        return SongVersions(prefs)
    }

    @Test fun everywhereShowsTheVideoAsItsSong() {
        val v = fresh()
        v.setVideosAsSongs(true)
        v.noteVideoSong(video.id, song)
        val shown = v.listShown(video)
        assertEquals("the row stays the video's own entry", video.id, shown.id)
        assertEquals("Feel Good Inc.", shown.title)
        assertEquals("Gorillaz, De La Soul", shown.artistText)
        assertEquals("Demon Days", shown.album?.title)
        assertEquals("its album, to open from the row", "MPREb_1", shown.album?.id)
        assertEquals(222, shown.durationSec)
        assertEquals("song.jpg", shown.thumbnail)
        assertTrue("the song's explicit mark", shown.explicit)
        assertFalse("shown as a song, not a video", shown.isVideo)
    }

    @Test fun withoutEverywhereTheVideoStaysAVideo() {
        val v = fresh()
        v.noteVideoSong(video.id, song)
        assertEquals(video, v.listShown(video))
        v.setVideosAsSongs(true)
        assertEquals("the setting turns it on at once", song.title, v.listShown(video).title)
        v.setVideosAsSongs(false)
        assertEquals(video, v.listShown(video))
    }

    @Test fun aVideoWithNoSongFoundStaysItself() {
        val v = fresh()
        v.setVideosAsSongs(true)
        assertEquals(video, v.listShown(video))
    }

    @Test fun aLiveSetOrAPodcastIsNeverASong() {
        val v = fresh()
        v.setVideosAsSongs(true)
        listOf(video.copy(isLive = true), video.copy(isEpisode = true)).forEach { other ->
            v.noteVideoSong(other.id, song)
            assertEquals(other, v.listShown(other))
        }
    }

    @Test fun theVersionTheListenerPickedWins() {
        val v = fresh()
        v.setVideosAsSongs(true)
        v.noteVideoSong(video.id, song)
        val take = Song("take", "Feel Good Inc. (live take)")
        v.set(video.id, SongVersions.Pick(take.id, "Live take", take))
        assertEquals("still a video, as they picked it", video.id, v.listShown(video).id)
        assertEquals("Feel Good Inc. (live take)", v.listShown(video).title)
        v.set(video.id, null)
        assertEquals(song.title, v.listShown(video).title)
    }

    @Test fun theListsAskTheOneTheAppSetUp() {
        val v = fresh()
        v.setVideosAsSongs(true)
        v.noteVideoSong(video.id, song)
        assertEquals(song.title, video.listShown.title)
        assertEquals("a song is its own row", song, SongVersions.listShownOf(song))
    }
}
