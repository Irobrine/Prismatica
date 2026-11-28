package com.prism.music

import com.prism.music.data.VideoMatchWalk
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Update music videos": the walk looks at every music video in the set once, keeps the song it finds, keeps nothing for
 * one with no separate song, and counts the videos it looked at (of the videos to look at) for its progress.
 */
class VideoMatchWalkTest {
    private fun video(id: String) = Song(id, "Video $id", isVideo = true)

    @Test fun everyVideoIsLookedAtOnceAndItsSongKept() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val seen = mutableListOf<String>()
            val applied = mutableMapOf<String, Song>()
            val walk = VideoMatchWalk(scope, find = { video ->
                seen += video.id
                if (video.id == "v2") null else Song("s-${video.id}", "Song of ${video.id}")
            }) { videoId, song -> applied[videoId] = song }
            val songs = listOf(video("v1"), video("v2"), video("v3"), video("v3"), Song("plain", "A song"))
            walk.start(songs)
            repeat(500) { if (walk.running.value) delay(10) }
            assertEquals("a music video once, a song never", listOf("v1", "v2", "v3"), seen)
            assertEquals("only the ones with a song", setOf("v1", "v3"), applied.keys)
            assertEquals(Song("s-v1", "Song of v1"), applied["v1"])
            assertFalse(walk.running.value)
            assertEquals("videos looked at of videos to look at", 3 to 3, walk.progress.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aStopEndsTheWalk() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gate = CompletableDeferred<Unit>()
            val applied = mutableMapOf<String, Song>()
            val walk = VideoMatchWalk(scope, find = { video -> gate.await(); Song("s-${video.id}", "Song") }) { id, song -> applied[id] = song }
            walk.start(listOf(video("v1"), video("v2")))
            assertTrue(walk.running.value)
            walk.stop()
            assertFalse(walk.running.value)
            assertEquals(null, walk.progress.value)
            assertEquals(emptyMap<String, Song>(), applied)
        } finally {
            scope.cancel()
        }
    }

    @Test fun nothingToLookAtFinishesAtOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var ran = false
            val walk = VideoMatchWalk(scope, find = { ran = true; null }) { _, _ -> }
            walk.start(listOf(Song("plain", "A song")))
            assertFalse(walk.running.value)
            assertFalse(ran)
        } finally {
            scope.cancel()
        }
    }
}
