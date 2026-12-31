package desktop.ui.library

import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupViews
import com.prism.music.data.dedup.Grouping
import com.prism.music.data.dedup.Quality
import com.prism.music.data.dedup.Relation
import com.prism.music.data.dedup.Representative
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.R
import com.prism.music.tr
import desktop.scan.dedup.DedupController
import desktop.scan.dedup.DedupFileInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The desktop dedup list builder and helpers, matching the phone's DedupList semantics without Compose. */
class DedupListTest {
    private fun song(id: String, title: String = "Song $id") =
        Song(id, title, listOf(ArtistRef("Artist $id")), durationSec = 120)

    private class FakeController(
        var isEnabled: Boolean = true,
        initialGroups: List<Grouping.Group> = emptyList(),
    ) : DedupController {
        override val groups = MutableStateFlow(initialGroups)
        override val suggestions = MutableStateFlow<List<Relation>>(emptyList())
        override val pins = MutableStateFlow<Set<String>>(emptySet())
        override val relations = MutableStateFlow<List<Relation>>(emptyList())
        override val exclusions = MutableStateFlow<Set<String>>(emptySet())
        override val running = MutableStateFlow(false)
        override val progress = MutableStateFlow<Pair<Int, Int>?>(null)
        override val indexOutdated = MutableStateFlow(false)
        override val failedCount = MutableStateFlow(0)

        var candidatesCalls = 0
        var candidateSongs: List<Song> = emptyList()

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
        override fun views(scope: DedupScope, candidates: List<Candidate>): DedupViews =
            DedupViews(groups.value, candidates, isEnabled)
        override fun candidates(songs: List<Song>): List<Candidate> {
            candidatesCalls++
            candidateSongs = songs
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

    private fun state(
        controller: DedupController?,
        enabled: Boolean,
        songs: List<Song>,
        expanded: Set<String> = emptySet(),
        buildLines: Boolean = true,
        groups: List<Grouping.Group> = emptyList(),
        suggestions: List<Relation> = emptyList(),
    ) = buildDedupListState(
        songs = songs,
        scope = DedupScope.ALBUMS,
        expanded = expanded,
        buildLines = buildLines,
        controller = controller,
        enabled = enabled,
        groups = groups,
        suggestions = suggestions,
    )

    @Test
    fun disabledScopeIsIdentityAndBuildLinesFalseSkipsAllocation() {
        val songs = listOf(song("a"), song("b"))
        val controller = FakeController(isEnabled = false)
        val identity = state(controller, enabled = false, songs = songs)
        assertFalse(identity.enabled)
        assertTrue(identity.hidden.isEmpty())
        assertEquals(listOf("a", "b"), identity.lines.map { it.song.id })
        assertTrue(identity.lines.none { it.isGroup || it.representative || it.alternative })
        assertEquals(songs, identity.queue(songs))
        assertEquals(0, controller.candidatesCalls)

        val skipped = state(controller, enabled = false, songs = songs, buildLines = false)
        assertFalse(skipped.enabled)
        assertTrue(skipped.lines.isEmpty())
        assertTrue(skipped.hidden.isEmpty())
        assertEquals(songs, skipped.queue(songs))
        assertEquals(0, controller.candidatesCalls)
    }

    @Test
    fun missingControllerIsIdentityAndNeverTouchesGroups() {
        val songs = listOf(song("a"), song("b"))
        val identity = state(null, enabled = true, songs = songs)
        assertFalse(identity.enabled)
        assertTrue(identity.lines.none { it.isGroup })
        assertEquals(listOf("a", "b"), identity.lines.map { it.song.id })
        assertTrue(identity.hidden.isEmpty())
        assertEquals(songs, identity.queue(songs))

        val skipped = state(null, enabled = true, songs = songs, buildLines = false)
        assertTrue(skipped.lines.isEmpty())
        assertFalse(skipped.enabled)
        assertEquals(songs, skipped.queue(songs))
    }

    @Test
    fun enabledGroupsCollapseToRepresentativeAndExpandedGroupShowsAlternatives() {
        val songs = listOf(song("a"), song("b"), song("c"))
        val groups = listOf(Grouping.Group("a", setOf("a", "b")))
        val controller = FakeController(isEnabled = true, initialGroups = groups)
        val collapsed = state(controller, enabled = true, songs = songs, groups = groups)
        assertTrue(collapsed.enabled)
        assertEquals(listOf("a", "c"), collapsed.lines.map { it.song.id })
        val rep = collapsed.lines.first()
        assertTrue(rep.representative)
        assertTrue(rep.isGroup)
        assertEquals(2, rep.count)
        assertEquals(listOf("b"), rep.alternatives.map { it.id })
        assertEquals("a", rep.groupId)
        assertEquals(setOf("b"), collapsed.hidden)
        assertEquals(listOf("a", "c"), collapsed.queue(songs).map { it.id })
        assertEquals(1, controller.candidatesCalls)
        assertEquals(songs, controller.candidateSongs)

        val expanded = state(controller, enabled = true, songs = songs, expanded = setOf("a"), groups = groups)
        assertEquals(listOf("a", "b", "c"), expanded.lines.map { it.song.id })
        val alternative = expanded.lines[1]
        assertTrue(alternative.alternative)
        assertFalse(alternative.representative)
        assertEquals("a", alternative.groupId)
        assertEquals(setOf("b"), expanded.hidden)
        assertEquals(listOf("a", "c"), expanded.queue(songs).map { it.id })
    }

    @Test
    fun buildLinesFalseStillBuildsLinesWhileEnabled() {
        val songs = listOf(song("a"), song("b"))
        val groups = listOf(Grouping.Group("a", setOf("a", "b")))
        val controller = FakeController(isEnabled = true, initialGroups = groups)
        val result = state(controller, enabled = true, songs = songs, buildLines = false, groups = groups)
        assertTrue(result.enabled)
        assertEquals(listOf("a"), result.lines.map { it.song.id })
        assertEquals(setOf("b"), result.hidden)
    }

    @Test
    fun groupHelpersMatchThePhone() {
        val rep = DedupLine(song("a"), groupId = "g", alternatives = listOf(song("b")), representative = true)
        val alt = DedupLine(song("b"), groupId = "g", alternative = true)
        val lone = DedupLine(song("c"))
        assertNull(lone.groupActionLabel(emptySet()))
        assertEquals(tr(R.string.dedup_versions, 2), rep.groupActionLabel(emptySet()))
        assertEquals(tr(R.string.dedup_off), rep.groupActionLabel(setOf("g")))
        assertEquals(setOf("g"), toggleDedupGroup(emptySet(), "g"))
        assertTrue(toggleDedupGroup(setOf("g"), "g").isEmpty())
        assertEquals(tr(R.string.dedup_versions, 2), rep.badgeText())
        assertEquals(tr(R.string.dedup_group), alt.badgeText())
        assertNull(lone.badgeText())
    }
}
