package com.prism.music.data.db

/* Desktop/anki (B13): the phone's VocabBookmarkEntity helpers, added here because the desktop's entity copy keeps only
 * the columns and mastery constants (its schema test pins the entity to the phone's exported schema). */

/** The bookmark's id: `lemma|reading`, so homographs with different readings stay apart (the phone's key). */
fun bookmarkKey(lemma: String, reading: String): String = "$lemma|$reading"

/** Phone-compatible companion call: `VocabBookmarkEntity.key(lemma, reading)`. */
fun VocabBookmarkEntity.Companion.key(lemma: String, reading: String): String = "$lemma|$reading"

val VocabBookmarkEntity.isMastered: Boolean get() = mastery >= VocabBookmarkEntity.MASTERY_MASTERED

fun VocabBookmarkEntity.isDue(nowMs: Long = System.currentTimeMillis()): Boolean =
    mastery < VocabBookmarkEntity.MASTERY_MASTERED && nextReviewAt <= nowMs

/**
 * Computes the next SRS state after a flashcard review grade, exactly as the phone's VocabBookmarkEntity.graded:
 * 0 "Again" -> Learning in 10 minutes; 1 "Good" -> Leitner 1/3/7/14/30 days, Mastered after 5 reviews;
 * 2 "Mastered" -> Mastered in 60 days.
 */
fun VocabBookmarkEntity.graded(grade: Int, nowMs: Long = System.currentTimeMillis()): VocabBookmarkEntity {
    val dayMs = 24L * 60L * 60L * 1000L
    return when (grade) {
        0 -> copy(
            mastery = VocabBookmarkEntity.MASTERY_LEARNING,
            reviewCount = 0,
            nextReviewAt = nowMs + 10L * 60L * 1000L,
        )
        1 -> {
            val nextCount = reviewCount + 1
            val intervalDays = when (nextCount) {
                1 -> 1L
                2 -> 3L
                3 -> 7L
                4 -> 14L
                else -> 30L
            }
            copy(
                mastery = if (nextCount >= 5) VocabBookmarkEntity.MASTERY_MASTERED else VocabBookmarkEntity.MASTERY_REVIEWING,
                reviewCount = nextCount,
                nextReviewAt = nowMs + intervalDays * dayMs,
            )
        }
        else -> copy(
            mastery = VocabBookmarkEntity.MASTERY_MASTERED,
            reviewCount = reviewCount + 1,
            nextReviewAt = nowMs + 60L * dayMs,
        )
    }
}

/** Phone-compatible companion call: `VocabBookmarkEntity.graded(item, grade)`. */
fun VocabBookmarkEntity.Companion.graded(
    item: VocabBookmarkEntity,
    grade: Int,
    nowMs: Long = System.currentTimeMillis(),
): VocabBookmarkEntity = item.graded(grade, nowMs)
