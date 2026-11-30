package com.prism.music

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import com.prism.music.data.model.Song
import com.prism.music.download.alsoGetSong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * "Also download each music video's song" (Settings → Scans → Music videos): a music video downloaded as itself brings its
 * song down too, with the switch on — not a song already in Downloads in any state, not one the listener deleted (until
 * they download it again), not one marked to skip. The walk of "Update music videos" asks [alsoDownloadSong] for each
 * video it matches; here it is asked directly, since the walk's match needs YouTube.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VideoSongDownloadTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    private val video = Song("tst_vsd_video", "A music video", isVideo = true)

    @Before fun emptyStore() = runBlocking { c.settings.editNow { it.clear() } }

    // ------------------------------------------------------------------ The rule

    @Test fun onlyWithTheSwitchOnForAVideoKeptAsItself() {
        assertTrue(alsoGetSong(on = true, videoKeptAsItself = true, songState = null, removedByYou = false, skipped = false))
        assertFalse("off, as Prism comes", alsoGetSong(on = false, videoKeptAsItself = true, songState = null, removedByYou = false, skipped = false))
        assertFalse("a video kept as its song's stand-in is the song", alsoGetSong(on = true, videoKeptAsItself = false, songState = null, removedByYou = false, skipped = false))
    }

    @Test fun aSongInDownloadsInAnyStateIsLeftAsItIs() {
        for (state in listOf(Download.STATE_COMPLETED, Download.STATE_QUEUED, Download.STATE_DOWNLOADING, Download.STATE_FAILED, Download.STATE_STOPPED, Download.STATE_REMOVING)) {
            assertFalse("state $state", alsoGetSong(on = true, videoKeptAsItself = true, songState = state, removedByYou = false, skipped = false))
        }
    }

    @Test fun aSongDeletedOrSkippedStaysAway() {
        assertFalse(alsoGetSong(on = true, videoKeptAsItself = true, songState = null, removedByYou = true, skipped = false))
        assertFalse(alsoGetSong(on = true, videoKeptAsItself = true, songState = null, removedByYou = false, skipped = true))
    }

    // ------------------------------------------------------------------ The download list

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun until(what: String, check: () -> Boolean) {
        repeat(200) {
            idle()
            if (check()) return
            Thread.sleep(25)
        }
        throw AssertionError("never: $what")
    }

    private fun inDownloads(id: String): Download? = c.downloads.manager.downloadIndex.getDownload(id)

    /** What the manager has been asked by now: what's been posted to it, and a little time for its own thread. */
    private fun settle() {
        repeat(10) { idle(); Thread.sleep(30) }
    }

    private fun switchOn() {
        c.settings.setDownloadVideoSongs(true)
        until("the switch is stored") { c.settings.current.behavior.downloadVideoSongs }
    }

    @Test fun offNothingIsQueued() {
        val song = Song("tst_vsd_off", "Its song")
        c.downloads.alsoDownloadSong(video, song, requested = true)
        settle()
        assertNull(inDownloads(song.id))
    }

    @Test fun onTheSongOfAVideoDownloadingAsItselfIsQueued() {
        switchOn()
        val song = Song("tst_vsd_on", "Its song")
        // The walk's case, with the video not downloaded: nothing.
        c.downloads.alsoDownloadSong(video, song)
        settle()
        assertNull("a video that isn't downloaded brings nothing", inDownloads(song.id))
        // Asked for as itself: its song comes too.
        c.downloads.alsoDownloadSong(video, song, requested = true)
        until("the song is in the download list") { inDownloads(song.id) != null }
        assertNotNull(inDownloads(song.id))
    }

    @Test fun aSongTheListenerDeletedIsNotFetchedBackUntilTheyDownloadItAgain() {
        switchOn()
        val song = Song("tst_vsd_deleted", "Its song")
        c.downloads.remove(song.id)
        val removed = RuntimeEnvironment.getApplication().getSharedPreferences("download_removed_by_you", Context.MODE_PRIVATE)
        assertTrue(removed.contains(song.id))
        c.downloads.alsoDownloadSong(video, song, requested = true)
        settle()
        assertNull(inDownloads(song.id))
        // Downloaded by the listener again: wanted after all.
        c.downloads.download(song)
        assertFalse(removed.contains(song.id))
    }

    @Test fun aSongMarkedToSkipIsNotQueued() {
        switchOn()
        val song = Song("tst_vsd_skip", "Its song")
        c.downloadSkips.set(song.id, true)
        c.downloads.alsoDownloadSong(video, song, requested = true)
        settle()
        assertNull(inDownloads(song.id))
    }
}
