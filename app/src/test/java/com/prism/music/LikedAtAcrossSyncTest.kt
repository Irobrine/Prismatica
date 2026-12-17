package com.prism.music

import com.prism.music.data.likedAtAcrossSync
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

/** A sync keeps likes' times stable, so Library → Songs' Date added doesn't move every liked song to "now". */
class LikedAtAcrossSyncTest {
    private val song = Song("abcdefghijk", "Song").toEntity()

    @Test fun anAlreadyLikedSongKeepsItsTime() {
        assertEquals(500L, likedAtAcrossSync(song.copy(liked = true, likedAt = 500L), now = 10_000L, index = 0))
        assertEquals(500L, likedAtAcrossSync(song.copy(liked = true, likedAt = 500L), now = 10_000L, index = 37))
    }

    @Test fun aNewLikeTakesItsPlaceInYoutubesNewestFirstOrder() {
        assertEquals(10_000L, likedAtAcrossSync(null, now = 10_000L, index = 0))
        assertEquals(9_998L, likedAtAcrossSync(null, now = 10_000L, index = 2))
        assertEquals(9_998L, likedAtAcrossSync(song.copy(liked = false, likedAt = 500L), now = 10_000L, index = 2))
        assertEquals("a like without a time is filled in once", 9_998L, likedAtAcrossSync(song.copy(liked = true, likedAt = 0L), now = 10_000L, index = 2))
    }
}
