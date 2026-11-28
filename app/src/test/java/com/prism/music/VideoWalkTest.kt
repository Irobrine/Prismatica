package com.prism.music

import com.prism.music.data.VideoWalk
import com.prism.music.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The video walks ("Update music videos", "Prepare music videos"): every music video of the picked set looked at once,
 * its own count (videos looked at of videos to look at) for the row and the notification, a stop that keeps the count,
 * and a tap after it carrying on rather than starting the set over.
 */
class VideoWalkTest {
    private fun video(id: String) = Song(id, "Video $id", isVideo = true)

    @Test fun everyVideoIsLookedAtOnceAndTheCountClears() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val seen = mutableListOf<String>()
            var finished = 0
            val walk = VideoWalk(scope, look = { seen += it.id }, finished = { finished++ })
            walk.start(listOf(video("v1"), video("v2"), video("v2"), Song("plain", "A song")))
            repeat(500) { if (walk.running.value) delay(10) }
            assertEquals("each music video once, a song never", listOf("v1", "v2"), seen)
            assertFalse(walk.running.value)
            assertNull("a finished walk leaves no count behind", walk.progress.value)
            assertEquals("the finished walk told once", 1, finished)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aStopKeepsTheCountAndTheNextTapCarriesOn() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gate = CompletableDeferred<Unit>()
            val seen = mutableListOf<String>()
            val walk = VideoWalk(scope, look = { if (it.id == "v1") gate.await(); seen += it.id })
            walk.start(listOf(video("v1"), video("v2")))
            assertTrue(walk.running.value)
            assertEquals("Videos looked at of videos to look at", 0 to 2, walk.progress.value)
            walk.stop()
            assertFalse(walk.running.value)
            assertEquals("a stopped walk keeps its count", 0 to 2, walk.progress.value)
            gate.complete(Unit)
            walk.resume()
            repeat(500) { if (walk.running.value) delay(10) }
            assertEquals("carried on with the set, not a fresh count", listOf("v1", "v2"), seen)
            assertNull(walk.progress.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun nothingToLookAtFinishesAtOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var ran = false
            val walk = VideoWalk(scope, look = { ran = true })
            walk.start(listOf(Song("plain", "A song")))
            assertFalse(walk.running.value)
            assertFalse(ran)
            assertNull(walk.progress.value)
        } finally {
            scope.cancel()
        }
    }
}
