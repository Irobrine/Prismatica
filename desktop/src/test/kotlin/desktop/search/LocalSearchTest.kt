package desktop.search

import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import desktop.offline.DownloadInfo
import desktop.offline.DownloadState
import desktop.offline.LocalTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "On this phone" on the desktop: indexed matching, ranking, grouped results, dedupe and the Offline source. */
class LocalSearchTest {
    private fun song(id: String, title: String, artist: String = "Made-up Band", album: String? = null) =
        Song(id, title, listOf(ArtistRef(artist)), album?.let { AlbumRef(it) }, durationSec = 200)

    @Test fun findsNormalizedEveryWordAndJoined() {
        val songs = listOf(
            song("s1", "Paper Moon", "Made-up Band"),
            song("s2", "Moonlight", "Paper Tigers"),
            song("s3", "AC/DC Live", "Made-up Band"),
            song("s4", "Midnight", "Beyoncé"),
        )
        val index = PhoneSearchIndex(songs)
        assertEquals("title match first, then the same words across title and artist", listOf("s1", "s2"), index.find("paper moon").map { it.id })
        assertEquals("every word in one field", listOf("s2"), index.find("paper tigers").map { it.id })
        assertEquals("diacritics are ignored", listOf("s4"), index.find("beyonce").map { it.id })
        assertEquals("letters joined", listOf("s3"), index.find("acdc").map { it.id })
        assertTrue("all words required", index.find("paper lighthouse").isEmpty())
        assertTrue("empty query", index.find("   ").isEmpty())
    }

    @Test fun ranksTitleStartThenTitleThenArtistThenAlbumSortedByTitle() {
        val songs = listOf(
            song("album", "Something Else", "Some Artist", "Paper Album"),
            song("artist", "Something Else", "Paper Artist"),
            song("title", "A Paper Song"),
            song("start", "Paper Moon"),
            song("start2", "Paper Boat"),
        )
        val found = PhoneSearchIndex(songs).find("paper")
        assertEquals(listOf("start2", "start", "title", "artist", "album"), found.map { it.id })
        assertEquals("phoneMatches uses the same index", found, phoneMatches("paper", songs))
    }

    @Test fun duplicateSongsAppearOnce() {
        val s = song("s1", "Paper Moon")
        val found = PhoneSearchIndex(listOf(s, s)).find("paper")
        assertEquals(listOf("s1"), found.map { it.id })
    }

    @Test fun topHitsAreThreeAtMostAndDeduplicated() {
        val files = (1..5).map { song("f$it", "Paper $it") }
        val downloads = listOf(song("f1", "Paper 1"), song("d1", "Paper Download"))
        val top = onThisPhoneTopHits(files, downloads)
        assertEquals(3, top.size)
        assertEquals(listOf("f1", "f2", "f3"), top.map { it.id })
        assertEquals(2, onThisPhoneTopHits(files, downloads, limit = 2).size)
    }

    @Test fun phoneResultsGroupFilesAndDownloadsWithLyricExtras() {
        val data = OnThisPhoneData(
            files = listOf(song("f1", "Paper Moon", "Band A"), song("f2", "Other File", "Band B")),
            downloads = listOf(song("d1", "Paper Download", "Band C"), song("d2", "Other Download", "Band D")),
        )
        val named = onThisPhoneResults(data, "paper", PhoneSearchIndex(data.files), PhoneSearchIndex(data.downloads))
        assertEquals(listOf("f1"), named.files.map { it.id })
        assertEquals(listOf("d1"), named.downloads.map { it.id })
        assertTrue(named.lyricLines.isEmpty())

        val matches = listOf(
            SavedLyricMatch("f2", "a paper line", 0),
            SavedLyricMatch("d2", "another paper line", 1),
            SavedLyricMatch("f1", "already found by name", 0),
        )
        val withLyrics = onThisPhoneResults(data, "paper", PhoneSearchIndex(data.files), PhoneSearchIndex(data.downloads), matches)
        assertEquals("extra file after the name match", listOf("f1", "f2"), withLyrics.files.map { it.id })
        assertEquals("extra download after the name match", listOf("d1", "d2"), withLyrics.downloads.map { it.id })
        assertEquals(mapOf("f2" to "a paper line", "d2" to "another paper line"), withLyrics.lyricLines)
    }

    @Test fun emptySearchesShowNothing() {
        val data = OnThisPhoneData(files = listOf(song("f1", "Paper Moon")), downloads = emptyList())
        val found = onThisPhoneResults(data, "zzz", PhoneSearchIndex(data.files), PhoneSearchIndex(data.downloads))
        assertTrue(found.isEmpty)
        assertTrue(onThisPhoneResults(data, "", PhoneSearchIndex(data.files), PhoneSearchIndex(data.downloads)).isEmpty)
    }

    @Test fun offlineDataReadsFilesAndOnlyCompletedDownloadsNewestFirst() {
        fun track(id: String, title: String) = LocalTrack(
            path = "C:/made-up/$id.mp3", size = 100, modified = 1, title = title, artist = "Made-up Band", mime = "audio/mpeg",
        )
        val tracks = MutableStateFlow(listOf(track("l1", "Local One"), track("l2", "Local Two")))
        val done = song("d1", "Downloaded Old")
        val doneNew = song("d2", "Downloaded New")
        val queued = song("q1", "Still Coming")
        val downloads = MutableStateFlow(
            mapOf(
                "d1" to DownloadInfo(done, DownloadState.DONE, 100f, 100, addedAt = 10),
                "d2" to DownloadInfo(doneNew, DownloadState.DONE, 100f, 100, addedAt = 20),
                "q1" to DownloadInfo(queued, DownloadState.DOWNLOADING, 10f, 10, addedAt = 30),
            ),
        )
        val pure = onThisPhoneData(tracks.value, downloads.value)
        assertEquals(listOf("Local One", "Local Two"), pure.files.map { it.title })
        assertEquals(listOf("Downloaded New", "Downloaded Old"), pure.downloads.map { it.title })
        assertEquals(4, pure.all.size)

        runBlocking {
            val job = Job()
            val scope = CoroutineScope(Dispatchers.Unconfined + job)
            val source = OfflineOnThisPhone(tracks, downloads, scope)
            assertEquals(listOf("Local One", "Local Two"), source.data.value.files.map { it.title })
            assertEquals(listOf("Downloaded New", "Downloaded Old"), source.data.value.downloads.map { it.title })
            tracks.value = listOf(track("l3", "Local Three"))
            downloads.value = mapOf("d2" to DownloadInfo(doneNew, DownloadState.DONE, 100f, 100, addedAt = 20))
            yield()
            assertEquals(listOf("Local Three"), source.data.value.files.map { it.title })
            assertEquals(listOf("Downloaded New"), source.data.value.downloads.map { it.title })
            job.cancel()
        }
    }
}
