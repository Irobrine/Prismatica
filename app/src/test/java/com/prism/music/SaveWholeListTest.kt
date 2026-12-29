package com.prism.music

import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.ui.screens.LiveCollection
import com.prism.music.ui.screens.wholeList
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 1.9.2: "Save as a file" says Saved only for a whole list. */
@RunWith(RobolectricTestRunner::class)
class SaveWholeListTest {
    private val songs = (1..3).map { Song("song000000$it", "Song $it") }
    private val first = CollectionPage("PLlong", CollectionKind.PLAYLIST, "Long", "", thumbnail = null, songs = songs, continuation = "next")

    @Test fun aListThatStoppedPartwayIsNotSaved() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val live = LiveCollection(first, scope, { throw IOException("offline") }, retryDelayMs = 0L, online = { false })
            assertTrue(runCatching { wholeList(live, "Long") }.isFailure)
        } finally {
            scope.cancel()
        }
    }

    /** A page loads 5,000 songs at most: those are saved, as before. */
    @Test fun aListAtTheMostAPageLoadsIsSaved() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val many = (1..5_000).map { Song("song%07d".format(it), "Song $it") }
            val live = LiveCollection(first.copy(songs = many), scope, { throw IOException("not asked") }, retryDelayMs = 0L)
            assertEquals(5_000, wholeList(live, "Long").size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aWholeListIsSaved() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val live = LiveCollection(first.copy(continuation = null), scope, null)
            assertEquals(songs, wholeList(live, "Long"))
        } finally {
            scope.cancel()
        }
    }
}
