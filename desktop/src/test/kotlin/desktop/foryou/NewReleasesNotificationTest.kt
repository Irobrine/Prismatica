package desktop.foryou

import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.Shelf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** New-releases notifications: first looks stay quiet, starred artists announce once, and old files migrate silently. */
class NewReleasesNotificationTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_700_000_000_000L

    @Before fun online() { OfflineMode.active = false }
    @After fun clean() { OfflineMode.active = false }

    private fun page(vararg albums: Pair<String, String>) = ArtistPage(
        "UC1", "Artist One", null, null, null,
        listOf(Shelf("Albums", items = albums.map { (id, title) -> AlbumItem(id, title, "Single • 2027", null) })),
        null, null,
    )

    private fun releases(file: File, notify: MutableList<Triple<String, String, String>>, starred: () -> Set<String>, artistPage: suspend (String) -> ArtistPage) =
        NewReleases(
            file, artistPage, pageGapMs = 0, now = { now },
            favorites = starred,
            notify = { title, text, link -> notify += Triple(title, text, link); true },
        )

    @Test fun firstLookIsQuietThenStarredNewReleaseAnnouncesOnce() = Strings.withLanguage("en") { runBlocking {
        val file = File(tmp.root, "release_radar.json")
        val sent = ArrayList<Triple<String, String, String>>()
        var albums = arrayOf("r1" to "First Album")
        val nr = releases(file, sent, { setOf("UC1") }) { page(*albums) }
        assertEquals(0, nr.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true))
        assertTrue("first look never announces", sent.isEmpty())

        albums = arrayOf("r1" to "First Album", "r2" to "New Single")
        assertEquals(1, nr.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true))
        assertEquals(1, sent.size)
        assertEquals("prism://releases", sent[0].third)
        assertTrue(sent[0].first.startsWith("New from "))
        assertTrue(sent[0].second.contains("New Single (single)"))

        // The same look again: nothing new and nothing announced twice.
        assertEquals(0, nr.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true))
        assertEquals(1, sent.size)

        // Every pending release is marked notified, including the baseline ones.
        val saved = file.readText()
        assertTrue(saved.contains("\"notifiedAt\":$now"))
        assertFalse(saved.contains("\"notifiedAt\":0"))
    } }

    @Test fun anUnstarredNewReleaseIsMarkedNotifiedAndNotAnnouncedLater() = runBlocking {
        val file = File(tmp.root, "release_radar.json")
        val sent = ArrayList<Triple<String, String, String>>()
        var starred = emptySet<String>()
        var albums = arrayOf("r1" to "First Album")
        val nr = releases(file, sent, { starred }) { page(*albums) }

        nr.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true)
        albums = arrayOf("r1" to "First Album", "r2" to "New Single")
        nr.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true)
        assertTrue("not starred: no notification", sent.isEmpty())
        // Starring the artist now doesn't announce the release already marked notified.
        starred = setOf("UC1")
        nr.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true)
        assertTrue(sent.isEmpty())
    }

    @Test fun anOldFileWithoutNotificationsIsMigratedSilently() = Strings.withLanguage("en") { runBlocking {
        val file = File(tmp.root, "release_radar.json")
        file.writeText(
            """{"releases":[{"id":"r0","artistId":"UC1","artistName":"Artist One","title":"Old Release","kind":"Single",""" +
                """"year":2027,"firstSeenAt":1000,"baseline":false}],"checked":["UC1"],"lastRun":5000}""",
        )
        val sent = ArrayList<Triple<String, String, String>>()
        val nr = releases(file, sent, { setOf("UC1") }) { page("r0" to "Old Release") }
        nr.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true)
        assertTrue("upgrading never announces old releases", sent.isEmpty())
        assertTrue(file.readText().contains("\"schema\":2"))
        // A release found after the migration is announced as usual.
        val nr2 = releases(file, sent, { setOf("UC1") }) { page("r0" to "Old Release", "r9" to "Brand New") }
        nr2.refresh(listOf(NewReleases.Artist("UC1", "Artist One")), force = true)
        assertEquals(1, sent.size)
        assertTrue(sent[0].second.contains("Brand New"))
    } }
}
