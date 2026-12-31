package desktop.ui.library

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
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import desktop.data.LibraryData
import desktop.data.LibraryOrder
import desktop.scan.dedup.DedupController
import desktop.scan.dedup.DedupFileInfo
import desktop.scan.dedup.LocalDedup
import desktop.ui.homelib.FakeListening
import desktop.ui.homelib.FakeSource
import desktop.ui.screens.LibraryScreen
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Dedup list hiding in Library → Songs (Choice 3 B): rows, queue, toggle, manager, expansion and identity. */
class LibraryDedupUiTest {
    @get:Rule val rule = createComposeRule()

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

    private fun song(id: String, title: String) = Song(
        id = id,
        title = title,
        artists = listOf(ArtistRef("Made-Up Band", "UCband")),
        album = AlbumRef("Made-up album", "alb1"),
        durationSec = 200,
    )

    private fun exists(tag: String) =
        rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun gone(tag: String) = assertFalse("$tag should be gone", exists(tag))

    private val songsSettings = AppSettings().let { s -> s.copy(library = s.library.copy(startTab = "SONGS")) }

    private fun show(
        songs: List<Song>,
        controller: FakeDedupController?,
        onPlaySongs: (List<Song>, Int) -> Unit = { _, _ -> },
        onShuffleSongs: ((List<Song>) -> Unit)? = null,
    ) {
        rule.setContent {
            PrismDesktopTheme(settings = songsSettings) {
                if (controller != null) {
                    CompositionLocalProvider(LocalDedup provides controller) {
                        LibraryScreen(
                            isLoggedIn = true,
                            musicSource = FakeSource(library = LibraryData(likedSongs = songs)),
                            onPlaySongs = onPlaySongs,
                            onShuffleSongs = onShuffleSongs,
                            onNavigate = {},
                            listening = FakeListening(),
                            libraryOrder = LibraryOrder.inMemory(),
                        )
                    }
                } else {
                    LibraryScreen(
                        isLoggedIn = true,
                        musicSource = FakeSource(library = LibraryData(likedSongs = songs)),
                        onPlaySongs = onPlaySongs,
                        onShuffleSongs = onShuffleSongs,
                        onNavigate = {},
                        listening = FakeListening(),
                        libraryOrder = LibraryOrder.inMemory(),
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun hidesAlternativeShowsRepresentativeDedupsQueueAndOutdatedLine() {
        val a = song("s1", "Same Song")
        val b = song("s2", "Same Song")
        val c = song("s3", "Other Song")
        val controller = FakeDedupController(
            initialGroups = listOf(Grouping.Group("s1", setOf("s1", "s2"))),
            outdated = true,
        )
        val played = mutableListOf<Pair<List<Song>, Int>>()
        var shuffled: List<Song>? = null
        show(listOf(a, b, c), controller, onPlaySongs = { list, at -> played += list to at }, onShuffleSongs = { shuffled = it })

        rule.onNodeWithTag("library_song_s1", useUnmergedTree = true).assertIsDisplayed()
        gone("library_song_s2")
        rule.onNodeWithTag("library_song_s3", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(exists("dedup_expand_s1"))
        rule.onNodeWithText(tr(R.string.dedup_index_outdated)).assertIsDisplayed()

        rule.onNodeWithTag("library_liked_play", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf("s1", "s3"), played.last().first.map { it.id })
        assertEquals(0, played.last().second)

        rule.onNodeWithTag("library_liked_shuffle", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf("s1", "s3"), shuffled?.map { it.id })
    }

    @Test fun expandShowsAlternativeAndPlayingItPlaysExactVersion() {
        val a = song("s1", "Same Song")
        val b = song("s2", "Same Song")
        val c = song("s3", "Other Song")
        val controller = FakeDedupController(initialGroups = listOf(Grouping.Group("s1", setOf("s1", "s2"))))
        val played = mutableListOf<Pair<List<Song>, Int>>()
        show(listOf(a, b, c), controller, onPlaySongs = { list, at -> played += list to at })

        gone("library_song_s2")
        rule.onNodeWithTag("dedup_expand_s1", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("library_song_s2", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(exists("dedup_alternative_s2"))

        rule.onNodeWithTag("library_song_s2", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        val (list, at) = played.last()
        assertEquals(listOf("s1", "s2", "s3"), list.map { it.id })
        assertEquals("s2", list[at].id)
    }

    @Test fun toggleWritesOverrideAndRightClickOpensManager() {
        val controller = FakeDedupController(initialGroups = listOf(Grouping.Group("s1", setOf("s1", "s2"))))
        show(listOf(song("s1", "One"), song("s2", "Two")), controller)

        rule.onNodeWithTag("dedup_toggle_songs", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf(DedupScope.SONGS to false), controller.overrides)

        rule.onNodeWithTag("dedup_toggle_songs", useUnmergedTree = true).performMouseInput {
            moveTo(center)
            rightClick(center)
        }
        rule.waitUntil(5_000) { exists("dedupSheet") }
        rule.onNodeWithTag("dedupSheet", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun missingControllerIsIdentity() {
        val a = song("s1", "Same Song")
        val b = song("s2", "Same Song")
        val played = mutableListOf<Pair<List<Song>, Int>>()
        show(listOf(a, b), controller = null, onPlaySongs = { list, at -> played += list to at })

        assertTrue(exists("library_song_s1"))
        assertTrue(exists("library_song_s2"))
        rule.onNodeWithTag("library_liked_play", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf("s1", "s2"), played.last().first.map { it.id })
    }

    @Test fun disabledScopeIsIdentityAndNeverAsksControllerForCandidates() {
        val a = song("s1", "Same Song")
        val b = song("s2", "Same Song")
        val controller = FakeDedupController(
            isEnabled = false,
            initialGroups = listOf(Grouping.Group("s1", setOf("s1", "s2"))),
        )
        val played = mutableListOf<Pair<List<Song>, Int>>()
        show(listOf(a, b), controller, onPlaySongs = { list, at -> played += list to at })

        assertTrue(exists("library_song_s1"))
        assertTrue(exists("library_song_s2"))
        gone("dedup_expand_s1")
        rule.onNodeWithTag("library_liked_play", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        assertEquals(listOf("s1", "s2"), played.last().first.map { it.id })
        assertEquals(0, controller.candidatesCalls)
    }
}
