package desktop.scan.dedup

import com.prism.music.data.dedup.AudioFingerprint
import com.prism.music.data.dedup.Candidate
import com.prism.music.data.dedup.DedupScope
import com.prism.music.data.dedup.DedupScanner
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.DedupPrefs
import com.prism.music.data.prefs.SettingsRepository
import desktop.test.TestSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The phone-equivalent auto-swap watcher and the manager's per-scope override setter. */
class DedupPlaybackTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun song(id: String) = Song(id, "Song $id", listOf(ArtistRef("Artist $id")), durationSec = 120)

    private fun settingsWith(dedup: DedupPrefs): AppSettings {
        val base = AppSettings()
        return base.copy(behavior = base.behavior.copy(dedup = dedup))
    }

    private fun group(vararg ids: String) = com.prism.music.data.dedup.Grouping.Group(ids.minOrNull()!!, ids.toSet())

    @Test
    fun anyScopeEnabledMatchesThePhoneRule() {
        assertFalse(DedupPlayback.anyScopeEnabled(settingsWith(DedupPrefs())))
        assertTrue(DedupPlayback.anyScopeEnabled(settingsWith(DedupPrefs(enabled = true))))
        assertTrue(DedupPlayback.anyScopeEnabled(settingsWith(DedupPrefs(enabled = false, overrides = "songs:true"))))
        assertTrue(
            DedupPlayback.anyScopeEnabled(
                settingsWith(DedupPrefs(enabled = true, overrides = "songs:false,albums:false,playlists:false,local_files:false")),
            ),
        )
        assertFalse(
            DedupPlayback.anyScopeEnabled(
                settingsWith(
                    DedupPrefs(
                        enabled = true,
                        overrides = "songs:false,albums:false,playlists:false,local_files:false,downloads:false",
                    ),
                ),
            ),
        )
    }

    @Test
    fun replacementUsesTheGroupsRepresentativeAndSkipsNonHiddenSongs() {
        val groups = listOf(group("a", "b"))
        val candidates = listOf(
            Candidate("a", isVideo = false),
            Candidate("b", isVideo = false, pinned = true),
        )
        assertEquals("b", DedupPlayback.replacementFor("a", groups, candidates))
        assertNull(DedupPlayback.replacementFor("b", groups, candidates))
        assertNull(DedupPlayback.replacementFor("c", groups, candidates))

        val equal = listOf(Candidate("a", isVideo = false), Candidate("b", isVideo = false))
        assertEquals("a", DedupPlayback.replacementFor("b", groups, equal))
        assertNull(DedupPlayback.replacementFor("a", groups, equal))
    }

    @Test
    fun watcherSwapsOnceWhenPlaybackBecomesHiddenAndDoesNotLoop() = runBlocking {
        val a = song("a")
        val b = song("b")
        val playing = MutableStateFlow<Song?>(b)
        val groups = MutableStateFlow<List<com.prism.music.data.dedup.Grouping.Group>>(emptyList())
        val settings = MutableStateFlow(AppSettings())
        val swapped = ArrayList<Song>()
        val job = launchDedupAutoSwap(
            playing = playing,
            groups = groups,
            settings = settings,
            candidatesFor = { ids -> ids.map { Candidate(it, false) } },
            resolve = { _, target -> if (target == "a") a else b },
            swap = { song ->
                swapped += song
                if (song.id == a.id) playing.value = song
                true
            },
        )
        try {
            // No section hides yet: nothing happens even after the group appears.
            groups.value = listOf(group("a", "b"))
            delay(100)
            assertTrue("no swap while hiding is off", swapped.isEmpty())

            // Turning one section on swaps the hidden version once, and the new representative is left alone.
            settings.value = settingsWith(DedupPrefs(enabled = false, overrides = "songs:true"))
            withTimeout(2_000) { while (swapped.isEmpty()) delay(10) }
            assertEquals(listOf("a"), swapped.map { it.id })
            playing.value = a
            delay(150)
            assertEquals("no second swap for the representative", 1, swapped.size)

            // Playing a hidden version again (later) swaps again.
            playing.value = b
            withTimeout(2_000) { while (swapped.size < 2) delay(10) }
            assertEquals(listOf("a", "a"), swapped.map { it.id })
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun watcherDoesNotRetryALoopWhenSwapFails() = runBlocking {
        val a = song("a")
        val b = song("b")
        val playing = MutableStateFlow<Song?>(b)
        val groups = MutableStateFlow(listOf(group("a", "b")))
        val settings = MutableStateFlow(settingsWith(DedupPrefs(enabled = true)))
        var calls = 0
        val job = launchDedupAutoSwap(
            playing = playing,
            groups = groups,
            settings = settings,
            candidatesFor = { ids -> ids.map { Candidate(it, false) } },
            resolve = { _, _ -> a },
            swap = { calls++; false },
        )
        try {
            withTimeout(2_000) { while (calls == 0) delay(10) }
            // Re-setting the same group and settings does not trigger another attempt for the same (playing, target).
            groups.value = listOf(group("a", "b"))
            playing.value = b
            delay(150)
            assertEquals(1, calls)
        } finally {
            job.cancelAndJoin()
        }
    }

    private class FakeSources : DedupSources {
        val songs = ArrayList<Song>()
        var lookup: List<Song>? = null
        override val playing = MutableStateFlow<Song?>(null)
        val swapped = ArrayList<Song>()
        var swapResult = true
        override val changes: Flow<Unit>? = null
        override fun files() = emptyList<DedupScanner.FileRef>()
        override suspend fun prepare() {}
        override fun knownSongs() = songs.toList()
        override suspend fun songsById(ids: List<String>) = (lookup ?: songs).filter { it.id in ids }
        override fun swapCurrent(song: Song): Boolean {
            swapped += song
            if (swapResult) playing.value = song
            return swapResult
        }
    }

    private val fp = AudioFingerprint(AudioFingerprint.VERSION, 30_000, 16_000, LongArray(80) { i -> (1L shl 32) or i.toLong() })

    private fun <T> withManager(
        sources: FakeSources,
        settings: SettingsRepository,
        block: suspend (DedupManager, CoroutineScope) -> T,
    ): T = runBlocking {
        val dataDir = tmp.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = DedupManager(
            dataDir = dataDir,
            settings = settings,
            scope = scope,
            sources = sources,
            fingerprint = { fp },
            watchSources = false,
        )
        try {
            block(manager, scope)
        } finally {
            scope.cancel()
            scope.coroutineContext.job.join()
            manager.close()
        }
    }

    private suspend fun await(timeoutMs: Long = 3_000, cond: () -> Boolean) {
        withTimeout(timeoutMs) { while (!cond()) delay(10) }
    }

    @Test
    fun managerSetOverrideStoresPageChoiceInSharedSettings() {
        val settings = TestSettings.fresh()
        val sources = FakeSources()
        withManager(sources, settings) { manager, _ ->
            manager.setOverride(DedupScope.SONGS, false)
            await { "songs:false" in settings.current.behavior.dedup.overrides }
            assertFalse(manager.enabled(DedupScope.SONGS))
            assertFalse(manager.enabled(DedupScope.ALBUMS))

            manager.setOverride(DedupScope.SONGS, true)
            await { "songs:true" in settings.current.behavior.dedup.overrides }
            assertTrue(manager.enabled(DedupScope.SONGS))

            manager.setOverride(DedupScope.SONGS, null)
            await { "songs:" !in settings.current.behavior.dedup.overrides }
            assertFalse(manager.enabled(DedupScope.SONGS))
        }
    }

    @Test
    fun managerAutoSwapsUsingSourcesPlayingAndSwapCurrent() {
        val settings = TestSettings.fresh()
        val sources = FakeSources().apply {
            songs += listOf(song("a"), song("b"))
            playing.value = song("b")
        }
        withManager(sources, settings) { manager, _ ->
            manager.setOverride(DedupScope.SONGS, true)
            await { "songs:true" in settings.current.behavior.dedup.overrides }
            manager.refresh()
            manager.addManual("a", "b")
            await { sources.swapped.isNotEmpty() }
            assertEquals(listOf("a"), sources.swapped.map { it.id })
        }
    }

    @Test
    fun managerAutoSwapKeepsWorkingWhenSongsByIdIsTheOnlyLookup() {
        val settings = TestSettings.fresh()
        val a = song("a")
        val b = song("b")
        val sources = FakeSources().apply {
            // knownSongs stays empty; songsById is the fallback the manager uses to find the representative's metadata.
            playing.value = b
            lookup = listOf(a, b)
        }
        withManager(sources, settings) { manager, _ ->
            manager.setOverride(DedupScope.ALBUMS, true)
            await { "albums:true" in settings.current.behavior.dedup.overrides }
            manager.refresh()
            // Adding a file makes the scan ids include both songs so a group can form without knownSongs.
            manager.addManual("a", "b")
            await { sources.swapped.isNotEmpty() }
            assertEquals(listOf("a"), sources.swapped.map { it.id })
            assertEquals("Song a", sources.swapped.single().title)
        }
    }
}
