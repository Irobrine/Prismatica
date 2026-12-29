package com.prism.music

import com.prism.music.data.db.GenreEntity
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.foryou.Variety
import com.prism.music.data.foryou.YourMusic
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDate
import java.time.ZoneId

/** I537 (#972): the mixes from your own music stay the day's mixes, however much is played from them. */
@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DayMixesTest {
    private val made = lazyOf(AppContainer(RuntimeEnvironment.getApplication()))
    private val c get() = made.value

    @After fun close() = made.closeAfterTest()

    private val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val hour = 3_600_000L

    private fun song(artist: Int, n: Int) =
        Song("a$artist-song-$n", "Song $n of $artist", listOf(ArtistRef("Artist $artist", "UC$artist")), durationSec = 200)

    private val songs = (1..6).flatMap { a -> (1..20).map { song(a, it) } }

    private suspend fun play(song: Song, at: Long) {
        c.db.plays().insert(PlayEventEntity(songId = song.id, timestamp = at, playedMs = 190_000))
    }

    private suspend fun library() {
        songs.forEach { c.db.songs().upsert(it.toEntity()) }
        (1..6).forEach { c.db.meta().putGenre(GenreEntity("artist3:artist $it", if (it <= 3) "Jazz" else "Folk & acoustic", midnight)) }
    }

    private suspend fun mixes() = c.yourMusic.sections(offlineOnly = false).mixes.map { m -> m.id to m.songs.map { it.id } }

    @Test fun playingFromAMixLeavesTheDaysMixesAlone() = runBlocking {
        library()
        songs.forEachIndexed { i, s -> repeat(1 + i % 3) { play(s, midnight - (3 + i % 20) * 24 * hour - it * hour) } }
        val first = mixes()
        assertTrue("mixes to look at: ${first.map { it.first }}", first.count { it.second.size >= 20 } >= 3)
        // Five songs of the first mix, then another song again and again.
        first[0].second.take(5).forEachIndexed { i, id -> play(songs.first { it.id == id }, midnight + 1 + i) }
        assertEquals(first, mixes())
        repeat(6) { play(songs[7], midnight + 100 + it) }
        assertEquals(first, mixes())
    }

    @Test fun inTheFirstDaysTodayCounts() = runBlocking {
        library()
        // Fewer than enough from before today: all of it is used, so there are mixes on the first day.
        songs.take(YourMusic.MIN_BEFORE_TODAY - 1).forEach { play(it, midnight - 5 * hour) }
        val before = mixes()
        songs.drop(60).forEachIndexed { i, s -> repeat(3) { play(s, midnight + i * 10L + it) } }
        assertNotEquals(before, mixes())
    }

    @Test fun aSongsChanceIsItsOwn() {
        val items = (1..100).map { "song$it" }
        fun draw(list: List<String>) = Variety.sample(list, 30, 42, keyOf = { it }) { 1.0 }
        val usual = draw(items)
        assertEquals("whatever the order", usual, draw(items.shuffled(java.util.Random(1))))
        // One song less that wasn't drawn changes nothing; one that was drawn makes room for one other.
        assertEquals(usual, draw(items - items.first { it !in usual }))
        assertEquals(1, (draw(items - usual[3]) - usual.toSet()).size)
        // Another day, another mix, and every song gets its turn.
        val drawn = (1L..200L).flatMap { seed -> Variety.sample(items, 30, seed * 2654435761L, keyOf = { it }) { 1.0 } }.groupingBy { it }.eachCount()
        assertEquals(100, drawn.size)
        assertTrue("$drawn", drawn.values.all { it in 35..90 })
    }
}
