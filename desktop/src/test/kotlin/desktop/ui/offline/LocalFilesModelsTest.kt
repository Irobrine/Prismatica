package desktop.ui.offline

import com.prism.music.data.SongMetadata
import desktop.data.DesktopSettings
import desktop.offline.LocalLibrary
import desktop.offline.LocalTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Local file models: orders, sorting, album/artist grouping, sections lists and search. */
class LocalFilesModelsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun track(
        key: String,
        title: String,
        artist: String = "Nobody Real",
        album: String = "Imaginary Album",
        albumArtist: String = artist,
        trackNo: Int = 0,
        year: String = "",
        durationMs: Long = 180_000,
        size: Long = 2_000_000,
        modified: Long = 1_000,
        folder: String = "C:\\Music\\$album",
        mime: String = "audio/mpeg",
    ) = LocalTrack(
        path = "$folder\\$key.mp3",
        size = size,
        modified = modified,
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        durationMs = durationMs,
        track = trackNo,
        year = year,
        mime = mime,
    )

    @Test fun ordersParseEncodeAndKeepTheOldSongsOnlyFormat() {
        assertEquals(SongKey.TITLE, LocalOrders.parse("TITLE").songs.key)
        assertEquals(SongKey.ADDED, LocalOrders.parse("ADDED").songs.key)
        assertEquals(LocalOrders.parse("TITLE").encode(), LocalOrders.DEFAULT.encode())

        val encoded = "songs:ARTIST:1|albums:YEAR:0|artists:ALBUMS:1"
        val parsed = LocalOrders.parse(encoded)
        assertEquals(SongKey.ARTIST, parsed.songs.key)
        assertTrue(parsed.songs.reversed)
        assertEquals(AlbumKey.YEAR, parsed.albums.key)
        assertFalse(parsed.albums.reversed)
        assertEquals(ArtistKey.ALBUMS, parsed.artists.key)
        assertTrue(parsed.artists.reversed)
        assertEquals(encoded, parsed.encode())
        // Unknown keys fall back cleanly.
        assertEquals(SongKey.TITLE, LocalOrders.parse("songs:NOPE:0|albums:NOPE:0|artists:NOPE:0").songs.key)
    }

    @Test fun songsSortByEveryKeyAndDirection() {
        val beta = track("beta", "Beta", artist = "Zed", album = "A Album", trackNo = 1, year = "2020", durationMs = 200_000, size = 300, modified = 100)
        val alpha = track("alpha", "Alpha", artist = "Amy", album = "B Album", trackNo = 1, year = "2021", durationMs = 100_000, size = 200, modified = 300)
        val gamma = track("gamma", "Gamma", artist = "Amy", album = "A Album", trackNo = 2, year = "2019", durationMs = 300_000, size = 100, modified = 200)
        val tracks = listOf(beta, alpha, gamma)

        fun titles(key: SongKey, reversed: Boolean = false) = sortedTracks(tracks, LocalOrder(key, reversed)).map { it.title }

        assertEquals(listOf("Alpha", "Beta", "Gamma"), titles(SongKey.TITLE))
        assertEquals(listOf("Gamma", "Beta", "Alpha"), titles(SongKey.TITLE, reversed = true))
        // Artist key, then album, then track order: Amy's A Album (Gamma) before Amy's B Album (Alpha), then Zed (Beta).
        assertEquals(listOf("Gamma", "Alpha", "Beta"), titles(SongKey.ARTIST))
        assertEquals(listOf("Beta", "Gamma", "Alpha"), titles(SongKey.ARTIST, reversed = true))
        assertEquals(listOf("A Album", "A Album", "B Album"), sortedTracks(tracks, LocalOrder(SongKey.ALBUM)).map { it.album })
        assertEquals(listOf("Alpha", "Gamma", "Beta"), titles(SongKey.ADDED))
        assertEquals(listOf("Beta", "Gamma", "Alpha"), titles(SongKey.ADDED, reversed = true))
        assertEquals(listOf("Alpha", "Beta", "Gamma"), titles(SongKey.YEAR))
        assertEquals(listOf("Gamma", "Beta", "Alpha"), titles(SongKey.DURATION))
        assertEquals(listOf("Beta", "Alpha", "Gamma"), titles(SongKey.SIZE))
    }

    @Test fun albumsAndArtistsGroupFilesInTrackOrder() {
        val a2 = track("a2", "Second", artist = "Artist A", album = "Album One", trackNo = 2, year = "2020", modified = 10)
        val a1 = track("a1", "First", artist = "Artist A", album = "Album One", trackNo = 1, year = "2020", modified = 20)
        val b1 = track("b1", "Other", artist = "Artist B", album = "Album Two", trackNo = 1, year = "2022", modified = 30)
        val untagged = track("u1", "Untagged", artist = "Artist C", album = "", folder = "C:\\Music\\Loose", modified = 40)

        val albums = albumsOf(listOf(a2, a1, b1, untagged))
        assertEquals(3, albums.size)
        val one = albums.first { it.title == "Album One" }
        assertEquals(listOf("First", "Second"), one.tracks.map { it.title })
        assertEquals("Artist A", one.artist)
        assertEquals(2020, one.year)
        assertEquals(20, one.addedAt)
        val two = albums.first { it.title == "Album Two" }
        assertEquals(2022, two.year)
        assertEquals("Unknown album", albums.last().title)

        val artists = artistsOf(listOf(a2, a1, b1, untagged), albums)
        val artistA = artists.first { it.name == "Artist A" }
        assertEquals(2, artistA.tracks.size)
        assertEquals(listOf("Album One"), artistA.albums.map { it.title })
        // Albums sort by title / year / added / songs and artists by name / songs / albums.
        assertEquals(listOf("Album One", "Album Two", "Unknown album"), sortedAlbums(albums, LocalOrder(AlbumKey.TITLE)).map { it.title })
        assertEquals("Album Two", sortedAlbums(albums, LocalOrder(AlbumKey.YEAR)).first().title)
        assertEquals("Album One", sortedAlbums(albums, LocalOrder(AlbumKey.SONGS)).first().title)
        assertEquals("Unknown album", sortedAlbums(albums, LocalOrder(AlbumKey.ADDED)).first().title)
        assertEquals("Artist A", sortedArtists(artists, LocalOrder(ArtistKey.SONGS)).first().name)

        val unknown = artistsOf(listOf(track("x", "No Artist", artist = "", album = "Some Album")))
        assertEquals("\uFFFF", unknown.single().key)
        assertEquals("Unknown artist", unknown.single().name)
    }

    @Test fun editedAlbumJoinsTheFilesOwnAlbum() {
        val previous = SongMetadata.shared
        try {
            val meta = SongMetadata(DesktopSettings.prefsContext(tmp.newFolder("meta")))
            val one = track("e1", "One", artist = "Artist A", album = "Own Album")
            val two = track("e2", "Two", artist = "Artist A", album = "Own Album")
            assertEquals("Own Album", albumsOf(listOf(one, two)).single().title)
            meta.set(listOf(one.id), album = "Own Album")
            val joined = albumsOf(listOf(one, two))
            assertEquals("an edit naming the album joins it", 1, joined.size)
            assertEquals("Own Album", joined.single().title)
            meta.set(listOf(one.id), album = "Brand New Album")
            val split = albumsOf(listOf(one, two))
            assertEquals(2, split.size)
            assertTrue(split.any { it.title == "Brand New Album" })
        } finally {
            SongMetadata.shared = previous
        }
    }

    @Test fun addedFavouritesRecentAndSearchHelpers() {
        val tracks = (0 until 105).map { i ->
            track("t$i", "Song $i", artist = if (i % 2 == 0) "Even Artist" else "Odd Artist", album = "Album ${i / 10}", modified = i.toLong())
        }
        val added = addedSongTracks(tracks)
        assertEquals(ADDED_SONGS, added.size)
        assertEquals(104L, added.first().modified)
        assertEquals(5L, added.last().modified)

        val albums = (0 until 45).map { i -> albumsOf(listOf(track("al$i", "Track $i", album = "Album $i", modified = i.toLong()))).single() }
        val addedAlbums = addedAlbumsOf(albums)
        assertEquals(ADDED_ALBUMS, addedAlbums.size)
        assertEquals("Album 44", addedAlbums.first().title)

        val liked = setOf(tracks[2].id, tracks[7].id)
        val favourites = favouriteTracks(tracks, liked, LocalOrder(SongKey.TITLE))
        assertEquals(listOf("Song 2", "Song 7"), favourites.map { it.title })

        val recent = recentTracks(tracks, listOf(tracks[9].id, "local:missing", tracks[1].id))
        assertEquals(listOf("Song 9", "Song 1"), recent.map { it.title })

        val searchable = listOf(
            track("copper", "Copper River", artist = "Nobody Real", album = "Imaginary Album", albumArtist = "Various Artists", year = "1999", folder = "C:\\Music\\Paper Boats"),
        )
        val order = LocalOrder(SongKey.TITLE)
        assertEquals(listOf("Copper River"), searchTracks(searchable, "river", order).map { it.title })
        assertEquals(listOf("Copper River"), searchTracks(searchable, "1999 various", order).map { it.title })
        assertEquals(listOf("Copper River"), searchTracks(searchable, "paper boats", order).map { it.title })
        assertEquals(listOf("Copper River"), searchTracks(searchable, "copperriver", order).map { it.title })
        assertTrue(searchTracks(searchable, "nothing here", order).isEmpty())
        assertTrue(searchTracks(searchable, "   ", order).isEmpty())
    }

    @Test fun folderRowsWorkForRelativeAndUnixFoldersToo() {
        val rows = LocalLibrary.folderRows(mapOf("Music/A" to 1, "Music/A/Sub" to 2), emptySet())
        assertEquals(listOf("Music/", "Music/A/", "Music/A/Sub/"), rows.map { it.path })
        assertEquals(listOf(0, 1, 2), rows.map { it.depth })
        assertEquals(listOf(3, 3, 2), rows.map { it.songs })
    }
}
