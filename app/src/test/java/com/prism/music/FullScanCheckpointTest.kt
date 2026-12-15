package com.prism.music

import android.app.Application
import android.net.Uri
import androidx.datastore.preferences.core.booleanPreferencesKey
import com.prism.music.data.FullScan
import com.prism.music.data.MeasureSongs
import com.prism.music.data.local.LocalMusic
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.scan.FullScanSnapshot
import com.prism.music.data.scan.LyricsScanSnapshot
import com.prism.music.data.scan.ScanCheckpointStore
import com.prism.music.data.scan.ScanState
import com.prism.music.data.scan.SongPairSnapshot
import com.prism.music.data.scan.SongsScanSnapshot
import com.prism.music.data.scan.scanJson
import com.prism.music.ui.screens.settings.MeasureScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** FullScan's durable record resumes the interrupted child, but never takes up a listener-stopped scan. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FullScanCheckpointTest {
    private lateinit var c: AppContainer
    private lateinit var scope: CoroutineScope
    private lateinit var scan: FullScan

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        c = AppContainer(app)
        listOf(
            ScanCheckpointStore.FULL_SCAN, ScanCheckpointStore.VIDEOS, ScanCheckpointStore.LYRICS,
            ScanCheckpointStore.ANALYSE, ScanCheckpointStore.MEASURE, ScanCheckpointStore.DEDUP,
        ).forEach(c.scanCheckpoints::clear)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scan = FullScan(c, scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        lazyOf(c).closeAfterTest()
    }

    @Test
    fun activeCheckpointResumesTheSameChildStep() = runBlocking {
        val measuring = CompletableDeferred<Unit>()
        val work = MeasureSongs(
            scope,
            measure = { _, _, _ ->
                measuring.complete(Unit)
                awaitCancellation()
            },
            measured = { _, _ -> false },
            formOf = { it },
            unmetered = { true },
            checkpoints = c.scanCheckpoints,
            checkpointKind = ScanCheckpointStore.ANALYSE,
        )
        setLazy(c, "analyseSongs", work)
        val runId = ScanCheckpointStore.newRunId()
        val child = SongsScanSnapshot(listOf(SongPairSnapshot("form", "song")), cellular = false)
        c.scanCheckpoints.save(
            ScanCheckpointStore.ANALYSE, ScanState.RUNNING,
            scanJson.encodeToString(SongsScanSnapshot.serializer(), child), ScanCheckpointStore.OWNER_FULL_SCAN,
            runId = runId,
        )
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.LIBRARY.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false),
            runId = runId,
        )

        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { measuring.await() }

        assertEquals(FullScan.Step.ANALYSE, scan.state.value?.step)
        assertTrue(scan.running.value)
        val saved = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
        assertEquals(ScanState.RUNNING, saved?.state)
        assertEquals(runId, saved?.runId)
        assertEquals(0, saved?.data?.let { scanJson.decodeFromString(FullScanSnapshot.serializer(), it).at })
        val childCheckpoint = c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, childCheckpoint?.owner)
        assertEquals(runId, childCheckpoint?.runId)

        scan.stop()
        assertEquals(ScanState.STOPPED, c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)?.state)
        assertEquals(ScanState.STOPPED, c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)?.state)
        assertFalse(scan.running.value)
    }

    @Test
    fun doneChildIsSkippedAndParentDurablyAdvances() = runBlocking {
        val measuring = CompletableDeferred<Unit>()
        val runId = ScanCheckpointStore.newRunId()
        setLazy(c, "measureSongs", blockingWork(ScanCheckpointStore.MEASURE) { _, _ -> measuring.complete(Unit) })
        saveSongsChild(
            ScanCheckpointStore.ANALYSE, ScanState.DONE,
            SongsScanSnapshot(listOf(SongPairSnapshot("analysed", "song")), cellular = false), runId = runId,
        )
        saveSongsChild(
            ScanCheckpointStore.MEASURE, ScanState.RUNNING,
            SongsScanSnapshot(listOf(SongPairSnapshot("form", "song")), cellular = false), runId = runId,
        )
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(
                MeasureScope.LIBRARY.name, listOf(FullScan.Step.ANALYSE.name, FullScan.Step.MEASURE.name), 0,
                cellular = false,
            ),
            runId = runId,
        )

        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { measuring.await() }

        assertEquals(FullScan.Step.MEASURE, scan.state.value?.step)
        val parent = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
        assertEquals(ScanState.RUNNING, parent?.state)
        assertEquals(runId, parent?.runId)
        assertEquals(1, parent?.data?.let { scanJson.decodeFromString(FullScanSnapshot.serializer(), it).at })
        val analysed = c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)
        assertEquals(ScanState.DONE, analysed?.state)
        assertEquals(runId, analysed?.runId)

        scan.stop()
        assertEquals(ScanState.STOPPED, c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)?.state)
    }

    @Test
    fun staleDoneChildFromAnotherRunStartsFresh() = runBlocking {
        val song = putPhoneSong()
        val runId = ScanCheckpointStore.newRunId()
        val started = CompletableDeferred<String>()
        setLazy(c, "analyseSongs", blockingWork(ScanCheckpointStore.ANALYSE) { form, _ -> started.complete(form) })
        saveSongsChild(
            ScanCheckpointStore.ANALYSE, ScanState.DONE,
            SongsScanSnapshot(listOf(SongPairSnapshot("already-done", "already-done")), cellular = false),
            runId = "$runId-stale",
        )
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.PHONE.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false),
            runId = runId,
        )

        assertTrue(scan.restoreInterrupted())
        assertEquals(song.id, withTimeout(5_000) { started.await() })

        val child = c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)
        assertEquals(ScanState.RUNNING, child?.state)
        assertEquals(runId, child?.runId)
        assertEquals(song.id, child?.data?.let {
            scanJson.decodeFromString(SongsScanSnapshot.serializer(), it).pairs.single().song
        })

        scan.stop()
    }

    @Test
    fun staleRunningChildFromAnotherRunIsNotAdopted() = runBlocking {
        val song = putPhoneSong()
        val runId = ScanCheckpointStore.newRunId()
        val staleRunId = "$runId-stale"
        val starts = Channel<String>(Channel.UNLIMITED)
        val work = blockingWork(ScanCheckpointStore.ANALYSE) { form, _ -> starts.send(form) }
        setLazy(c, "analyseSongs", work)
        work.start(
            listOf("stale" to "stale"), network = false, owner = ScanCheckpointStore.OWNER_FULL_SCAN,
            runId = staleRunId,
        )
        assertEquals("stale", withTimeout(5_000) { starts.receive() })
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.PHONE.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false),
            runId = runId,
        )

        assertTrue(scan.restoreInterrupted())
        assertEquals(song.id, withTimeout(5_000) { starts.receive() })

        val child = c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)
        assertEquals(ScanState.RUNNING, child?.state)
        assertEquals(runId, child?.runId)
        assertEquals(song.id, child?.data?.let {
            scanJson.decodeFromString(SongsScanSnapshot.serializer(), it).pairs.single().song
        })

        scan.stop()
    }

    @Test
    fun networkPausedLyricsChildIsSkippedOnProcessRestore() {
        val runId = ScanCheckpointStore.newRunId()
        val lyrics = LyricsScanSnapshot(
            listOf(Song("local:lyrics", "Lyrics", listOf(ArtistRef("Artist")), durationSec = 60)),
            total = 1, skipWait = true,
        )
        c.scanCheckpoints.save(
            ScanCheckpointStore.LYRICS, ScanState.PAUSED,
            scanJson.encodeToString(LyricsScanSnapshot.serializer(), lyrics), ScanCheckpointStore.OWNER_FULL_SCAN,
            runId = runId,
        )
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.LIBRARY.name, listOf(FullScan.Step.LYRICS.name), 0, cellular = false),
            runId = runId,
        )

        assertFalse(scan.restoreInterrupted())
        assertNull(scan.state.value)
        assertFalse(scan.running.value)
        assertEquals(ScanState.PAUSED, c.scanCheckpoints.load(ScanCheckpointStore.LYRICS)?.state)
        val parent = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
        assertEquals(ScanState.DONE, parent?.state)
        assertEquals(runId, parent?.runId)
    }

    @Test
    fun wrongOwnerRunningChildIsNotAdopted() = runBlocking {
        val song = putPhoneSong()
        val runId = ScanCheckpointStore.newRunId()
        val measuredForm = CompletableDeferred<String>()
        setLazy(c, "analyseSongs", blockingWork(ScanCheckpointStore.ANALYSE) { form, _ -> measuredForm.complete(form) })
        saveSongsChild(
            ScanCheckpointStore.ANALYSE, ScanState.RUNNING,
            SongsScanSnapshot(listOf(SongPairSnapshot("foreign", "foreign")), cellular = false),
            owner = "standalone", runId = runId,
        )
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.PHONE.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false),
            runId = runId,
        )

        assertTrue(scan.restoreInterrupted())
        assertEquals(song.id, withTimeout(5_000) { measuredForm.await() })

        val child = c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)
        assertEquals(ScanState.RUNNING, child?.state)
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, child?.owner)
        assertEquals(runId, child?.runId)
        assertEquals(song.id, child?.data?.let {
            scanJson.decodeFromString(SongsScanSnapshot.serializer(), it).pairs.single().song
        })

        scan.stop()
    }

    @Test
    fun savedCellularChoiceIsUsedAfterSettingChanges() = runBlocking {
        val song = putPhoneSong()
        val runId = ScanCheckpointStore.newRunId()
        val network = CompletableDeferred<Boolean>()
        setLazy(c, "analyseSongs", blockingWork(ScanCheckpointStore.ANALYSE, unmetered = false) { _, online ->
            network.complete(online)
        })
        setCellular(true)
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.PHONE.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = true),
            runId = runId,
        )
        setCellular(false)

        assertTrue(scan.restoreInterrupted())
        assertTrue(withTimeout(5_000) { network.await() })

        val parent = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
        assertEquals(runId, parent?.runId)
        assertTrue(parent?.data?.let { scanJson.decodeFromString(FullScanSnapshot.serializer(), it).cellular } == true)
        val child = c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)
        assertEquals(runId, child?.runId)
        assertTrue(child?.data?.let { scanJson.decodeFromString(SongsScanSnapshot.serializer(), it).cellular } == true)
        assertEquals(song.id, child?.data?.let {
            scanJson.decodeFromString(SongsScanSnapshot.serializer(), it).pairs.single().song
        })

        scan.stop()
    }

    @Test
    fun manualResumeDoesNotSkipStoppedChild() = runBlocking {
        val song = putPhoneSong()
        val runId = ScanCheckpointStore.newRunId()
        val starts = Channel<String>(Channel.UNLIMITED)
        setLazy(c, "analyseSongs", blockingWork(ScanCheckpointStore.ANALYSE) { form, _ -> starts.send(form) })
        saveSongsChild(
            ScanCheckpointStore.ANALYSE, ScanState.RUNNING,
            SongsScanSnapshot(listOf(SongPairSnapshot(song.id, song.id)), cellular = false), runId = runId,
        )
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.PHONE.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false),
            runId = runId,
        )

        assertTrue(scan.restoreInterrupted())
        assertEquals(song.id, withTimeout(5_000) { starts.receive() })
        scan.stop()
        assertEquals(ScanState.STOPPED, c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)?.state)

        scan.resume()
        assertEquals(song.id, withTimeout(5_000) { starts.receive() })
        val resumedParent = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
        val resumedChild = c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)
        assertEquals(ScanState.RUNNING, resumedParent?.state)
        assertEquals(ScanState.RUNNING, resumedChild?.state)
        assertNotNull(resumedParent?.runId)
        assertNotEquals(runId, resumedParent?.runId)
        assertEquals(resumedParent?.runId, resumedChild?.runId)

        // A Stop delivered late for the old execution cannot stop this replacement or rewrite its child.
        scan.stop(expectedRunId = runId)
        assertTrue(scan.running.value)
        assertEquals(ScanState.RUNNING, c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)?.state)
        assertEquals(ScanState.RUNNING, c.scanCheckpoints.load(ScanCheckpointStore.ANALYSE)?.state)

        scan.stop(expectedRunId = resumedParent?.runId)
        assertFalse(scan.running.value)
    }

    @Test
    fun naturalCompletionFinishesParentCheckpoint() = runBlocking {
        setLazy(
            c, "analyseSongs", MeasureSongs(
                scope,
                measure = { _, _, _ -> },
                measured = { _, _ -> true },
                formOf = { it },
                unmetered = { false },
                checkpoints = c.scanCheckpoints,
                checkpointKind = ScanCheckpointStore.ANALYSE,
            ),
        )
        val runId = ScanCheckpointStore.newRunId()
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.PHONE.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false),
            runId = runId,
        )

        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }

        assertNull(scan.state.value)
        val parent = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
        assertEquals(ScanState.DONE, parent?.state)
        assertEquals(runId, parent?.runId)
        assertEquals(0, parent?.data?.let { scanJson.decodeFromString(FullScanSnapshot.serializer(), it).at })
    }

    @Test
    fun legacyRunningCheckpointGetsADurableRunId() = runBlocking {
        saveFullScan(
            ScanState.RUNNING,
            FullScanSnapshot(MeasureScope.PHONE.name, listOf(FullScan.Step.ANALYSE.name), 0, cellular = false),
            runId = null,
        )

        assertTrue(scan.restoreInterrupted())
        withTimeout(5_000) { scan.running.first { !it } }

        val parent = c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)
        assertEquals(ScanState.DONE, parent?.state)
        assertNotNull(parent?.runId)
    }

    @Test
    fun listenerStoppedOrPausedCheckpointIsNotRestored() {
        for (state in listOf(ScanState.STOPPED, ScanState.PAUSED)) {
            saveFullScan(
                state, FullScanSnapshot(MeasureScope.LIBRARY.name, listOf(FullScan.Step.LYRICS.name), 0, cellular = false),
                runId = ScanCheckpointStore.newRunId(),
            )

            assertFalse(scan.restoreInterrupted())
            assertNull(scan.state.value)
            assertFalse(scan.running.value)
            assertEquals(state, c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN)?.state)
        }
    }

    @Test
    fun emptyRunningCheckpointIsCleared() {
        saveFullScan(
            ScanState.RUNNING, FullScanSnapshot(MeasureScope.LIBRARY.name, emptyList(), 0, cellular = false),
            runId = ScanCheckpointStore.newRunId(),
        )

        assertFalse(scan.restoreInterrupted())
        assertNull(c.scanCheckpoints.load(ScanCheckpointStore.FULL_SCAN))
    }

    private fun blockingWork(
        kind: String,
        unmetered: Boolean = false,
        onStart: suspend (form: String, network: Boolean) -> Unit = { _, _ -> },
    ): MeasureSongs = MeasureSongs(
        scope,
        measure = { form, _, network ->
            onStart(form, network)
            awaitCancellation()
        },
        measured = { _, _ -> false },
        formOf = { it },
        unmetered = { unmetered },
        checkpoints = c.scanCheckpoints,
        checkpointKind = kind,
    )

    private fun saveSongsChild(
        kind: String, state: ScanState, snapshot: SongsScanSnapshot, runId: String?,
        owner: String? = ScanCheckpointStore.OWNER_FULL_SCAN,
    ) {
        c.scanCheckpoints.save(
            kind, state, scanJson.encodeToString(SongsScanSnapshot.serializer(), snapshot), owner, runId = runId,
        )
    }

    private fun putPhoneSong(): Song {
        val song = Song("local:checkpoint", "Phone song", listOf(ArtistRef("Artist")), durationSec = 60)
        c.localMusic.putTracksForTests(
            listOf(
                LocalMusic.Track(
                    song = song, uri = Uri.EMPTY, albumId = 0, trackNumber = 1, year = 0, addedAt = 0,
                    mime = "audio/mpeg", size = 0,
                ),
            ),
        )
        return song
    }

    private suspend fun setCellular(value: Boolean) {
        val key = booleanPreferencesKey("mix_tempo_cellular")
        c.settings.editNow { it[key] = value }
        withTimeout(5_000) { c.settings.flow.first { it.mixTempoOnCellular == value } }
    }

    private fun saveFullScan(state: ScanState, snapshot: FullScanSnapshot, runId: String?) {
        c.scanCheckpoints.save(
            ScanCheckpointStore.FULL_SCAN, state, scanJson.encodeToString(FullScanSnapshot.serializer(), snapshot),
            runId = runId,
        )
    }

    private fun setLazy(instance: Any, property: String, value: Any) {
        val field = instance.javaClass.getDeclaredField("$property\$delegate").apply { isAccessible = true }
        field.set(instance, lazy { value })
    }
}
