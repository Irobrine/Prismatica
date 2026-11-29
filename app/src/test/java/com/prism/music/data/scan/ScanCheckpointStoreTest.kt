package com.prism.music.data.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScanCheckpointStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun store() = ScanCheckpointStore(File(folder.root, ScanCheckpointStore.DIR))

    @Test fun `only running records are offered for restore`() {
        val store = store()
        store.save(ScanCheckpointStore.ANALYSE, ScanState.RUNNING, "analysis")
        store.save(ScanCheckpointStore.MEASURE, ScanState.STOPPED, "measure")
        store.save(ScanCheckpointStore.LYRICS, ScanState.PAUSED, "lyrics")

        assertEquals(setOf(ScanCheckpointStore.ANALYSE), store.runningKinds())
        assertEquals(ScanState.STOPPED, store.load(ScanCheckpointStore.MEASURE)?.state)
        assertEquals(ScanState.PAUSED, store.load(ScanCheckpointStore.LYRICS)?.state)
    }

    @Test fun `reading the same record twice keeps its timestamp`() {
        val store = store()
        store.save(ScanCheckpointStore.MEASURE, ScanState.RUNNING, "remaining", runId = "stable-run")

        assertEquals(store.load(ScanCheckpointStore.MEASURE), store.load(ScanCheckpointStore.MEASURE))
    }

    @Test fun `a replacement is atomic and keeps its owner and payload`() {
        val store = store()
        store.save(ScanCheckpointStore.DEDUP, ScanState.RUNNING, "old")
        store.save(ScanCheckpointStore.DEDUP, ScanState.RUNNING, "new", ScanCheckpointStore.OWNER_FULL_SCAN)

        val saved = store.load(ScanCheckpointStore.DEDUP)
        assertEquals("new", saved?.data)
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, saved?.owner)
        assertFalse(File(folder.root, ScanCheckpointStore.DIR + "/" + ScanCheckpointStore.DEDUP + ".tmp").exists())
    }

    @Test fun `finish keeps the payload for a parent but is not restorable`() {
        val store = store()
        val runId = ScanCheckpointStore.newRunId()
        store.save(ScanCheckpointStore.ANALYSE, ScanState.RUNNING, "remaining", ScanCheckpointStore.OWNER_FULL_SCAN, runId)
        store.finish(ScanCheckpointStore.ANALYSE)

        val saved = store.load(ScanCheckpointStore.ANALYSE)
        assertEquals(ScanState.DONE, saved?.state)
        assertEquals("remaining", saved?.data)
        assertEquals(ScanCheckpointStore.OWNER_FULL_SCAN, saved?.owner)
        assertEquals(runId, saved?.runId)
        assertTrue(store.runningKinds().isEmpty())
    }

    @Test fun `a terminal run cannot be resurrected by a late running write`() {
        val store = store()
        val runId = "stopped-run"
        store.save(ScanCheckpointStore.VIDEOS, ScanState.RUNNING, "videos", runId = runId)
        assertTrue(store.stopIfRun(ScanCheckpointStore.VIDEOS, runId, ScanState.STOPPED))

        store.save(ScanCheckpointStore.VIDEOS, ScanState.RUNNING, "late", runId = runId)
        assertEquals(ScanState.STOPPED, store.load(ScanCheckpointStore.VIDEOS)?.state)
        assertEquals("videos", store.load(ScanCheckpointStore.VIDEOS)?.data)

        store.save(ScanCheckpointStore.VIDEOS, ScanState.RUNNING, "replacement", runId = "new-run")
        assertEquals(ScanState.RUNNING, store.load(ScanCheckpointStore.VIDEOS)?.state)
        assertEquals("new-run", store.load(ScanCheckpointStore.VIDEOS)?.runId)
    }

    @Test fun `conditional clear leaves a replacement alone`() {
        val store = store()
        store.save(ScanCheckpointStore.LYRICS, ScanState.RUNNING, "old", runId = "old-run")
        store.save(ScanCheckpointStore.LYRICS, ScanState.RUNNING, "new", runId = "new-run")

        assertFalse(store.clearIfRun(ScanCheckpointStore.LYRICS, "old-run"))
        assertEquals("new", store.load(ScanCheckpointStore.LYRICS)?.data)
        assertTrue(store.clearIfRun(ScanCheckpointStore.LYRICS, "new-run"))
        assertNull(store.load(ScanCheckpointStore.LYRICS))

        store.save(ScanCheckpointStore.LYRICS, ScanState.RUNNING, "stopped", runId = "stopped-run")
        store.stopIfRun(ScanCheckpointStore.LYRICS, "stopped-run", ScanState.PAUSED)
        assertFalse(store.clearIfRun(ScanCheckpointStore.LYRICS, "stopped-run", ScanState.RUNNING))
        assertEquals(ScanState.PAUSED, store.load(ScanCheckpointStore.LYRICS)?.state)
    }

    @Test fun `a delayed stop cannot overwrite a replacement run`() {
        val store = store()
        val oldRun = ScanCheckpointStore.newRunId()
        val newRun = ScanCheckpointStore.newRunId()
        store.save(ScanCheckpointStore.MEASURE, ScanState.RUNNING, "old", runId = oldRun)
        store.save(ScanCheckpointStore.MEASURE, ScanState.RUNNING, "new", runId = newRun)

        assertFalse(store.stopIfRun(ScanCheckpointStore.MEASURE, oldRun, ScanState.STOPPED))
        assertEquals(ScanState.RUNNING, store.load(ScanCheckpointStore.MEASURE)?.state)
        assertEquals("new", store.load(ScanCheckpointStore.MEASURE)?.data)
        assertEquals(newRun, store.load(ScanCheckpointStore.MEASURE)?.runId)

        assertTrue(store.stopIfRun(ScanCheckpointStore.MEASURE, newRun, ScanState.STOPPED))
        val stopped = store.load(ScanCheckpointStore.MEASURE)
        assertEquals(ScanState.STOPPED, stopped?.state)
        assertEquals("new", stopped?.data)
        assertEquals(newRun, stopped?.runId)
    }

    @Test fun `clear removes the restart record`() {
        val store = store()
        store.save(ScanCheckpointStore.VIDEOS, ScanState.RUNNING, "videos")
        store.clear(ScanCheckpointStore.VIDEOS)

        assertNull(store.load(ScanCheckpointStore.VIDEOS))
        assertTrue(store.runningKinds().isEmpty())
    }

    @Test fun `corrupt and unknown-version records are ignored`() {
        val store = store()
        val dir = File(folder.root, ScanCheckpointStore.DIR).apply { mkdirs() }
        File(dir, ScanCheckpointStore.MEASURE + ".json").writeText("{not json")
        File(dir, ScanCheckpointStore.ANALYSE + ".json").writeText(
            """{"version":999,"kind":"analyse_songs","state":"RUNNING","data":"old"}""",
        )

        assertNull(store.load(ScanCheckpointStore.MEASURE))
        assertNull(store.load(ScanCheckpointStore.ANALYSE))
        assertTrue(store.runningKinds().isEmpty())
    }
}
