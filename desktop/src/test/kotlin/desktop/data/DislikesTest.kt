package desktop.data

import android.content.FilePrefs
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The desktop's "Not for me" store: the phone's `dislikes` prefs shape, reload, and reloadAll. */
class DislikesTest {
    private fun song(id: String) = Song(id, "Made-up $id", listOf(ArtistRef("Band $id", "UC-$id")), durationSec = 200)

    private fun newDir(): File = Files.createTempDirectory(DesktopPaths.dataDir.toPath(), "dislikes-").toFile()

    private fun prefsFile(dir: File) = File(File(dir, "prefs"), "dislikes.json")

    @Test
    fun setDislikedPersistsUnderThePhonesIdsSetAndReloads() {
        val dir = newDir()
        val file = prefsFile(dir)
        val prefs = FilePrefs(file)
        val store = Dislikes(prefs)
        assertTrue(store.dislikedIds.value.isEmpty())

        store.setDisliked(song("vid_1"), true)
        assertTrue(store.isDisliked("vid_1"))
        assertEquals(setOf("vid_1"), store.dislikedIds.value)
        // The phone keeps "dislikes" -> set "ids": FilePrefs stores a JSON list under that key.
        assertEquals(setOf("vid_1"), FilePrefs(file).getStringSet(Dislikes.KEY, emptySet()))
        assertTrue("written as the phone's key name", file.readText().contains("\"${Dislikes.KEY}\""))

        // Another run reads the file; sync writing other devices' ids through the shared FilePrefs is picked up by reloadAll.
        val reopened = Dislikes(FilePrefs(file))
        assertTrue(reopened.isDisliked("vid_1"))
        val other = Dislikes(prefs)
        assertFalse(other.isDisliked("vid_2"))
        prefs.edit().putStringSet(Dislikes.KEY, setOf("vid_1", "vid_2", " ")).apply()
        assertFalse("in-memory until reload", other.isDisliked("vid_2"))
        Dislikes.reloadAll()
        assertTrue(store.isDisliked("vid_2"))
        assertTrue(other.isDisliked("vid_2"))
        assertEquals("blank ids ignored", setOf("vid_1", "vid_2"), other.dislikedIds.value)

        store.setDisliked(song("vid_1"), false)
        assertFalse(store.isDisliked("vid_1"))
        assertTrue(store.isDisliked("vid_2"))
        val persisted = FilePrefs(file).getStringSet(Dislikes.KEY, emptySet())
        assertEquals(setOf("vid_2"), persisted)

        // Putting back an id that isn't there does not write or signal.
        val before = file.readText()
        store.setDisliked(song("vid_3"), false)
        assertEquals(before, file.readText())
    }

    @Test
    fun blankSongIdsAreIgnored() {
        val store = Dislikes(FilePrefs(prefsFile(newDir())))
        store.setDisliked(song(""), true)
        assertTrue(store.dislikedIds.value.isEmpty())
    }
}
