package com.prism.music.bridge

import com.prism.music.data.model.Song
import com.prism.music.playback.QueueEntry
import org.junit.Assert.assertEquals
import org.junit.Test

/** The queue the PC shows: in play order, as Up next shows it. */
class QueueViewTest {
    private fun queue(n: Int) = List(n) { QueueEntry(it, Song(id = "s$it", title = "Song $it"), "u$it") }

    /** Played, then the one playing, then what's to come (shuffle's order, not the queue's). */
    @Test fun followsPlayOrder() {
        val v = QueueView.of(queue(5), played = listOf(3, 0), current = 4, next = listOf(1, 2))
        assertEquals(listOf("u3", "u0", "u4", "u1", "u2"), v.uids)
        assertEquals(2, v.current)
    }

    /** Songs the order doesn't know yet still count (after the rest), so the count is the queue's. */
    @Test fun keepsEverySong() {
        val v = QueueView.of(queue(4), played = emptyList(), current = 0, next = listOf(2))
        assertEquals(listOf("u0", "u2", "u1", "u3"), v.uids)
        assertEquals(0, v.current)
    }

    /** An empty queue: nothing, and no song playing. */
    @Test fun emptyQueue() {
        val v = QueueView.of(emptyList(), emptyList(), 0, emptyList())
        assertEquals(0, v.entries.size)
        assertEquals(-1, v.current)
    }

    /** Moving on doesn't change the list (the same uids): only the place. */
    @Test fun movingOnKeepsTheList() {
        val a = QueueView.of(queue(3), played = listOf(0), current = 1, next = listOf(2))
        val b = QueueView.of(queue(3), played = listOf(0, 1), current = 2, next = emptyList())
        assertEquals(a.uids, b.uids)
        assertEquals(1, a.current)
        assertEquals(2, b.current)
    }
}
