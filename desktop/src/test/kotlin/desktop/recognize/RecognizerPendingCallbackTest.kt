package desktop.recognize

import com.prism.music.data.db.RecognitionDao
import com.prism.music.data.db.RecognitionEntity
import com.prism.music.data.recognize.ShazamResult
import com.prism.music.data.recognize.ShazamSignature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** The pending-found callback fires only for offline lookups, after the row is stored, and never breaks the lookup. */
class RecognizerPendingCallbackTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun cleanUp() = scope.cancel()

    private class MemoryDao : RecognitionDao {
        val rows = MutableStateFlow<List<RecognitionEntity>>(emptyList())
        private var next = 1L
        override fun historyFlow(): Flow<List<RecognitionEntity>> = rows.map { r -> r.filter { it.status != "none" } }
        override suspend fun pending() = rows.value.filter { it.status == "pending" }.sortedBy { it.at }
        override suspend fun insert(r: RecognitionEntity): Long { val id = next++; rows.value = rows.value + r.copy(id = id); return id }
        override suspend fun put(r: RecognitionEntity) { rows.value = rows.value.map { if (it.id == r.id) r else it } }
        override suspend fun delete(id: Long) { rows.value = rows.value.filter { it.id != id } }
    }

    private val match = ShazamResult.Match("Made-up Title", "Made-up Artist", null, null, "k", null, null)

    private fun signature(): String {
        val samples = ShortArray(16_000 * 4) { (((it % 200) - 100) * 100).toShort() }
        return Base64.getEncoder().encodeToString(ShazamSignature.of(samples).encode())
    }

    @Test fun aPendingLookupStoresTheRowThenCallsBackOnce() = runBlocking {
        val dao = MemoryDao()
        dao.insert(RecognitionEntity(at = 10, status = "pending", signature = signature()))
        val callbacks = ArrayList<Pair<RecognitionEntity, String>>()
        val r = DesktopRecognizer(
            microphone = Microphone { throw AssertionError("not opened") },
            lookup = { match },
            findSong = { null },
            history = { dao },
            scope = scope,
            onPendingFound = { row -> callbacks += row to dao.rows.value.single().status },
        )
        assertEquals(1, r.lookUpPending())
        assertEquals(1, callbacks.size)
        assertEquals("found", callbacks.single().first.status)
        assertEquals("Made-up Title", callbacks.single().first.title)
        assertEquals("the row was stored before the callback", "found", callbacks.single().second)
        // Looking again finds nothing pending, so no second callback.
        assertEquals(0, r.lookUpPending())
        assertEquals(1, callbacks.size)
    }

    @Test fun aThrowingCallbackDoesNotStopTheLookup() = runBlocking {
        val dao = MemoryDao()
        dao.insert(RecognitionEntity(at = 10, status = "pending", signature = signature()))
        val r = DesktopRecognizer(
            microphone = Microphone { throw AssertionError("not opened") },
            lookup = { match },
            findSong = { null },
            history = { dao },
            scope = scope,
            onPendingFound = { throw IllegalStateException("made-up callback failure") },
        )
        assertEquals(1, r.lookUpPending())
        assertEquals("found", dao.rows.value.single().status)
    }

    @Test fun aLiveRecognitionDoesNotCallThePendingCallback() {
        val dao = MemoryDao()
        var callbacks = 0
        val mic = object : Microphone {
            override fun open(): MicStream = object : MicStream {
                override val rate = 16_000
                private var at = 0
                override fun read(buf: ShortArray, off: Int, len: Int): Int {
                    for (i in 0 until len) buf[off + i] = (((at + i) % 400) - 200).times(100).toShort()
                    at += len
                    return len
                }
                override fun close() {}
            }
        }
        val r = DesktopRecognizer(
            microphone = mic,
            lookup = { match },
            findSong = { null },
            history = { dao },
            scope = scope,
            onPendingFound = { callbacks++ },
        )
        r.start(pausePrism = false)
        val end = System.currentTimeMillis() + 10_000
        while (r.listening && System.currentTimeMillis() < end) Thread.sleep(5)
        assertTrue(r.state.value is DesktopRecognizer.State.Found)
        assertEquals(0, callbacks)
    }
}
