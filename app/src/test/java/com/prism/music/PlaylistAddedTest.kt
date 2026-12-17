package com.prism.music

import com.prism.music.data.PlaylistAdded
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * YouTube Music playlist rows don't expose when a song was added, so Date added uses when Prism first saw it in the
 * playlist: once, kept on later reads, forgotten when it leaves (or is removed here), and stored across starts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PlaylistAddedTest {
    private var now = 100L
    private lateinit var store: PlaylistAdded

    @Before fun setUp() {
        store = PlaylistAdded(RuntimeEnvironment.getApplication()) { now }
        store.clear()
    }

    @After fun clean() = store.clear()

    @Test fun firstTimeSeenIsKeptAndRemovalsForgetIt() {
        store.observe("PL1", listOf("a", "b"), complete = true)
        assertEquals(mapOf("a" to 100L, "b" to 100L), store.times("VLPL1"))

        now = 200L
        store.observe("VLPL1", listOf("b", "c"), complete = true)
        assertEquals("b keeps its first time; a left the playlist; c is new", mapOf("b" to 100L, "c" to 200L), store.times("PL1"))

        now = 300L
        store.observe("PL1", listOf("c", "d"), complete = false)
        assertEquals("a partial read adds without forgetting b", mapOf("b" to 100L, "c" to 200L, "d" to 300L), store.times("PL1"))

        now = 400L
        store.noteAdded("PL1", listOf("b", "e"))
        assertEquals("an addition here keeps b's old time and adds e now", 100L, store.times("PL1")["b"])
        assertEquals(400L, store.times("PL1")["e"])

        now = 500L
        store.noteRemoved("PL1", listOf("b"))
        store.noteAdded("PL1", listOf("b"))
        assertEquals("removed here and put back is a new addition", 500L, store.times("PL1")["b"])

        now = 600L
        store.noteAdded("PL1", listOf("f"))
        val again = PlaylistAdded(RuntimeEnvironment.getApplication())
        assertEquals(
            mapOf("b" to 500L, "c" to 200L, "d" to 300L, "e" to 400L, "f" to 600L),
            again.times("PL1"),
        )
        assertTrue(again.times.value["PL1"]?.isNotEmpty() == true)

        now = 700L
        store.observe("PL1", listOf("c"), complete = true)
        assertEquals("a whole read drops what is no longer there", mapOf("c" to 200L), store.times("PL1"))

        store.clear()
        assertEquals(emptyMap<String, Long>(), store.times("PL1"))
    }

    @Test fun repopulateMakesTheTopSongLatestAndStartsAtTheBottom() {
        now = 1_000L
        store.observe("PL1", listOf("a", "b"), complete = true)
        store.repopulate("VLPL1", listOf("top", "middle", "bottom"))
        assertEquals(
            "bottom begins earliest, each step up is 1 ms newer with no waiting, top is now",
            mapOf("bottom" to 998L, "middle" to 999L, "top" to 1_000L),
            store.times("PL1"),
        )
        assertEquals(
            "kept on the phone",
            store.times("PL1"),
            PlaylistAdded(RuntimeEnvironment.getApplication()).times("PL1"),
        )

        now = 2_000L
        store.observe("PL1", listOf("top", "middle", "bottom"), complete = true)
        assertEquals(
            "later reads keep the repopulated order",
            mapOf("top" to 1_000L, "middle" to 999L, "bottom" to 998L),
            store.times("PL1"),
        )

        now = 3_000L
        store.repopulate("PL1", listOf("top", "new"))
        assertEquals(mapOf("top" to 3_000L, "new" to 2_999L), store.times("PL1"))

        store.repopulate("PL1", emptyList())
        assertEquals("an empty playlist has no kept times", emptyMap<String, Long>(), store.times("PL1"))
    }
}
