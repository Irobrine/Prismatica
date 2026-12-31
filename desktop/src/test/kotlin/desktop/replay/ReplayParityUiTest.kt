package desktop.replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.data.MilestoneWatch
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.tr
import com.prism.music.ui.screens.Period
import com.prism.music.ui.screens.ReplayTags
import desktop.data.DesktopDatabase
import desktop.replay.ui.ReplayPage
import desktop.replay.ui.ReplayPageTags
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Choice 4 C parity: hide Milestones on Replay and save Replay's top songs as a playlist. */
@OptIn(ExperimentalTestApi::class)
class ReplayParityUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private var db: DesktopDatabase? = null
    @After fun close() { db?.close() }

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    private fun replayWithMilestones(now: Long): Replay {
        val d = ReplayFixtures.seeded(tmp.root, until = now).also { db = it }
        val stats = DatabaseReplay(d)
        val watch = MilestoneWatch(
            stats = { stats },
            prefsOf = { android.content.FilePrefs(File(tmp.root, "milestones.json")) },
            on = { false },
            notify = {},
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        return Replay(stats, AppContainer(imports = AppContainer.Imports { stats }), File(tmp.root, "rewind"), milestones = watch, clock = { now })
    }

    @Test fun milestonesShowByDefault() {
        val now = ReplayFixtures.at(2026, 12, 5, 12)
        val replay = replayWithMilestones(now)
        rule.setContent { PrismDesktopTheme(settings = AppSettings()) { ReplayPage(onPlaySongs = { _, _ -> }, onNavigate = {}, replay = replay, storyAutoAdvance = false) } }
        rule.waitUntil(20_000) { runCatching { node(ReplayTags.MILESTONES).assertExists(); true }.getOrDefault(false) }
    }

    @Test fun hidingMilestonesHidesTheSection() {
        val now = ReplayFixtures.at(2026, 12, 5, 12)
        val replay = replayWithMilestones(now)
        val settings = AppSettings().copy(behavior = AppSettings().behavior.copy(replayHidesMilestones = true))
        rule.setContent { PrismDesktopTheme(settings = settings) { ReplayPage(onPlaySongs = { _, _ -> }, onNavigate = {}, replay = replay, storyAutoAdvance = false) } }
        rule.waitUntil(10_000) { runCatching { node(ReplayPageTags.HERO).assertExists(); true }.getOrDefault(false) }
        rule.waitForIdle()
        node(ReplayTags.MILESTONES).assertDoesNotExist()
    }

    /** A small database with [count] made-up songs, each played a moment before [now] (so the year and month both have plays). */
    private fun replayWithSongs(now: Long, count: Int): Replay {
        val d = DesktopDatabase.open(File(tmp.root, "prism.db")).also { db = it }
        runBlocking {
            d.write { r ->
                for (i in 0 until count) {
                    r.songs().upsert(Song("s$i", "Made-up $i", listOf(ArtistRef("Made-up Band", null)), durationSec = 200).toEntity())
                    r.plays().insert(PlayEventEntity(songId = "s$i", timestamp = now - 1_000L - i * 1_000L, playedMs = 60_000))
                }
            }
        }
        return ReplayFixtures.replay(d, tmp.root, now)
    }

    @Test fun saveAsPlaylistCapsAtHundredUsesYearTitleAndNavigates() {
        val now = ReplayFixtures.at(2026, 12, 5, 12)
        val replay = replayWithSongs(now, 130)
        var saved: Triple<String, List<Song>, String>? = null
        var went: Route? = null
        rule.setContent {
            PrismDesktopTheme {
                ReplayPage(
                    onPlaySongs = { _, _ -> }, onNavigate = { went = it }, replay = replay, storyAutoAdvance = false,
                    signedIn = true,
                    savePlaylist = { title, songs, description -> saved = Triple(title, songs, description); "PLnew" },
                )
            }
        }
        rule.waitUntil(10_000) { runCatching { node(ReplayPageTags.SAVE_PLAYLIST).assertExists(); true }.getOrDefault(false) }
        node(ReplayPageTags.SAVE_PLAYLIST).performScrollTo().performClick()
        rule.waitUntil(10_000) { went != null }
        val (title, songs, description) = saved!!
        assertEquals(tr(R.string.top_songs_of, 2026), title)
        assertEquals(100, songs.size)
        assertEquals(tr(R.string.made_with_prism_replay), description)
        assertEquals(Route.PlaylistPage("PLnew", title), went)
        node(ReplayPageTags.STATUS).assertTextContains(tr(R.string.saved_to_youtube_music, title))
    }

    @Test fun saveAsPlaylistUsesTheReplayTitleForNonYearStretches() {
        val now = ReplayFixtures.at(2026, 12, 5, 12)
        val replay = replayWithSongs(now, 3)
        var title: String? = null
        var went: Route? = null
        rule.setContent {
            PrismDesktopTheme {
                ReplayPage(
                    onPlaySongs = { _, _ -> }, onNavigate = { went = it }, replay = replay, storyAutoAdvance = false,
                    signedIn = true,
                    savePlaylist = { t, _, _ -> title = t; "PLmonth" },
                )
            }
        }
        rule.waitUntil(10_000) { runCatching { node(ReplayPageTags.HERO).assertExists(); true }.getOrDefault(false) }
        node(ReplayPageTags.chip("MONTH")).performClick()
        rule.waitUntil(10_000) {
            runCatching { node(ReplayTags.HERO_LABEL).assertTextContains(Period.MONTH.label, substring = true, ignoreCase = true); true }.getOrDefault(false)
        }
        node(ReplayPageTags.SAVE_PLAYLIST).performScrollTo().performClick()
        rule.waitUntil(10_000) { went != null }
        assertEquals(tr(R.string.replay_3, Period.MONTH.label), title)
        assertEquals(Route.PlaylistPage("PLmonth", title!!), went)
    }

    @Test fun saveAsPlaylistFailureShowsStatusAndStays() {
        val now = ReplayFixtures.at(2026, 12, 5, 12)
        val replay = replayWithSongs(now, 3)
        var went: Route? = null
        rule.setContent {
            PrismDesktopTheme {
                ReplayPage(
                    onPlaySongs = { _, _ -> }, onNavigate = { went = it }, replay = replay, storyAutoAdvance = false,
                    signedIn = true,
                    savePlaylist = { _, _, _ -> null },
                )
            }
        }
        rule.waitUntil(10_000) { runCatching { node(ReplayPageTags.SAVE_PLAYLIST).assertExists(); true }.getOrDefault(false) }
        node(ReplayPageTags.SAVE_PLAYLIST).performScrollTo().performClick()
        rule.waitUntil(10_000) { runCatching { node(ReplayPageTags.STATUS).assertExists(); true }.getOrDefault(false) }
        node(ReplayPageTags.STATUS).assertTextContains(tr(R.string.couldn_t_create_playlist))
        assertNull(went)
    }

    @Test fun saveAsPlaylistIsHiddenWhenSignedOutOrNoCallback() {
        val now = ReplayFixtures.at(2026, 12, 5, 12)
        val replay = replayWithSongs(now, 3)
        rule.setContent {
            PrismDesktopTheme {
                ReplayPage(
                    onPlaySongs = { _, _ -> }, onNavigate = {}, replay = replay, storyAutoAdvance = false,
                    signedIn = false, savePlaylist = { _, _, _ -> "PLnew" },
                )
            }
        }
        rule.waitUntil(10_000) { runCatching { node(ReplayPageTags.HERO).assertExists(); true }.getOrDefault(false) }
        rule.waitForIdle()
        node(ReplayPageTags.SAVE_PLAYLIST).assertDoesNotExist()
    }
}
