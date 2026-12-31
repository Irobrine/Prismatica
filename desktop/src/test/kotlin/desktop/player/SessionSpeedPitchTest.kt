package desktop.player

import com.prism.music.data.model.Song
import desktop.ui.player.nextEpisodeSpeed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Choices: session speed/pitch and episode speed (Speed & pitch sheet, episode capsule) and party behaviour. */
class SessionSpeedPitchTest {
    private val players = ArrayList<DesktopPlayer>()
    @After fun close() = players.forEach { runCatching { it.close() } }

    @Volatile private var prefs = PlayerPrefs(spatial = false)

    private fun song(id: String, episode: Boolean = false, seconds: Int = 30) =
        Song(id, "Made-up $id", durationSec = seconds, isEpisode = episode)

    private fun player(
        ids: List<String> = listOf("a", "e"),
        episodes: Set<String> = emptySet(),
        onEpisodeSpeedChanged: (Float) -> Unit = {},
    ): DesktopPlayer {
        val files = ids.associateWith { TestMedia.sine("sess_$it", 48000, 0.0, 30.0, "opus") }
        return DesktopPlayer(
            PlayerTest.FileOpener(files), NullOutput(paced = true, speed = 4.0), initialVolume = 0f,
            skipAfterFailureMs = 200, tickMs = 50, watch = false, prefs = { prefs }, onEpisodeSpeedChanged = onEpisodeSpeedChanged,
        ).also { players += it; assertEquals("tests are silent", 0f, it.engine.volume) }
    }

    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what")
            Thread.sleep(10)
        }
    }

    @Test fun sessionSpeedPitchAndEpisodeSpeedClampAndPublish() {
        prefs = PlayerPrefs(spatial = false, speed = 1.25f, semitones = -2, episodeSpeed = 1.5f)
        val calls = CopyOnWriteArrayList<Float>()
        val p = player(onEpisodeSpeedChanged = { calls += it })
        await("initial state") { p.state.value.musicSpeed == 1.25f && p.state.value.musicPitch == -2 && p.state.value.episodeSpeed == 1.5f }

        p.setMusicSpeed(3f)
        await("clamped high speed") { p.state.value.musicSpeed == 2f }
        p.setMusicSpeed(0.1f)
        await("clamped low speed") { p.state.value.musicSpeed == 0.5f }
        p.setMusicPitch(40)
        await("clamped high pitch") { p.state.value.musicPitch == 12 }
        p.setMusicPitch(-40)
        await("clamped low pitch") { p.state.value.musicPitch == -12 }
        p.setEpisodeSpeed(4f)
        await("episode speed clamped") { p.state.value.episodeSpeed == 2f && calls.last() == 2f }
        p.setEpisodeSpeed(0.25f)
        await("episode speed low") { p.state.value.episodeSpeed == 0.5f && calls.last() == 0.5f }
        assertTrue("the callback heard each episode pick", calls.contains(2f) && calls.contains(0.5f))
    }

    @Test fun sessionPickAppliesToCurrentSongAndEpisodeSpeedOnlyToEpisodes() {
        prefs = PlayerPrefs(spatial = false)
        val p = player(ids = listOf("s", "e"))
        p.playQueue(listOf(song("s")))
        await("playing") { p.state.value.playing && p.state.value.speed == 1f }
        p.setMusicSpeed(1.5f)
        await("1.5x on the song") { p.state.value.speed == 1.5f && p.state.value.musicSpeed == 1.5f }
        p.setMusicPitch(4)
        await("+4 semitones") { p.state.value.musicPitch == 4 }
        assertTrue("still playing at 1.5x", p.state.value.playing)

        // Episode: the episode speed applies; songs' speed/pitch don't touch it.
        p.playQueue(listOf(song("e", episode = true)))
        await("episode playing") { p.state.value.current?.id == "e" && p.state.value.speed == 1f }
        p.setEpisodeSpeed(1.25f)
        await("episode at 1.25x") { p.state.value.speed == 1.25f }
        p.setMusicSpeed(2f)
        Thread.sleep(200)
        assertEquals("songs' speed doesn't change an episode", 1.25f, p.state.value.speed)
        assertEquals(2f, p.state.value.musicSpeed)
    }

    @Test fun prefsDefaultChangesAreFollowedLive() {
        prefs = PlayerPrefs(spatial = false)
        val p = player(ids = listOf("s"))
        p.playQueue(listOf(song("s")))
        await("playing") { p.state.value.playing && p.state.value.speed == 1f }
        prefs = PlayerPrefs(spatial = false, speed = 2f)
        await("follows the new default") { p.state.value.speed == 2f && p.state.value.musicSpeed == 2f }
    }

    @Test fun aSessionPickSurvivesUnrelatedPrefsAndPartyUsesItsOwnSpeed() {
        prefs = PlayerPrefs(spatial = false)
        val p = player(ids = listOf("s"))
        p.playQueue(listOf(song("s")))
        await("playing") { p.state.value.playing }
        p.setMusicSpeed(1.5f)
        await("1.5x") { p.state.value.speed == 1.5f }

        p.setParty(true)
        await("party at 1x") { p.state.value.speed == 1f }
        p.setMusicSpeed(1.75f)
        await("the session remembers the pick") { p.state.value.musicSpeed == 1.75f }
        Thread.sleep(200)
        assertEquals("party stays at its own speed", 1f, p.state.value.speed)

        p.setParty(false)
        await("the listener's pick is back") { p.state.value.speed == 1.75f }
    }

    @Test fun episodeSpeedCycleMatchesThePhone() {
        assertEquals(1.25f, nextEpisodeSpeed(1f))
        assertEquals(1.5f, nextEpisodeSpeed(1.25f))
        assertEquals(1.75f, nextEpisodeSpeed(1.5f))
        assertEquals(2f, nextEpisodeSpeed(1.75f))
        assertEquals(0.75f, nextEpisodeSpeed(2f))
        assertEquals(1f, nextEpisodeSpeed(0.75f))
        // An unknown value starts the cycle at 1x.
        assertEquals(1f, nextEpisodeSpeed(1.1f))
    }
}
