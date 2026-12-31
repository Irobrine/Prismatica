package desktop.scan.analysis

import com.prism.music.data.db.AnalysisDao
import com.prism.music.data.db.AnalysisVersion
import com.prism.music.data.db.SleepVoteEntity
import com.prism.music.data.db.SongAnalysisEntity
import com.prism.music.data.db.SongAutoTagEntity
import com.prism.music.data.db.SongSignalEntity
import com.prism.music.data.db.TagReview
import desktop.data.DesktopDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * [AnalysisDao] on the desktop's current database holder: every read and write goes through [DesktopDatabase.read] /
 * [DesktopDatabase.write] (so a phone's library swapped in is followed instead of keeping a DAO from a closed file), and
 * the live flows follow a swap. The tests can use a Room DAO directly; the app wires this one.
 */
class DesktopAnalysisDao(private val database: DesktopDatabase) : AnalysisDao() {
    override suspend fun get(id: String): SongAnalysisEntity? = read { it.analysis().get(id) }
    override suspend fun getAll(ids: List<String>): List<SongAnalysisEntity> = read { it.analysis().getAll(ids) }
    override suspend fun all(): List<SongAnalysisEntity> = read { it.analysis().all() }
    override suspend fun versions(): List<AnalysisVersion> = read { it.analysis().versions() }
    override suspend fun put(e: SongAnalysisEntity) = write { it.analysis().put(e) }
    override suspend fun count(): Int = read { it.analysis().count() }

    override suspend fun tags(id: String): List<SongAutoTagEntity> = read { it.analysis().tags(id) }
    override fun tagsFlow(id: String): Flow<List<SongAutoTagEntity>> = database.live { it.analysis().tagsFlow(id) }
    // replaceMachineTags below replaces both steps in one transaction; these exist only to satisfy the abstract DAO.
    protected override suspend fun dropMachineTags(id: String) = write { db ->
        db.analysis().tags(id).filter { it.status == 0 || it.status == 1 }.forEach { row ->
            db.analysis().setStatus(row.songId, row.tag, -1, row.updatedAt)
        }
    }
    protected override suspend fun addTags(rows: List<SongAutoTagEntity>) = write { db ->
        rows.forEach { row -> db.analysis().setStatus(row.songId, row.tag, row.status, row.updatedAt) }
    }
    override suspend fun replaceMachineTags(id: String, rows: List<SongAutoTagEntity>) = write { it.analysis().replaceMachineTags(id, rows) }
    override suspend fun setStatus(id: String, tag: String, status: Int, at: Long) = write { it.analysis().setStatus(id, tag, status, at) }
    override suspend fun toReview(limit: Int): List<TagReview> = read { it.analysis().toReview(limit) }
    override fun reviewCount(): Flow<Int> = database.live { it.analysis().reviewCount() }
    override suspend fun deleteByTag(tag: String): Int = write { it.analysis().deleteByTag(tag) }

    override suspend fun votes(): List<SleepVoteEntity> = read { it.analysis().votes() }
    override suspend fun vote(id: String): Int? = read { it.analysis().vote(id) }
    override suspend fun putVote(e: SleepVoteEntity) = write { it.analysis().putVote(e) }
    override suspend fun clearVote(id: String) = write { it.analysis().clearVote(id) }

    override suspend fun signals(): List<SongSignalEntity> = read { it.analysis().signals() }
    override suspend fun signal(id: String): SongSignalEntity? = read { it.analysis().signal(id) }
    override suspend fun putSignal(e: SongSignalEntity) = write { it.analysis().putSignal(e) }
    override suspend fun bump(id: String, queued: Int, sleepSkips: Int, sleepFinishes: Int, at: Long) =
        write { it.analysis().bump(id, queued, sleepSkips, sleepFinishes, at) }

    private suspend fun <T> read(block: suspend (com.prism.music.data.db.PrismDatabase) -> T): T =
        withContext(Dispatchers.IO) { database.read(block) }

    private suspend fun <T> write(block: suspend (com.prism.music.data.db.PrismDatabase) -> T): T =
        withContext(Dispatchers.IO) { database.write(block) }
}
