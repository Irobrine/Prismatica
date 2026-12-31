package desktop.anki

import com.prism.music.data.db.VocabBookmarkEntity
import com.prism.music.data.db.VocabBookmarkStatus
import com.prism.music.data.db.bookmarkKey
import desktop.data.DesktopDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** What the UI and the exporter need from the vocabulary bookmark store. */
interface VocabBookmarksRepository {
    fun allFlow(): Flow<List<VocabBookmarkEntity>>
    fun idsFlow(): Flow<List<String>>
    fun statusesFlow(): Flow<List<VocabBookmarkStatus>>
    suspend fun all(): List<VocabBookmarkEntity>
    suspend fun get(id: String): VocabBookmarkEntity?
    suspend fun put(bookmark: VocabBookmarkEntity)
    suspend fun updateReview(id: String, mastery: Int, reviewCount: Int, nextReviewAt: Long)
    suspend fun delete(id: String)
    suspend fun clearAll()
}

/**
 * The desktop's bookmark store over the `vocab_bookmarks` table (the phone's VocabBookmarkDao) on the open
 * [DesktopDatabase]. Reads and writes go through the database gate, so a library swap waits them out and live flows
 * follow the new database ([DesktopDatabase.live]).
 */
class VocabBookmarksStore(private val database: DesktopDatabase) : VocabBookmarksRepository {
    override fun allFlow(): Flow<List<VocabBookmarkEntity>> = database.live { it.vocabBookmarks().allFlow() }

    override fun idsFlow(): Flow<List<String>> = database.live { it.vocabBookmarks().idsFlow() }

    override fun statusesFlow(): Flow<List<VocabBookmarkStatus>> = database.live { it.vocabBookmarks().statusesFlow() }

    override suspend fun all(): List<VocabBookmarkEntity> =
        withContext(Dispatchers.IO) { database.read { it.vocabBookmarks().all() } }

    override suspend fun get(id: String): VocabBookmarkEntity? =
        withContext(Dispatchers.IO) { database.read { it.vocabBookmarks().get(id) } }

    override suspend fun put(bookmark: VocabBookmarkEntity) =
        withContext(Dispatchers.IO) { database.write { it.vocabBookmarks().put(bookmark) } }

    override suspend fun updateReview(id: String, mastery: Int, reviewCount: Int, nextReviewAt: Long) =
        withContext(Dispatchers.IO) {
            database.write { it.vocabBookmarks().updateReview(id, mastery, reviewCount, nextReviewAt) }
        }

    override suspend fun delete(id: String) =
        withContext(Dispatchers.IO) { database.write { it.vocabBookmarks().delete(id) } }

    override suspend fun clearAll() =
        withContext(Dispatchers.IO) { database.write { it.vocabBookmarks().clearAll() } }
}

/**
 * In-memory store for the shared drawing's default container (tests, previews, and the app in a session before Main
 * and SharedDrawing pass the database-backed [VocabBookmarksStore]). Flows update on every write.
 */
class MemoryVocabBookmarksStore : VocabBookmarksRepository {
    private val rows = ConcurrentHashMap<String, VocabBookmarkEntity>()
    private val state = MutableStateFlow<List<VocabBookmarkEntity>>(emptyList())

    private fun publish() {
        state.value = rows.values.sortedWith(compareByDescending<VocabBookmarkEntity> { it.createdAt }.thenBy { it.id })
    }

    override fun allFlow(): Flow<List<VocabBookmarkEntity>> = state.asStateFlow()

    override fun idsFlow(): Flow<List<String>> = state.map { list -> list.map { it.id } }

    override fun statusesFlow(): Flow<List<VocabBookmarkStatus>> =
        state.map { list -> list.map { VocabBookmarkStatus(it.id, it.mastery) } }

    override suspend fun all(): List<VocabBookmarkEntity> = state.value

    override suspend fun get(id: String): VocabBookmarkEntity? = rows[id]

    override suspend fun put(bookmark: VocabBookmarkEntity) {
        rows[bookmark.id] = bookmark
        publish()
    }

    override suspend fun updateReview(id: String, mastery: Int, reviewCount: Int, nextReviewAt: Long) {
        val old = rows[id] ?: return
        rows[id] = old.copy(mastery = mastery, reviewCount = reviewCount, nextReviewAt = nextReviewAt)
        publish()
    }

    override suspend fun delete(id: String) {
        rows.remove(id)
        publish()
    }

    override suspend fun clearAll() {
        rows.clear()
        publish()
    }
}

/** The phone's bookmark key helper, available where the entity's companion wasn't carried over. */
fun bookmarkId(lemma: String, reading: String): String = bookmarkKey(lemma, reading)
