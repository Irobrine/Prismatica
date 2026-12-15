package com.prism.music

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.CollectionContent
import com.prism.music.ui.screens.CollectionType
import com.prism.music.ui.screens.LiveCollection
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w384dp-h800dp", application = Application::class)
class BlockedDownloadsTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @After
    fun close() {
        made.closeAfterTest()
    }

    @Test
    fun downloadSkipsRemoveAllClearsBatch() {
        c.downloadSkips.set("s1", true)
        c.downloadSkips.set("s2", true)
        c.downloadSkips.set("s3", true)
        c.downloadSkips.removeAll(listOf("s1", "s3"))
        assertEquals(setOf("s2"), c.downloadSkips.ids.value)
    }

    @Test
    fun setSkippedPersistsSongMetadataInDb() {
        val song = Song("blocked1", "Blocked Track", listOf(ArtistRef("Some Artist")), durationSec = 180)
        c.downloads.setSkipped(song.id, true, song)
        assertTrue(song.id in c.downloadSkips.ids.value)
        var title: String? = null
        runBlocking {
            withTimeout(5_000) {
                while (title == null) {
                    title = c.db.songs().get(song.id)?.title
                    if (title == null) delay(20)
                }
            }
        }
        assertEquals("Blocked Track", title)
    }

    @Test
    fun unblockAndRetryRemovesFromSkips() {
        val song = Song("blocked2", "Retry Track", listOf(ArtistRef("Artist B")), durationSec = 200)
        c.downloads.setSkipped(song.id, true, song)
        c.downloads.unblockAndRetry(listOf(song.id), mapOf(song.id to song))
        assertTrue(song.id !in c.downloadSkips.ids.value)
    }

    @Test
    fun downloadsTabShowsBlockedSongsAndUnblocksThem() {
        val first = Song("b1", "First Blocked", listOf(ArtistRef("Artist One")), durationSec = 180)
        val second = Song("b2", "Second Blocked", listOf(ArtistRef("Artist Two")), durationSec = 200)
        runBlocking { c.db.songs().upsertAll(listOf(first.toEntity(), second.toEntity())) }
        c.downloadSkips.set("b1", true)
        c.downloadSkips.set("b2", true)

        val page = CollectionPage(
            "downloads", CollectionKind.PLAYLIST, "Downloads", "Available offline",
            thumbnail = null, songs = emptyList(),
        )
        val live = LiveCollection(page, c.scope, null)
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    CollectionContent(CollectionType.DOWNLOADS, live, null, bottomPadding = 0.dp) {}
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("2 songs blocked from downloads").assertIsDisplayed()
        compose.onNodeWithText("See which").assertIsDisplayed()
        compose.onNodeWithText("See which").performClick()
        compose.waitForIdle()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("First Blocked").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithText("Second Blocked").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("First Blocked").assertIsDisplayed()
        compose.onNodeWithText("Second Blocked").assertIsDisplayed()

        compose.onAllNodesWithContentDescription("Unblock and retry")[0].performClick()
        compose.waitForIdle()
        assertEquals(1, c.downloadSkips.ids.value.size)

        compose.onNodeWithText("Unblock all").performClick()
        compose.waitForIdle()
        assertTrue(c.downloadSkips.ids.value.isEmpty())
    }
}
