package desktop.offline

import desktop.player.TestMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Local files skip folders: path canonicalizing, descendant logic, the folder tree and filtered local tracks. */
class LocalLibrarySkipTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opened = ArrayList<AutoCloseable>()

    @After fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private fun tone(name: String) = TestMedia.file(
        name, "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=3", "-ac", "2",
        "-metadata", "title=Made-up Tune", "-metadata", "artist=Nobody Real", "-metadata", "album=Imaginary Album",
        "-c:a", "libmp3lame", "-b:a", "128k",
    )

    private fun waitFor(ms: Long = 15_000, ok: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (ok()) return true; Thread.sleep(40) }
        return ok()
    }

    @Test fun windowsPathsCanonicalizeAndSkipDescendantsOnly() {
        assertEquals("C:/Music/Album/", LocalLibrary.folderOf("C:\\Music\\Album\\song.mp3"))
        assertTrue(LocalLibrary.folderOf("c:/music/album/song.mp3").equals("C:/Music/Album/", ignoreCase = true))
        assertEquals("", LocalLibrary.folderOf("C:\\song.mp3"))
        assertEquals("", LocalLibrary.folderOf("song.mp3"))

        assertTrue(LocalLibrary.isSkipped("C:/Music/Old/Sub/", setOf("c:\\music\\old")))
        assertTrue(LocalLibrary.isSkipped("C:/Music/Old/", setOf("C:/Music/Old/")))
        assertFalse("a sibling with a shared name prefix isn't inside the skipped folder", LocalLibrary.isSkipped("C:/Music/Older/", setOf("C:/Music/Old")))
        assertFalse("the top of a drive can't be skipped", LocalLibrary.isSkipped("", setOf("C:/Music")))
    }

    @Test fun folderRowsBuildATreeWithTotalsSkipsAndDisabledDescendants() {
        val counts = mapOf(
            "C:\\Music\\Rock" to 2,
            "C:\\Music\\Jazz" to 1,
            "C:\\Music" to 1,
            "C:\\Music\\Old\\Album" to 1,
        )
        val skips = setOf("c:/music/jazz", "C:\\Music\\Old", "C:\\Gone")
        val rows = LocalLibrary.folderRows(counts, skips)
        val byPath = rows.associateBy { it.path }

        val music = byPath.getValue("C:/Music/")
        assertEquals(5, music.songs)
        assertEquals(0, music.depth)
        assertEquals("C: Music", music.name)
        assertFalse(music.skipped)

        val rock = byPath.getValue("C:/Music/Rock/")
        assertEquals(2, rock.songs)
        assertEquals(1, rock.depth)
        assertEquals("Rock", rock.name)
        assertFalse(rock.skipped)

        val jazz = byPath.getValue("C:/Music/Jazz/")
        assertEquals(1, jazz.songs)
        assertTrue("case-insensitive skip", jazz.skipped)
        assertFalse(jazz.parentSkipped)

        val old = byPath.getValue("C:/Music/Old/")
        assertEquals(1, old.songs)
        assertTrue(old.skipped)
        assertFalse(old.parentSkipped)

        val album = byPath.getValue("C:/Music/Old/Album/")
        assertEquals(1, album.songs)
        assertEquals(2, album.depth)
        assertTrue(album.skipped)
        assertTrue("under a skipped parent", album.parentSkipped)

        val gone = byPath.getValue("C:/Gone/")
        assertEquals(0, gone.songs)
        assertTrue(gone.skipped)
        assertFalse(gone.parentSkipped)
    }

    @Test fun localLibraryScansAllAndFiltersSkippedFolders() {
        val music = tmp.newFolder("music")
        val keep = File(music, "Keep").apply { mkdirs() }
        val skipDir = File(music, "Skip").apply { mkdirs() }
        tone("keep.mp3").copyTo(File(keep, "keep.mp3"), overwrite = true)
        tone("skip.mp3").copyTo(File(skipDir, "skip.mp3"), overwrite = true)

        var skips = setOf(skipDir.path)
        val data = tmp.newFolder("data")
        val lib = LocalLibrary(data, scope, watch = false, skipFolders = { skips }).also { opened += it }
        lib.addFolder(music)
        assertTrue(waitFor { lib.allTracks.value.size == 2 && !lib.scanning.value })

        assertEquals("allTracks keeps the skipped folder's file too", 2, lib.allTracks.value.size)
        assertEquals(listOf("keep.mp3"), lib.tracks.value.map { File(it.path).name })
        val counts = lib.folderCounts.value
        assertTrue("kept folder count", counts.keys.any { it.equals(LocalLibrary.folderKey(keep.path), ignoreCase = true) })
        assertTrue("skipped folder count", counts.keys.any { it.equals(LocalLibrary.folderKey(skipDir.path), ignoreCase = true) })
        assertEquals(1, counts[counts.keys.first { it.equals(LocalLibrary.folderKey(skipDir.path), ignoreCase = true) }])

        // Untick the folder: a rescan shows both.
        skips = emptySet()
        lib.scan()
        assertTrue(waitFor { lib.tracks.value.size == 2 })
        assertEquals(2, lib.tracks.value.size)
    }
}
