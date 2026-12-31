package desktop.ui.offline

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.prism.music.data.OfflineMode
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LocalSection
import com.prism.music.data.prefs.LyricsSource
import desktop.offline.FileLyrics
import desktop.offline.LocalLibrary
import desktop.offline.LocalTrack
import desktop.offline.LyricsToFiles
import desktop.player.TestMedia
import desktop.test.TestSettings
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Local files UI: sections, search, album/artist pages, sort/sections persistence, skip folders and lyrics batch. */
class LocalFilesUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private val opened = ArrayList<AutoCloseable>()

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        OfflineMode.active = false
    }

    @After fun tearDown() {
        OfflineMode.active = false
        opened.forEach { runCatching { it.close() } }
        scope.cancel()
    }

    private fun track(
        key: String,
        title: String,
        artist: String = "Nobody Real",
        album: String = "Imaginary Album",
        trackNo: Int = 1,
        modified: Long = 1_000,
    ) = LocalTrack(
        path = "C:\\Music\\$album\\$key.mp3",
        size = 1_000,
        modified = modified,
        title = title,
        artist = artist,
        album = album,
        albumArtist = artist,
        durationMs = 180_000,
        track = trackNo,
        mime = "audio/mpeg",
    )

    private fun library(tracks: List<LocalTrack>): LocalLibrary {
        val data = tmp.newFolder()
        File(data, "local_files.json").writeText(Json.encodeToString(ListSerializer(LocalTrack.serializer()), tracks))
        val lib = LocalLibrary(data, scope, watch = false).also { opened += it }
        lib.trackOf("local:none/load")
        return lib
    }

    @Test fun showsSectionsOpensAlbumPageAndSearches() {
        val tracks = listOf(
            track("a1", "Alpha", "Artist A", "Album One", 1),
            track("a2", "Beta", "Artist A", "Album One", 2),
            track("b1", "Gamma", "Artist B", "Album Two", 1),
        )
        val lib = library(tracks)
        rule.setContent { PrismDesktopTheme { LocalFilesScreen(lib, onPlaySongs = { _, _ -> }, rescan = {}) } }
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.SCREEN).assertIsDisplayed()
        rule.onNodeWithTag(LocalFilesTags.sectionChip(LocalSection.SONGS)).assertIsDisplayed()
        rule.onNodeWithTag(LocalFilesTags.song(tracks[0].id)).assertIsDisplayed()

        val albumId = albumsOf(tracks).first { it.title == "Album One" }.id
        val artistKey = artistsOf(tracks).first { it.name == "Artist A" }.key
        rule.onNodeWithTag(LocalFilesTags.sectionChip(LocalSection.ALBUMS)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.GRID).assertIsDisplayed()
        rule.onNodeWithTag(LocalFilesTags.album(albumId)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.BACK).assertIsDisplayed()
        rule.onNodeWithTag(LocalFilesTags.song(tracks[0].id)).assertIsDisplayed()

        rule.onNodeWithTag(LocalFilesTags.BACK).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.sectionChip(LocalSection.ARTISTS)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.artist(artistKey)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.BACK).assertIsDisplayed()
        rule.onNodeWithTag(LocalFilesTags.song(tracks[0].id)).assertIsDisplayed()

        rule.onNodeWithTag(LocalFilesTags.BACK).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.sectionChip(LocalSection.SONGS)).performClick()
        rule.waitForIdle()
        rule.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(LocalFilesTags.SEARCH))).performTextInput("zzz no match")
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.SEARCH_EMPTY).assertIsDisplayed()
    }

    @Test fun sortAndSectionsPersistThroughSettings() {
        val lib = library(listOf(track("a1", "Alpha"), track("a2", "Beta", album = "Other Album")))
        val prefs = TestSettings.fresh()
        rule.setContent {
            PrismDesktopTheme {
                LocalFilesScreen(
                    lib, onPlaySongs = { _, _ -> }, rescan = {}, prefs = prefs, settings = AppSettings(),
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.SORT).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.SORT_SHEET).assertIsDisplayed()
        rule.onNodeWithTag("${LocalFilesTags.SORT}_key_ARTIST").performClick()
        rule.waitForIdle()
        rule.waitUntil(5_000) { prefs.current.localSort.startsWith("songs:ARTIST:0|") }

        rule.onNodeWithTag(LocalFilesTags.SECTIONS_EDIT).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.SECTIONS_SHEET).assertIsDisplayed()
        rule.onNodeWithContentDescription(LocalSection.DOWNLOADS.label).performClick()
        rule.waitForIdle()
        val expected = LocalSection.entries.filter { it != LocalSection.DOWNLOADS }
        rule.waitUntil(5_000) { prefs.current.localSections == expected }
        rule.onNodeWithTag("desktop:sheet:close").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.sectionChip(LocalSection.DOWNLOADS)).assertDoesNotExist()
    }

    @Test fun foldersSheetDisablesDescendantsOfASkippedFolder() {
        val counts = mapOf("C:\\Music\\Old\\Album" to 2, "C:\\Music\\Keep" to 1)
        var toggled: Pair<String, Boolean>? = null
        rule.setContent {
            PrismDesktopTheme {
                LocalFoldersSheet(
                    counts = counts,
                    skips = setOf("c:/music/old"),
                    onToggle = { path, show -> toggled = path to show },
                    onDismiss = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.FOLDERS_SHEET).assertIsDisplayed()
        rule.onNodeWithContentDescription("Old").assertIsEnabled()
        rule.onNodeWithContentDescription("Album").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Old").performClick()
        rule.waitForIdle()
        assertEquals("C:/Music/Old/" to true, toggled)
    }

    @Test fun batchLyricsActionWritesIntoTheLocalFile() {
        val source = TestMedia.file(
            "ui_lyrics.flac", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=3", "-ac", "2",
            "-metadata", "title=UI Song", "-c:a", "flac", "-sample_fmt", "s16",
        ).copyTo(File(tmp.root, "ui_lyrics.flac"), overwrite = true)
        val t = LocalTrack(
            path = source.path,
            size = source.length(),
            modified = source.lastModified(),
            title = "UI Song",
            artist = "Nobody Real",
            album = "Imaginary Album",
            durationMs = 3_000,
            mime = "audio/flac",
        )
        val lib = library(listOf(t))
        val saver = LyricsToFiles(
            lyricsOf = { song, _ ->
                if (song.id == t.id) Lyrics(LyricsSource.LRCLIB, synced = true, lines = listOf(LyricLine(1_000, "UI line")))
                else null
            },
            online = { false },
        )
        val notices = CopyOnWriteArrayList<String>()
        rule.setContent {
            PrismDesktopTheme {
                LocalFilesScreen(
                    lib, onPlaySongs = { _, _ -> }, rescan = {}, lyricsToFiles = saver,
                    onNotice = { notices += it }, settings = AppSettings(),
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.OVERFLOW).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.LYRICS_BATCH).performClick()
        rule.waitUntil(10_000) { runCatching { FileLyrics.read(source)?.contains("[00:01.00]UI line") == true }.getOrDefault(false) }
        rule.waitUntil(5_000) { notices.isNotEmpty() }
        assertTrue(notices.any { it.isNotBlank() })
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.NOTICE).assertIsDisplayed()
    }
}
