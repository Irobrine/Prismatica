package desktop.ui.feed

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.feed.DesktopFeed
import desktop.feed.FeedController
import desktop.ui.screens.FeedEntryCard
import desktop.ui.screens.FeedScreen
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The desktop Feed screen without Android: card buttons, keyboard nav, loading/empty/offline/failed, entry card. */
@OptIn(ExperimentalTestApi::class)
class FeedScreenUiTest {
    @get:Rule val rule = createComposeRule()

    private fun song(id: String, title: String = "Made-up Song $id", artist: String = "Made-up Artist") =
        Song(id, title, listOf(ArtistRef(artist, "UC$id")), durationSec = 200)

    private class FakeController(
        initialCards: List<DesktopFeed.Card> = emptyList(),
        initialLoading: DesktopFeed.Loading = DesktopFeed.Loading.READY,
        initialPaused: Boolean = false,
        initialFailed: Set<String> = emptySet(),
        initialCurrent: Int = 0,
    ) : FeedController {
        override val cards = MutableStateFlow(initialCards)
        override val loading = MutableStateFlow(initialLoading)
        override val playing = MutableStateFlow(true)
        override val paused = MutableStateFlow(initialPaused)
        override val failed = MutableStateFlow(initialFailed)
        override val current = MutableStateFlow(initialCurrent)
        val shown = mutableListOf<Int>()
        val liked = mutableListOf<Song>()
        val notForMeSongs = mutableListOf<Song>()
        val wholeSongs = mutableListOf<Song>()
        var toggles = 0
        var addMoreCalls = 0
        var closed = 0
        override fun show(index: Int) {
            shown += index
            current.value = index.coerceIn(0, (cards.value.size - 1).coerceAtLeast(0))
        }
        override fun togglePause() {
            toggles++
            paused.value = !paused.value
        }
        override fun away(on: Boolean) {}
        override fun like(song: Song) { liked += song }
        override fun notForMe(song: Song) {
            notForMeSongs += song
            cards.value = cards.value.filter { it.song.id != song.id }
            current.value = current.value.coerceAtMost((cards.value.size - 1).coerceAtLeast(0))
        }
        override fun playWhole(song: Song) { wholeSongs += song }
        override fun addMore() { addMoreCalls++ }
        override fun close() { closed++ }
    }

    private val card1 = DesktopFeed.Card(song("s1", "First Song"), 30_000L)
    private val card2 = DesktopFeed.Card(song("s2", "Second Song"), 60_000L)
    private val card3 = DesktopFeed.Card(song("s3", "Third Song"), 90_000L)

    @Test fun cardShowsSongFieldsAndButtonsCallTheController() {
        val controller = FakeController(listOf(card1))
        var added: Song? = null
        var backs = 0
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(
                    controller = controller,
                    onBack = { backs++ },
                    onAddToPlaylist = { added = it },
                    likedIds = setOf("s1"),
                    closeOnDispose = false,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feed").assertIsDisplayed()
        rule.onNodeWithTag("feedPager").assertIsDisplayed()
        rule.onNodeWithTag("feedCard").assertIsDisplayed()
        rule.onNodeWithText("First Song").assertIsDisplayed()
        rule.onNodeWithText("Made-up Artist").assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.feed_title)).assertIsDisplayed()
        rule.onNodeWithTag("feedLike").assertIsDisplayed()
        rule.onNodeWithTag("feedNotForMe").assertIsDisplayed()
        rule.onNodeWithTag("feedWhole").assertIsDisplayed()

        rule.onNodeWithTag("feedLike").performClick()
        assertEquals(listOf(card1.song), controller.liked)
        rule.onNodeWithTag("feedAdd").performClick()
        assertEquals(card1.song, added)
        rule.onNodeWithTag("feedWhole").performClick()
        assertEquals(listOf(card1.song), controller.wholeSongs)
        rule.onNodeWithTag("feedNotForMe").performClick()
        assertEquals(listOf(card1.song), controller.notForMeSongs)
        rule.onNodeWithTag("feedBack").performClick()
        assertEquals(1, backs)
    }

    @Test fun keyboardMovesCardsPausesAndGoesBackButLeavesCtrlCombosAlone() {
        val controller = FakeController(listOf(card1, card2, card3))
        var backs = 0
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(controller = controller, onBack = { backs++ }, onAddToPlaylist = {}, closeOnDispose = false)
            }
        }
        rule.waitForIdle()
        fun press(key: Key) {
            rule.onNodeWithTag("feedPager").performKeyInput { pressKey(key) }
            rule.waitForIdle()
        }

        press(Key.DirectionDown)
        assertEquals(1, controller.current.value)
        rule.onNodeWithText("Second Song").assertIsDisplayed()
        press(Key.PageDown)
        assertEquals(2, controller.current.value)
        press(Key.DirectionDown)
        assertEquals("stays on the last card", 2, controller.current.value)
        press(Key.DirectionUp)
        assertEquals(1, controller.current.value)
        press(Key.PageUp)
        assertEquals(0, controller.current.value)
        press(Key.Spacebar)
        assertEquals(1, controller.toggles)
        assertTrue(controller.paused.value)
        press(Key.Spacebar)
        assertEquals(2, controller.toggles)
        press(Key.Escape)
        assertEquals(1, backs)

        // Ctrl/Alt combinations are left to the window's own shortcuts.
        val shownBefore = controller.shown.size
        rule.onNodeWithTag("feedPager").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.DirectionDown) } }
        rule.waitForIdle()
        assertEquals(shownBefore, controller.shown.size)
    }

    @Test fun arrowButtonsMoveCardsAndStopAtTheEnds() {
        val controller = FakeController(listOf(card1, card2))
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(controller = controller, onBack = {}, onAddToPlaylist = {}, closeOnDispose = false)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feedNext").performClick()
        assertEquals(1, controller.current.value)
        rule.onNodeWithText("Second Song").assertIsDisplayed()
        rule.onNodeWithTag("feedNext").assertIsNotEnabled()
        rule.onNodeWithTag("feedPrev").performClick()
        assertEquals(0, controller.current.value)
        rule.onNodeWithTag("feedPrev").assertIsNotEnabled()
    }

    @Test fun loadingStateShowsTheLoadingIndicator() {
        val loading = FakeController(initialLoading = DesktopFeed.Loading.LOADING)
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(controller = loading, onBack = {}, onAddToPlaylist = {}, closeOnDispose = false)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feedLoading").assertIsDisplayed()
        rule.onNodeWithTag("feedCard").assertDoesNotExist()
    }

    @Test fun emptyStateShowsTheEmptyMessageAndRetry() {
        val empty = FakeController(initialLoading = DesktopFeed.Loading.READY)
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(controller = empty, onBack = {}, onAddToPlaylist = {}, closeOnDispose = false)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feedEmpty").assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.feed_empty)).assertIsDisplayed()
        rule.onNodeWithTag("feedRetry").performClick()
        assertEquals(1, empty.addMoreCalls)
    }

    @Test fun offlineStateShowsTheOfflineMessageAndRetry() {
        val offline = FakeController(initialLoading = DesktopFeed.Loading.OFFLINE)
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(
                    controller = offline, onBack = {}, onAddToPlaylist = {},
                    offlineText = "Offline test message", closeOnDispose = false,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feedOffline").assertIsDisplayed()
        rule.onNodeWithText("Offline test message").assertIsDisplayed()
        rule.onNodeWithTag("feedRetry").performClick()
        assertEquals(1, offline.addMoreCalls)
    }

    @Test fun failedCardShowsTheFailureMessage() {
        val failed = FakeController(listOf(card1), initialFailed = setOf("s1"))
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(controller = failed, onBack = {}, onAddToPlaylist = {}, closeOnDispose = false)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feedFailed").assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.feed_failed)).assertIsDisplayed()
    }

    @Test fun keyboardIsIgnoredWhenDisabledSoDialogsKeepTheirKeys() {
        val controller = FakeController(listOf(card1, card2))
        rule.setContent {
            PrismDesktopTheme {
                FeedScreen(
                    controller = controller, onBack = {}, onAddToPlaylist = {},
                    keyboardEnabled = false, closeOnDispose = false,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feedPager").performKeyInput { pressKey(Key.DirectionDown) }
        rule.onNodeWithTag("feedPager").performKeyInput { pressKey(Key.Spacebar) }
        assertEquals(0, controller.current.value)
        assertEquals(0, controller.toggles)
    }

    @Test fun entryCardOpensTheFeed() {
        var opens = 0
        rule.setContent {
            PrismDesktopTheme { FeedEntryCard(onOpen = { opens++ }) }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("feedEntry").assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.feed_title)).assertIsDisplayed()
        rule.onNodeWithTag("feedEntry").performClick()
        assertEquals(1, opens)
    }
}
