package com.prism.music

import androidx.room.Room
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.db.PrismDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * Each start forgets only the lyrics misses a look-up no longer honours (over a day old): a fresh "not found" stays, so
 * a start doesn't ask every source again for every song without lyrics. Found lyrics are never touched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LyricsMissesKeptTest {
    @Test fun onlyStaleMissesAreCleared() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), PrismDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val dao = db.lyrics()
            val now = System.currentTimeMillis()
            dao.put(LyricsEntity("fresh", "LRCLIB", synced = false, content = "", fetchedAt = now - 60_000))
            dao.put(LyricsEntity("stale", "LRCLIB", synced = false, content = "", fetchedAt = now - 2 * 86_400_000L))
            dao.put(LyricsEntity("found", "LRCLIB", synced = true, content = "[00:01.00]la", fetchedAt = now - 30 * 86_400_000L))
            dao.clearMisses()
            assertNotNull("a miss from a minute ago stays", dao.get("fresh", "LRCLIB"))
            assertNull("a miss two days old goes", dao.get("stale", "LRCLIB"))
            assertEquals("[00:01.00]la", dao.get("found", "LRCLIB")?.content)
        } finally {
            db.close()
        }
    }
}
