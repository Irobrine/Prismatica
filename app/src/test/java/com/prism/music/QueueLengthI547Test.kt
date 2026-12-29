package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.playback.lengthToKeep
import com.prism.music.playback.toMediaItem
import com.prism.music.ui.player.QueueRow
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** I547 (#972): with "Song lengths" on, a song that came without its length shows it once it's known, from either source. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi", application = android.app.Application::class)
class QueueLengthI547Test {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @org.junit.After fun close() = made.closeAfterTest()

    private val bare = Song("vidI5470001", "No length")

    private fun show() = compose.setContent {
        CompositionLocalProvider(LocalContainer provides container) {
            PrismTheme(AppSettings(), artworkColor = null) {
                QueueRow(bare, isCurrent = false, onClick = {}, onRemove = null, showLength = true)
            }
        }
    }

    private fun waitFor(text: String) {
        compose.waitUntil(5_000) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text).assertExists()
    }

    @Test
    fun theLibrarysLengthShows() {
        runBlocking { container.db.songs().upsert(bare.copy(durationSec = 185).toEntity()) }
        show()
        waitFor("3:05")
    }

    @Test
    fun theLengthThePlayerReadsShowsAndIsKept() {
        show()
        compose.waitForIdle()
        val read = lengthToKeep(bare.toMediaItem(), 222_400L, live = false, otherSound = false)!!
        runBlocking { container.db.songs().put(read) }
        waitFor("3:42")
        assertEquals(222, runBlocking { container.db.songs().get(bare.id) }!!.durationSec)
    }

    @Test
    fun onlyTheSongsOwnLengthIsKept() {
        val item = bare.toMediaItem()
        assertNull("not read yet", lengthToKeep(item, Long.MIN_VALUE + 1, live = false, otherSound = false))
        assertNull("live", lengthToKeep(item, 200_000L, live = true, otherSound = false))
        assertNull("another version's sound", lengthToKeep(item, 200_000L, live = false, otherSound = true))
        assertNull("its video", lengthToKeep(bare.toMediaItem("video000001"), 200_000L, live = false, otherSound = false))
        assertNull("has one already", lengthToKeep(bare.copy(durationSec = 100).toMediaItem(), 200_000L, live = false, otherSound = false))
    }
}
