package com.prism.music

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.SongVersions
import com.prism.music.data.VideoListSongs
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
 * With "Songs, not videos" → Everywhere, a music video "Update music videos" found a song for shows as that song in
 * lists (a playlist, a library): its title, artists, album, cover and length, as a picked version shows its own (#328).
 * The row keeps its own id, so likes, downloads and the playlist's own entry stay the video's. Nothing but that walk
 * puts a pair in [VideoListSongs], so a song found while scrolling never changes a list by itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class VideoSongListTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = context.getSharedPreferences("video_list_test", Context.MODE_PRIVATE)
    private val video = Song(
        "vid", "Feel Good Inc. (Official Video)", listOf(ArtistRef("Gorillaz")), AlbumRef("Demon Days (Deluxe)"),
        durationSec = 250, thumbnail = "video.jpg", isVideo = true,
    )
    private val song = Song(
        "song", "Feel Good Inc.", listOf(ArtistRef("Gorillaz"), ArtistRef("De La Soul")), AlbumRef("Demon Days", "MPREb_1"),
        durationSec = 222, thumbnail = "song.jpg", explicit = true,
    )

    private lateinit var list: VideoListSongs

    private fun fresh(): SongVersions {
        context.getSharedPreferences("video_list_songs", Context.MODE_PRIVATE).edit().clear().commit()
        prefs.edit().clear().commit()
        list = VideoListSongs(context)
        return SongVersions(prefs)
    }

    @Test fun everywhereShowsTheVideoAsItsSong() {
        val v = fresh()
        v.setVideosAsSongs(true)
        list.put(video.id, song)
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
        list.put(video.id, song)
        assertEquals(video, v.listShown(video))
        v.setVideosAsSongs(true)
        assertEquals("the setting turns it on at once", song.title, v.listShown(video).title)
        v.setVideosAsSongs(false)
        assertEquals(video, v.listShown(video))
    }

    @Test fun aVideoNoUpdateShowedStaysItself() {
        val v = fresh()
        v.setVideosAsSongs(true)
        assertEquals(video, v.listShown(video))
    }

    @Test fun aLiveSetOrAPodcastIsNeverASong() {
        val v = fresh()
        v.setVideosAsSongs(true)
        listOf(video.copy(isLive = true), video.copy(isEpisode = true)).forEach { other ->
            list.put(other.id, song)
            assertEquals(other, v.listShown(other))
        }
    }

    @Test fun theVersionTheListenerPickedWins() {
        val v = fresh()
        v.setVideosAsSongs(true)
        list.put(video.id, song)
        val take = Song("take", "Feel Good Inc. (live take)")
        v.set(video.id, SongVersions.Pick(take.id, "Live take", take))
        assertEquals("still a video, as they picked it", video.id, v.listShown(video).id)
        assertEquals("Feel Good Inc. (live take)", v.listShown(video).title)
        v.set(video.id, null)
        assertEquals(song.title, v.listShown(video).title)
    }

    @Test fun lyricsModeReadsTheSamePairsTheListsShow() {
        val v = fresh()
        list.put(video.id, song)
        assertEquals("shown as a video: no pair", emptyMap<String, String>(), v.listPairs())
        v.setVideosAsSongs(true)
        assertEquals(mapOf(video.id to song.id), v.listPairs())
        val take = Song("take", "Feel Good Inc. (live take)")
        v.set(video.id, SongVersions.Pick(take.id, "Live take", take))
        assertEquals("a picked version shows instead", emptyMap<String, String>(), v.listPairs())
        v.set(video.id, null)
        assertEquals(mapOf(video.id to song.id), v.listPairs())
        // Paired again with another song: as many pairs, but a change lyrics mode sees.
        val before = list.changes
        list.put(video.id, song.copy(id = "other"))
        assertEquals(1, list.count())
        assertTrue(list.changes > before)
        assertEquals(mapOf(video.id to "other"), v.listPairs())
    }

    @Test fun anUpdateIsKeptForTheNextStart() {
        fresh()
        list.put(video.id, song)
        // A second start reads the pairs back, so the lists don't need the walk again.
        list = VideoListSongs(context)
        assertEquals(1, list.count())
        assertEquals(song, list.of(video.id))
        list.clear()
        assertEquals(0, list.count())
        assertEquals(null, list.of(video.id))
    }

    @Test fun theListsAskTheOneTheAppSetUp() {
        val v = fresh()
        v.setVideosAsSongs(true)
        list.put(video.id, song)
        assertEquals(song.title, video.listShown.title)
        assertEquals("a song is its own row", song, SongVersions.listShownOf(song))
    }
}
