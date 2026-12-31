package com.prism.music.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * The desktop's [AnalysisDao]: the phone's `data/db/Analysis.kt` queries word for word, over the entities already
 * declared in Database.kt (`SongAnalysisEntity`, `SongAutoTagEntity`, `SleepVoteEntity`, `SongSignalEntity`). The
 * schema is unchanged; only the runtime DAO was missing.
 */

/** A review row: a machine tag waiting for the listener, with its song's name. */
data class TagReview(val songId: String, val tag: String, val category: String, val confidence: Float, val title: String?, val artistName: String?)

@Dao
abstract class AnalysisDao {
    @Query("SELECT * FROM song_analysis WHERE songId = :id")
    abstract suspend fun get(id: String): SongAnalysisEntity?

    @Query("SELECT * FROM song_analysis WHERE songId IN (:ids)")
    abstract suspend fun getAll(ids: List<String>): List<SongAnalysisEntity>

    @Query("SELECT * FROM song_analysis")
    abstract suspend fun all(): List<SongAnalysisEntity>

    /** What the analysis needs to know of every song at start: whether each is current. */
    @Query("SELECT songId, algorithmVersion, taggerId, taggerVersion FROM song_analysis")
    abstract suspend fun versions(): List<AnalysisVersion>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun put(e: SongAnalysisEntity)

    @Query("SELECT COUNT(*) FROM song_analysis")
    abstract suspend fun count(): Int

    // ---- machine tags

    @Query("SELECT * FROM song_auto_tags WHERE songId = :id")
    abstract suspend fun tags(id: String): List<SongAutoTagEntity>

    @Query("SELECT * FROM song_auto_tags WHERE songId = :id")
    abstract fun tagsFlow(id: String): Flow<List<SongAutoTagEntity>>

    @Query("DELETE FROM song_auto_tags WHERE songId = :id AND status IN (0, 1)")
    protected abstract suspend fun dropMachineTags(id: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun addTags(rows: List<SongAutoTagEntity>)

    /**
     * The tagger's new tags for a song in place of its old ones; tags the listener accepted or rejected stay as they
     * decided (the new guess for such a tag is dropped: IGNORE on the key).
     */
    @Transaction
    open suspend fun replaceMachineTags(id: String, rows: List<SongAutoTagEntity>) {
        dropMachineTags(id)
        addTags(rows)
    }

    @Query("UPDATE song_auto_tags SET status = :status, updatedAt = :at WHERE songId = :id AND tag = :tag")
    abstract suspend fun setStatus(id: String, tag: String, status: Int, at: Long)

    @Query(
        """SELECT t.songId, t.tag, t.category, t.confidence, s.title, s.artistName FROM song_auto_tags t
           LEFT JOIN songs s ON s.id = t.songId WHERE t.status = 1 ORDER BY t.confidence DESC LIMIT :limit""",
    )
    abstract suspend fun toReview(limit: Int): List<TagReview>

    @Query("SELECT COUNT(*) FROM song_auto_tags WHERE status = 1")
    abstract fun reviewCount(): Flow<Int>

    /** Every row of one tag, whatever the listener said about it (a tag that's no longer made is taken back). */
    @Query("DELETE FROM song_auto_tags WHERE tag = :tag")
    abstract suspend fun deleteByTag(tag: String): Int

    // ---- sleep votes

    @Query("SELECT * FROM sleep_votes")
    abstract suspend fun votes(): List<SleepVoteEntity>

    @Query("SELECT vote FROM sleep_votes WHERE songId = :id")
    abstract suspend fun vote(id: String): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putVote(e: SleepVoteEntity)

    @Query("DELETE FROM sleep_votes WHERE songId = :id")
    abstract suspend fun clearVote(id: String)

    // ---- listening signals

    @Query("SELECT * FROM song_signals")
    abstract suspend fun signals(): List<SongSignalEntity>

    @Query("SELECT * FROM song_signals WHERE songId = :id")
    abstract suspend fun signal(id: String): SongSignalEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putSignal(e: SongSignalEntity)

    /** Adds to a song's counts (a row made for it when it has none). */
    @Transaction
    open suspend fun bump(id: String, queued: Int = 0, sleepSkips: Int = 0, sleepFinishes: Int = 0, at: Long = System.currentTimeMillis()) {
        val old = signal(id)
        putSignal(
            SongSignalEntity(
                id, (old?.queued ?: 0) + queued, (old?.sleepSkips ?: 0) + sleepSkips, (old?.sleepFinishes ?: 0) + sleepFinishes, at,
            ),
        )
    }
}

data class AnalysisVersion(val songId: String, val algorithmVersion: Int, val taggerId: String?, val taggerVersion: Int?)
