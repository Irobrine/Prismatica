package desktop.foryou

import android.content.FilePrefsContext
import com.prism.music.data.foryou.Discover
import com.prism.music.data.foryou.Exclusions
import com.prism.music.data.foryou.ForYou
import com.prism.music.data.foryou.RadioTopUp
import com.prism.music.data.foryou.RecFeedback
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.NextResult
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AutoplaySource
import com.prism.music.data.soundproof.SoundProofSurface
import desktop.player.PlayerState
import desktop.player.RepeatMode
import desktop.ui.debug.FakePlayer
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Collections

/** SoundProof's filters where the phone applies them: mixes (ForYou/Discover), autoplay/radio, Smart Shuffle and
 * the queue-end watcher's additions. */
class SoundProofForYouTest {
    private fun song(id: String, artist: String = "Artist $id") =
        Song(id, "Made-up $id", listOf(ArtistRef(artist, "UC$artist")), durationSec = 200)

    @Test
    fun forYouUsesSoundProofOnTheMixesSurfaceForKnownSongsFreshOnesAndStoredMixes() {
        val kit = ForYouTestKit()
        try {
            val byArtist = kit.weekOfPlays()
            val seen = Collections.synchronizedSet(mutableSetOf<SoundProofSurface>())
            val ctx = kit.context()
            val blockedArtist = "Band C"
            val block: (Song, SoundProofSurface) -> Boolean = { s, surface ->
                seen += surface
                surface == SoundProofSurface.MIXES && (s.primaryArtist == blockedArtist || s.primaryArtist == "Band Z")
            }
            val f = ForYou(
                kit.db, { FakeSources() }, ctx, RecFeedback(ctx), Exclusions(ctx),
                now = { kit.now }, zone = { kit.zone }, soundProof = block,
            )
            blocking { f.refresh() }
            val all = f.mixes.value!!.flatMap { it.songs }
            assertTrue("mixes were made", all.isNotEmpty())
            assertTrue("no mix has a SoundProof-blocked artist", all.none { it.primaryArtist == blockedArtist })
            assertTrue("SoundProof asked only for the MIXES surface", seen.isNotEmpty() && seen.all { it == SoundProofSurface.MIXES })

            // A mix stored before the artist was blocked is filtered when read back (the phone's toMix).
            val blocked = kit.song("blockedmix", "Band Z")
            val allowed = kit.song("allowedmix", "Band A")
            f.saveMix("daily:99", "Mix", "sub", listOf("Band Z", "Band A"), 0, listOf(blocked, allowed))
            blocking { f.reload() }
            val mix = f.mixes.value!!.first { it.id == "daily:99" }
            assertEquals(listOf("allowedmix"), mix.songs.map { it.id })
        } finally {
            kit.close()
        }
    }

    @Test
    fun discoverRefusesSongsSoundProofBlocksOnTheMixesSurface() {
        val kit = ForYouTestKit()
        try {
            kit.weekOfPlays()
            val ctx = kit.context()
            val sources = FakeSources(newArtists = 20)
            val blocked = Song("sp1", "Made-up sp1", listOf(ArtistRef("Band AI", "UC-Band AI")), durationSec = 200)
            sources.extra = listOf(blocked)
            val seen = Collections.synchronizedSet(mutableSetOf<SoundProofSurface>())
            val block: (Song, SoundProofSurface) -> Boolean = { s, surface ->
                seen += surface
                surface == SoundProofSurface.MIXES && s.id == blocked.id
            }
            val f = ForYou(
                kit.db, { sources }, ctx, RecFeedback(ctx), Exclusions(ctx),
                now = { kit.now }, zone = { kit.zone }, soundProof = block,
            )
            val d = Discover(
                kit.db, f, { sources }, ctx, now = { kit.now }, zone = { kit.zone }, soundProof = block,
            )
            blocking { d.refresh(Discover.NEW) }
            val mix = d.mixes.value[Discover.NEW]
            assertNotNull("New to you made", mix)
            assertTrue("the blocked new song never appears", mix!!.songs.none { it.id == blocked.id })
            assertTrue("SoundProof was asked for the MIXES surface", seen.isNotEmpty() && seen.all { it == SoundProofSurface.MIXES })
        } finally {
            kit.close()
        }
    }

    @Test
    fun radioFeederLeavesOutSongsBlockedOnTheAutoplaySurface() {
        val ctx = FilePrefsContext(Files.createTempDirectory("sp-radio").toFile())
        val queue = (1..3).map { song("q$it") }
        val fromYouTube = (1..12).map { song("y$it") }
        val radio = RadioSource { _, _, _, _ -> NextResult(fromYouTube, "page-2", null, emptyMap()) }
        val seen = mutableSetOf<SoundProofSurface>()
        val feeder = RadioFeeder(
            radio, null, null, RecFeedback(ctx), Exclusions(ctx),
            prefs = { RadioPrefs(source = AutoplaySource.YOUTUBE) },
            soundProof = { s, surface -> seen += surface; surface == SoundProofSurface.AUTOPLAY && s.id == "y2" },
        )
        val ids = blocking { feeder.more(queue, "q3", null, false) }!!.add.map { it.id }
        assertTrue("other songs still come through: $ids", ids.isNotEmpty())
        assertFalse("blocked on AUTOPLAY", "y2" in ids)
        assertTrue("SoundProof asked on AUTOPLAY only", seen.isNotEmpty() && seen.all { it == SoundProofSurface.AUTOPLAY })
    }

    @Test
    fun ownRadioLeavesOutArtistsBlockedOnTheAutoplaySurface() {
        val kit = ForYouTestKit()
        try {
            val byArtist = kit.weekOfPlays()
            val ctx = kit.context()
            val seen = mutableSetOf<SoundProofSurface>()
            val own = OwnRadio(
                kit.db, RecFeedback(ctx), Exclusions(ctx), now = { kit.now },
                soundProof = { s, surface -> seen += surface; surface == SoundProofSurface.AUTOPLAY && s.primaryArtist == "Band C" },
            )
            val seed = byArtist.getValue("Band A").first()
            val picks = blocking { own.picks(listOf(seed.id), emptySet(), 50) }
            assertTrue("picks came through", picks.isNotEmpty())
            assertTrue("no Band C", picks.none { it.song.primaryArtist == "Band C" })
            assertTrue("SoundProof asked on AUTOPLAY only", seen.isNotEmpty() && seen.all { it == SoundProofSurface.AUTOPLAY })
        } finally {
            kit.close()
        }
    }

    @Test
    fun smartPicksLeavesOutSongsBlockedOnTheAutoplaySurface() {
        val ctx = FilePrefsContext(Files.createTempDirectory("sp-smart-picks").toFile())
        val seed = song("seed")
        val songs = (1..12).map { song("s$it") }
        val radio = RadioSource { _, _, _, _ -> NextResult(songs, null, null, emptyMap()) }
        val seen = mutableSetOf<SoundProofSurface>()
        val picks = SmartPicks(
            radio, RecFeedback(ctx), Exclusions(ctx),
            soundProof = { s, surface -> seen += surface; surface == SoundProofSurface.AUTOPLAY && s.id == "s1" },
        )
        val out = blocking { picks.picks(listOf(seed), emptySet()) }
        assertTrue("picks came through", out.isNotEmpty())
        assertFalse("blocked on AUTOPLAY", out.any { it.id == "s1" })
        assertTrue("SoundProof asked on AUTOPLAY only", seen.isNotEmpty() && seen.all { it == SoundProofSurface.AUTOPLAY })
    }

    @Test
    fun queueEndRadioDropsSongsItsAllowedRuleRefuses() {
        val player = FakePlayer()
        val queue = (1..5).map { song("q$it") }
        val songs = (1..3).map { song("m$it") }
        player.playQueue(queue, 4)
        val watcher = QueueEndRadio(
            player,
            { _, _, _, _ -> RadioTopUp.Answer(songs, "next-page", "q5") },
            allowed = { it.id != "m2" },
        )
        val state: PlayerState = player.state.value.let {
            it.copy(index = 4, repeat = RepeatMode.OFF, positionMs = 0, remaining = 1)
        }
        runBlocking {
            coroutineScope { watcher.onState(state, this) }
        }
        val ids = player.state.value.queue.map { it.id }
        assertTrue("m1 added", "m1" in ids)
        assertTrue("m3 added", "m3" in ids)
        assertFalse("m2 refused", "m2" in ids)
    }
}
