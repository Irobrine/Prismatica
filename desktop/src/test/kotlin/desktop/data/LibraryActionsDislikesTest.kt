package desktop.data

import android.content.FilePrefs
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** "Not for me" through the library actions: local store, unlike, smart-download callback, YouTube dislike. */
class LibraryActionsDislikesTest {
    private class RecordingRemote : LibraryRemote {
        val likes = mutableListOf<Pair<String, Boolean>>()
        val dislikes = mutableListOf<Pair<String, Boolean>>()
        override suspend fun like(videoId: String, liked: Boolean) { likes += videoId to liked }
        override suspend fun dislike(videoId: String, disliked: Boolean) { dislikes += videoId to disliked }
        override suspend fun addToPlaylist(playlistId: String, videoId: String) = true
        override suspend fun createPlaylist(title: String, videoIds: List<String>, description: String): String? = "PL_1"
        override suspend fun editPlaylist(playlistId: String, title: String) {}
        override suspend fun removeFromPlaylist(playlistId: String, videoId: String, setVideoId: String?) {}
        override suspend fun deletePlaylist(playlistId: String) {}
    }

    private val song1 = Song("vid_1", "Signal Drift", listOf(ArtistRef("Lumen Bay")), durationSec = 204)
    private val song2 = Song("vid_2", "Night Harbor", listOf(ArtistRef("Coastline")), durationSec = 188)
    private val local = Song("local:1", "My File", listOf(ArtistRef("Someone")), durationSec = 190)

    @Test
    fun fakeLibraryActionsKeepDislikesForUiTests() = runBlocking {
        val fake = FakeLibraryActions(initialLikedIds = setOf(song1.id), initialDislikedIds = setOf(song2.id))
        assertEquals(setOf(song2.id), fake.dislikedIds.value)
        assertTrue(fake.setDisliked(song1, true) is LibraryActionResult.Done)
        assertTrue(song1.id in fake.dislikedIds.value)
        assertEquals(song1.id to true, fake.dislikeCalls.last())
        assertFalse("disliking a liked song unlikes it in the fake too", song1.id in fake.likedIds.value)
        fake.setDisliked(song1, false)
        assertFalse(song1.id in fake.dislikedIds.value)
        fake.setExternalDislikedIds(setOf(song2.id))
        assertEquals(setOf(song2.id), fake.dislikedIds.value)
    }

    @Test
    fun dislikingKeepsThePreferenceUnlikesTellsYouTubeAndRemovesSmartDownload() = runBlocking {
        val dir = Files.createTempDirectory(DesktopPaths.dataDir.toPath(), "dislikes-actions-").toFile()
        val db = DesktopDatabase.open(File(dir, "prism.db"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = Dislikes(FilePrefs(File(File(dir, "prefs"), "dislikes.json")))
            val remote = RecordingRemote()
            val removed = mutableListOf<String>()
            var signedIn = false
            val actions = YouTubeLibraryActions(
                remote, db, isSignedIn = { signedIn }, scope = scope, now = { 10_000L },
                waitingFile = File(dir, "like-waiting.json"), dislikes = store,
                removeSmartDownload = { removed += it.id },
            )
            // A liked song (kept locally while signed out so no remote like is sent yet).
            actions.setLiked(song1, true)
            assertTrue(db.db.songs().get(song1.id)?.liked == true)
            signedIn = true

            assertEquals(LibraryActionResult.Done(), actions.setDisliked(song1, true))
            assertTrue("kept in the phone's dislikes store", store.isDisliked(song1.id))
            assertEquals(setOf(song1.id), actions.dislikedIds.value)
            assertFalse("disliking unlikes the song", db.db.songs().get(song1.id)?.liked == true)
            assertEquals("unlike sent to the account", listOf(song1.id to false), remote.likes)
            assertEquals("smart download callback ran", listOf(song1.id), removed)
            assertEquals("YouTube Music told", listOf(song1.id to true), remote.dislikes)

            // Taking it back tells YouTube again and does not run the remove callback.
            assertEquals(LibraryActionResult.Done(), actions.setDisliked(song1, false))
            assertFalse(store.isDisliked(song1.id))
            assertEquals(listOf(song1.id to true, song1.id to false), remote.dislikes)
            assertEquals(listOf(song1.id), removed)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun signedOutOrLocalSongsKeepTheLocalDislikeWithoutCallingYouTube() = runBlocking {
        val dir = Files.createTempDirectory(DesktopPaths.dataDir.toPath(), "dislikes-actions-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = Dislikes(FilePrefs(File(File(dir, "prefs"), "dislikes.json")))
            val remote = RecordingRemote()
            val actions = YouTubeLibraryActions(
                remote, null, isSignedIn = { false }, scope = scope, now = { 10_000L },
                waitingFile = File(dir, "like-waiting.json"), dislikes = store,
            )
            assertEquals(LibraryActionResult.Done(), actions.setDisliked(song2, true))
            assertTrue(store.isDisliked(song2.id))
            assertTrue("signed out: nothing sent", remote.dislikes.isEmpty())

            var signedIn = true
            val signed = YouTubeLibraryActions(
                remote, null, isSignedIn = { signedIn }, scope = scope, now = { 10_000L },
                waitingFile = File(dir, "like-waiting.json"), dislikes = store,
            )
            assertEquals(LibraryActionResult.Done(), signed.setDisliked(local, true))
            assertTrue(store.isDisliked(local.id))
            assertTrue("a file on this computer is Prism-only", remote.dislikes.isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
