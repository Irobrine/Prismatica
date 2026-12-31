package desktop.ui.offline

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import com.prism.music.R
import com.prism.music.data.OfflineMode
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LocalSection
import com.prism.music.tr
import desktop.offline.LocalLibrary
import desktop.offline.LocalTrack
import desktop.scan.dedup.DedupController
import desktop.scan.dedup.DedupFileInfo
import desktop.scan.dedup.LocalDedup
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Dedup list hiding in Local files (Choice 3 B): sections, album/artist pages, queue, toggle and identity. */
class LocalFilesDedupUiTest {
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

    private class FakeDedupController(
        var isEnabled: Boolean = true,
        initialGroups: List<Grouping.Group> = emptyList(),
        var outdated: Boolean = false,
    ) : DedupController {
        override val groups = MutableStateFlow(initialGroups)
        override val suggestions = MutableStateFlow<List<Relation>>(emptyList())
        override val pins = MutableStateFlow<Set<String>>(emptySet())
        override val relations = MutableStateFlow<List<Relation>>(emptyList())
        override val exclusions = MutableStateFlow<Set<String>>(emptySet())
        override val running = MutableStateFlow(false)
        override val progress = MutableStateFlow<Pair<Int, Int>?>(null)
        override val indexOutdated = MutableStateFlow(outdated)
        override val failedCount = MutableStateFlow(0)

        val overrides = mutableListOf<Pair<DedupScope, Boolean?>>()
        var candidatesCalls = 0

        override fun start(owner: String?, runId: String?) {}
        override fun stop(expectedRunId: String?, requireMatch: Boolean) {}
        override fun restoreInterrupted(expectedOwner: String?, expectedRunId: String?): Boolean = false
        override suspend fun refresh() {}
        override suspend fun confirm(a: String, b: String) {}
        override suspend fun addManual(a: String, b: String) {}
        override suspend fun separate(a: String, b: String) {}
        override suspend fun undoSeparation(a: String, b: String) {}
        override suspend fun removeMembership(a: String, b: String) {}
        override suspend fun mergeGroups(a: Collection<String>, b: Collection<String>) {}
        override suspend fun move(id: String, from: Collection<String>, to: Collection<String>) {}
        override suspend fun setPin(songId: String, on: Boolean) {}
        override suspend fun setExclusion(key: String, on: Boolean) {}

        override fun enabled(scope: DedupScope): Boolean = isEnabled
        override fun setOverride(scope: DedupScope, value: Boolean?) {
            overrides += scope to value
        }

        override fun views(scope: DedupScope, candidates: List<Candidate>): DedupViews =
            DedupViews(groups.value, candidates, isEnabled)

        override fun candidates(songs: List<Song>): List<Candidate> {
            candidatesCalls++
            return songs.map { Candidate(it.id, it.isVideo) }
        }

        override fun candidatesFor(ids: Collection<String>) = ids.map { Candidate(it, false) }
        override fun representative(members: Set<String>): String? =
            if (members.isEmpty()) null else Representative.select(candidatesFor(members), members)

        override fun knownSongs(): Map<String, Song> = emptyMap()
        override suspend fun songsById(ids: List<String>): Map<String, Song> = emptyMap()
        override fun fileInfo(id: String): DedupFileInfo? = null
        override fun fileKey(songId: String): String? = null
        override fun qualityOf(id: String): Quality = Quality()
        override fun comparePair(a: Song, b: Song): Boolean = false
        override fun close() {}
    }

    private fun track(
        key: String,
        title: String,
        artist: String = "Artist A",
        album: String = "Album One",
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

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun gone(tag: String) = assertFalse("$tag should be gone", exists(tag))

    private fun show(
        lib: LocalLibrary,
        controller: FakeDedupController?,
        onPlaySongs: (List<Song>, Int) -> Unit = { _, _ -> },
        onShuffleSongs: ((List<Song>) -> Unit)? = null,
        currentSongId: String? = null,
    ) {
        rule.setContent {
            PrismDesktopTheme {
                if (controller != null) {
                    CompositionLocalProvider(LocalDedup provides controller) {
                        LocalFilesScreen(
                            library = lib,
                            onPlaySongs = onPlaySongs,
                            onShuffleSongs = onShuffleSongs,
                            rescan = {},
                            settings = AppSettings(),
                            currentSongId = currentSongId,
                        )
                    }
                } else {
                    LocalFilesScreen(
                        library = lib,
                        onPlaySongs = onPlaySongs,
                        onShuffleSongs = onShuffleSongs,
                        rescan = {},
                        settings = AppSettings(),
                        currentSongId = currentSongId,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    /** Two versions of "Alpha" (the group) and a distinct "Zeta", all in Album One by Artist A. */
    private fun alphaTracks(): List<LocalTrack> = listOf(
        track("a1", "Alpha", trackNo = 1),
        track("a2", "Alpha", trackNo = 2),
        track("c1", "Zeta", trackNo = 3),
    )

    private fun groupOfDuplicates(tracks: List<LocalTrack>): Grouping.Group {
        val ids = tracks.filter { it.title == "Alpha" }.map { it.id }
        return Grouping.Group("g1", ids.toSet())
    }

    private fun repId(tracks: List<LocalTrack>): String {
        val ids = tracks.filter { it.title == "Alpha" }.map { it.id }
        return ids.minOf { it }
    }

    private fun altId(tracks: List<LocalTrack>): String {
        val ids = tracks.filter { it.title == "Alpha" }.map { it.id }
        return ids.maxOf { it }
    }

    @Test fun songsSectionHidesAlternativeShowsRepresentativeAndDedupsPlayShuffle() {
        val tracks = alphaTracks()
        val lib = library(tracks)
        val controller = FakeDedupController(initialGroups = listOf(groupOfDuplicates(tracks)), outdated = true)
        val played = mutableListOf<Pair<List<Song>, Int>>()
        var shuffled: List<Song>? = null
        show(
            lib, controller,
            onPlaySongs = { list, at -> played += list to at },
            onShuffleSongs = { shuffled = it },
            currentSongId = altId(tracks),
        )

        rule.onNodeWithTag(LocalFilesTags.song(repId(tracks)), useUnmergedTree = true).assertIsDisplayed()
        gone(LocalFilesTags.song(altId(tracks)))
        rule.onNodeWithTag(LocalFilesTags.song(tracks[2].id), useUnmergedTree = true).assertIsDisplayed()
        assertTrue(exists("dedup_expand_g1"))
        rule.onNodeWithText(tr(R.string.dedup_index_outdated)).assertIsDisplayed()
        // The playing song is a hidden alternative: Locate still finds its group's displayed row.
        assertTrue(exists(LocalFilesTags.LOCATE))

        rule.onNodeWithTag(LocalFilesTags.PLAY, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf(repId(tracks), tracks[2].id), played.last().first.map { it.id })
        assertEquals(0, played.last().second)

        rule.onNodeWithTag(LocalFilesTags.SHUFFLE, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf(repId(tracks), tracks[2].id), shuffled?.map { it.id })
    }

    @Test fun expandShowsAlternativeAndPlayingItPlaysExactVersion() {
        val tracks = alphaTracks()
        val lib = library(tracks)
        val controller = FakeDedupController(initialGroups = listOf(groupOfDuplicates(tracks)))
        val played = mutableListOf<Pair<List<Song>, Int>>()
        show(lib, controller, onPlaySongs = { list, at -> played += list to at })

        gone(LocalFilesTags.song(altId(tracks)))
        rule.onNodeWithTag("dedup_expand_g1", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.song(altId(tracks)), useUnmergedTree = true).assertIsDisplayed()
        assertTrue(exists("dedup_alternative_${altId(tracks)}"))

        rule.onNodeWithTag(LocalFilesTags.song(altId(tracks)), useUnmergedTree = true).performClick()
        rule.waitForIdle()
        val (list, at) = played.last()
        assertEquals(tracks.map { it.id }, list.map { it.id })
        assertTrue("both duplicate versions are in the exact list", list.map { it.id }.containsAll(listOf(repId(tracks), altId(tracks))))
        assertEquals(altId(tracks), list[at].id)
    }

    @Test fun toggleWritesOverrideAndRightClickOpensManager() {
        val tracks = alphaTracks()
        val lib = library(tracks)
        val controller = FakeDedupController(initialGroups = listOf(groupOfDuplicates(tracks)))
        show(lib, controller)

        rule.onNodeWithTag("dedup_toggle_local_files", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf(DedupScope.LOCAL_FILES to false), controller.overrides)

        rule.onNodeWithTag("dedup_toggle_local_files", useUnmergedTree = true).performMouseInput {
            moveTo(center)
            rightClick(center)
        }
        rule.waitUntil(5_000) { exists("dedupSheet") }
        rule.onNodeWithTag("dedupSheet", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun albumAndArtistPagesRespectDedup() {
        val tracks = alphaTracks()
        val lib = library(tracks)
        val controller = FakeDedupController(initialGroups = listOf(groupOfDuplicates(tracks)))
        val played = mutableListOf<Pair<List<Song>, Int>>()
        show(lib, controller, onPlaySongs = { list, at -> played += list to at })

        val albumId = albumsOf(tracks).first { it.title == "Album One" }.id
        rule.onNodeWithTag(LocalFilesTags.sectionChip(LocalSection.ALBUMS)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.album(albumId)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.song(repId(tracks)), useUnmergedTree = true).assertIsDisplayed()
        gone(LocalFilesTags.song(altId(tracks)))
        rule.onNodeWithTag(LocalFilesTags.PLAY, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf(repId(tracks), tracks[2].id), played.last().first.map { it.id })

        rule.onNodeWithTag(LocalFilesTags.BACK).performClick()
        rule.waitForIdle()
        val artistKey = artistsOf(tracks).first { it.name == "Artist A" }.key
        rule.onNodeWithTag(LocalFilesTags.sectionChip(LocalSection.ARTISTS)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.artist(artistKey)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LocalFilesTags.song(repId(tracks)), useUnmergedTree = true).assertIsDisplayed()
        gone(LocalFilesTags.song(altId(tracks)))
        rule.onNodeWithTag(LocalFilesTags.PLAY, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf(repId(tracks), tracks[2].id), played.last().first.map { it.id })
    }

    @Test fun missingControllerIsIdentity() {
        val tracks = alphaTracks()
        val lib = library(tracks)
        val played = mutableListOf<Pair<List<Song>, Int>>()
        show(lib, controller = null, onPlaySongs = { list, at -> played += list to at })

        assertTrue(exists(LocalFilesTags.song(tracks[0].id)))
        assertTrue(exists(LocalFilesTags.song(tracks[1].id)))
        rule.onNodeWithTag(LocalFilesTags.PLAY, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(tracks.map { it.id }, played.last().first.map { it.id })
    }

    @Test fun disabledScopeIsIdentityAndNeverAsksControllerForCandidates() {
        val tracks = alphaTracks()
        val lib = library(tracks)
        val controller = FakeDedupController(
            isEnabled = false,
            initialGroups = listOf(groupOfDuplicates(tracks)),
        )
        val played = mutableListOf<Pair<List<Song>, Int>>()
        show(lib, controller, onPlaySongs = { list, at -> played += list to at })

        assertTrue(exists(LocalFilesTags.song(tracks[0].id)))
        assertTrue(exists(LocalFilesTags.song(tracks[1].id)))
        gone("dedup_expand_g1")
        rule.onNodeWithTag(LocalFilesTags.PLAY, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(tracks.map { it.id }, played.last().first.map { it.id })
        assertEquals(0, controller.candidatesCalls)
    }
}
