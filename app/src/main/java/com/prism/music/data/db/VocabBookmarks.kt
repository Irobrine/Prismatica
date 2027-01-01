package com.prism.music.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * A Japanese vocabulary word bookmarked from lyrics during word mining.
 * Keyed by `lemma|reading` so homographs with different readings can be saved independently.
 * Includes lightweight SRS mastery fields (`mastery`, `reviewCount`, `nextReviewAt`) for flashcard study.
 */
@Serializable
@Entity(
    tableName = "vocab_bookmarks",
    indices = [Index(value = ["createdAt"])],
)
data class VocabBookmarkEntity(
    @PrimaryKey val id: String,
    /** Dictionary / base form (e.g. 食べる). */
    val lemma: String,
    /** Surface form as seen in the lyric (e.g. 食べられなかった). */
    val surface: String,
    /** Reading in hiragana (e.g. たべる). */
    val reading: String,
    /** Concise English definition summary for list display. */
    val meaning: String,
    /** Primary part of speech (e.g. Ichidan verb). */
    val partOfSpeech: String = "",
    /** JLPT level if known (e.g. N5). */
    val jlpt: String? = null,
    /** Tokyo pitch accent downstep & pattern label if known (e.g. "[2] 中高"). */
    val pitchAccent: String? = null,
    /** The lyric line where the word was mined. */
    val contextLine: String = "",
    /** Song metadata where the word was found. */
    val songId: String = "",
    val songTitle: String = "",
    val songArtist: String = "",
    /** Study mastery level: 0 = Learning, 1 = Reviewing, 2 = Mastered. */
    val mastery: Int = MASTERY_LEARNING,
    /** Number of flashcard reviews completed. */
    val reviewCount: Int = 0,
    /** Epoch ms when this card is next due for review (0 = due immediately). */
    val nextReviewAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val isMastered: Boolean get() = mastery >= MASTERY_MASTERED

    fun isDue(nowMs: Long = System.currentTimeMillis()): Boolean =
        mastery < MASTERY_MASTERED && nextReviewAt <= nowMs

    companion object {
        const val MASTERY_LEARNING = 0
        const val MASTERY_REVIEWING = 1
        const val MASTERY_MASTERED = 2

        fun key(lemma: String, reading: String): String = "$lemma|$reading"

        /**
         * Computes the next SRS state after a flashcard review grade:
         * - [grade] == 0 ("Again"): back to Learning, due in 10 minutes.
         * - [grade] == 1 ("Good"): Leitner schedule (1d → 3d → 7d → 14d → 30d), Reviewing (or Mastered after 5 reviews).
         * - [grade] == 2 ("Mastered"): marked Mastered, due in 60 days.
         */
        fun graded(item: VocabBookmarkEntity, grade: Int, nowMs: Long = System.currentTimeMillis()): VocabBookmarkEntity {
            val dayMs = 24L * 60L * 60L * 1000L
            return when (grade) {
                0 -> item.copy(
                    mastery = MASTERY_LEARNING,
                    reviewCount = 0,
                    nextReviewAt = nowMs + 10L * 60L * 1000L,
                )
                1 -> {
                    val nextCount = item.reviewCount + 1
                    val intervalDays = when (nextCount) {
                        1 -> 1L
                        2 -> 3L
                        3 -> 7L
                        4 -> 14L
                        else -> 30L
                    }
                    item.copy(
                        mastery = if (nextCount >= 5) MASTERY_MASTERED else MASTERY_REVIEWING,
                        reviewCount = nextCount,
                        nextReviewAt = nowMs + intervalDays * dayMs,
                    )
                }
                else -> item.copy(
                    mastery = MASTERY_MASTERED,
                    reviewCount = item.reviewCount + 1,
                    nextReviewAt = nowMs + 60L * dayMs,
                )
            }
        }

        /**
         * Formats [items] as a UTF-8 Tab-Separated Values (TSV) deck ready for direct import into Anki / AnkiDroid.
         * Columns: Word, Reading, Meaning, Pitch, Part of Speech, JLPT, Lyric Sentence, Song.
         */
        fun toAnkiTsv(items: List<VocabBookmarkEntity>): String {
            fun clean(s: String?): String = s.orEmpty().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
            return buildString {
                for (item in items) {
                    val song = listOf(item.songTitle, item.songArtist).filter { it.isNotBlank() }.joinToString(" - ")
                    append(clean(item.lemma)).append('\t')
                    append(clean(item.reading)).append('\t')
                    append(clean(item.meaning)).append('\t')
                    append(clean(item.pitchAccent)).append('\t')
                    append(clean(item.partOfSpeech)).append('\t')
                    append(clean(item.jlpt?.let { "JLPT N${it.removePrefix("N")}" })).append('\t')
                    append(clean(item.contextLine)).append('\t')
                    append(clean(song)).append('\n')
                }
            }
        }
    }
}

/** Lightweight projection for underline rendering in lyrics (id + mastery level). */
data class VocabBookmarkStatus(val id: String, val mastery: Int)

@Dao
interface VocabBookmarkDao {
    @Query("SELECT * FROM vocab_bookmarks ORDER BY createdAt DESC")
    fun allFlow(): Flow<List<VocabBookmarkEntity>>

    @Query("SELECT id FROM vocab_bookmarks")
    fun idsFlow(): Flow<List<String>>

    @Query("SELECT id, mastery FROM vocab_bookmarks")
    fun statusesFlow(): Flow<List<VocabBookmarkStatus>>

    @Query("SELECT * FROM vocab_bookmarks WHERE id = :id")
    suspend fun get(id: String): VocabBookmarkEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(bookmark: VocabBookmarkEntity)

    @Query("UPDATE vocab_bookmarks SET mastery = :mastery, reviewCount = :reviewCount, nextReviewAt = :nextReviewAt WHERE id = :id")
    suspend fun updateReview(id: String, mastery: Int, reviewCount: Int, nextReviewAt: Long)

    @Query("DELETE FROM vocab_bookmarks WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM vocab_bookmarks")
    suspend fun clearAll()

    @Query("SELECT * FROM vocab_bookmarks ORDER BY createdAt DESC")
    suspend fun all(): List<VocabBookmarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putAll(rows: List<VocabBookmarkEntity>)

    /** A restored library's bookmarks, in place of these ([Backup.readPendingVocabBookmarks]). */
    @Transaction
    suspend fun replaceAll(rows: List<VocabBookmarkEntity>) {
        clearAll()
        if (rows.isNotEmpty()) putAll(rows)
    }
}
