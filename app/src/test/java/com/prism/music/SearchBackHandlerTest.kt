package com.prism.music

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.components.SearchBackHandler
import com.prism.music.ui.components.SearchField
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Search's two-stage Back: clear an unfocused query first, then let the older Back handler run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class SearchBackHandlerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var unfocusRequester: FocusRequester

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun unfocus() {
        compose.runOnUiThread { unfocusRequester.requestFocus() }
        compose.waitForIdle()
    }

    @Test fun unfocusedNonemptyBackClearsOnceAndOnlyTheNextBackFallsThrough() {
        var query by mutableStateOf("needle")
        var version by mutableStateOf(0)
        var fallbackCalls = 0
        val clearedWith = mutableListOf<Int>()
        compose.setContent {
            BackHandler { fallbackCalls++ }
            SearchBackHandler(query, focused = false, onClear = {
                clearedWith += version
                query = ""
            })
        }
        compose.waitForIdle()

        // The callback captured by an earlier composition must not be the one Back calls.
        compose.runOnUiThread { version = 1 }
        compose.waitForIdle()
        back()

        assertEquals(listOf(1), clearedWith)
        assertEquals("", query)
        assertEquals(0, fallbackCalls)

        back()
        assertEquals(listOf(1), clearedWith)
        assertEquals(1, fallbackCalls)
    }

    @Test fun focusedNonemptyBackLeavesTheQueryAlone() {
        var query by mutableStateOf("needle")
        var clearCalls = 0
        // Keep the platform fallback from finishing the test Activity; there is deliberately no Compose fallback.
        compose.activity.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = Unit
        })
        compose.setContent {
            SearchBackHandler(query, focused = true, onClear = { clearCalls++; query = "" })
        }
        compose.waitForIdle()

        back()

        assertEquals("needle", query)
        assertEquals(0, clearCalls)
    }

    @Test fun emptyQueryBackFallsThrough() {
        var clearCalls = 0
        var fallbackCalls = 0
        compose.setContent {
            BackHandler { fallbackCalls++ }
            SearchBackHandler("", focused = false, onClear = { clearCalls++ })
        }
        compose.waitForIdle()

        back()

        assertEquals(0, clearCalls)
        assertEquals(1, fallbackCalls)
    }

    @Test fun whitespaceIsNonemptyAndClearsLikeTheFieldsX() {
        var query by mutableStateOf("   ")
        var clearCalls = 0
        var fallbackCalls = 0
        compose.setContent {
            BackHandler { fallbackCalls++ }
            SearchBackHandler(query, focused = false, onClear = { clearCalls++; query = "" })
        }
        compose.waitForIdle()

        back()

        assertEquals(1, clearCalls)
        assertEquals("", query)
        assertEquals(0, fallbackCalls)
    }

    @Test fun disabledHandlerFallsThroughWithoutClearing() {
        var clearCalls = 0
        var fallbackCalls = 0
        compose.setContent {
            BackHandler { fallbackCalls++ }
            SearchBackHandler("needle", focused = false, enabled = false, onClear = { clearCalls++ })
        }
        compose.waitForIdle()

        back()

        assertEquals(0, clearCalls)
        assertEquals(1, fallbackCalls)
    }

    @Test fun realSearchFieldBackClearsAfterDeselectionAndNeverRefocuses() {
        var query by mutableStateOf("")
        var focused by mutableStateOf(false)
        var clearCalls = 0
        var fallbackCalls = 0
        val focusChanges = mutableListOf<Boolean>()
        compose.setContent {
            unfocusRequester = remember { FocusRequester() }
            PrismTheme(AppSettings(reduceMotion = true), artworkColor = null) {
                BackHandler { fallbackCalls++ }
                SearchBackHandler(query, focused, onClear = { clearCalls++; query = "" })
                SearchField(
                    query = query,
                    hint = "Search",
                    onChange = { query = it },
                    onFocusedChange = { focusChanges += it },
                    modifier = Modifier.testTag("search-field"),
                )
                Box(Modifier.size(1.dp).focusRequester(unfocusRequester).focusable())
            }
        }
        compose.waitForIdle()

        compose.onNode(hasSetTextAction()).performTextInput("needle")
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsFocused()
        assertTrue("focus was reported", focusChanges.contains(true))

        unfocus()
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        assertTrue("unfocus was reported", focusChanges.contains(false))
        val afterUnfocus = focusChanges.toList()

        back()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()

        assertEquals(1, clearCalls)
        assertEquals(0, fallbackCalls)
        compose.onNode(hasSetTextAction()).assertTextEquals("")
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        assertEquals("Back must not refocus the field", afterUnfocus, focusChanges)
    }

    @Test fun disposingFocusedSearchFieldInLazyContentReportsUnfocus() {
        var query by mutableStateOf("")
        val focusChanges = mutableListOf<Boolean>()
        compose.setContent {
            unfocusRequester = remember { FocusRequester() }
            PrismTheme(AppSettings(reduceMotion = true), artworkColor = null) {
                LazyColumn(Modifier.height(220.dp).testTag("lazy-search")) {
                    items(12) { index ->
                        if (index == 0) {
                            SearchField(
                                query = query,
                                hint = "Search",
                                onChange = { query = it },
                                onFocusedChange = { focusChanges += it },
                                modifier = Modifier.fillMaxWidth().testTag("lazy-search-field"),
                            )
                        } else {
                            Box(Modifier.fillMaxWidth().height(80.dp))
                        }
                    }
                }
                Box(Modifier.size(1.dp).focusRequester(unfocusRequester).focusable())
            }
        }
        compose.waitForIdle()

        compose.onNode(hasSetTextAction()).performTextInput("needle")
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertIsFocused()
        assertTrue("focus was reported", focusChanges.contains(true))

        unfocus()
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        compose.onNodeWithTag("lazy-search").performScrollToIndex(11)
        compose.waitForIdle()

        assertTrue("the field left the lazy list", compose.onAllNodes(hasTestTag("lazy-search-field")).fetchSemanticsNodes().isEmpty())
        assertTrue("focus was reported before disposal", focusChanges.contains(true))
        assertFalse("disposal reports the field unfocused", focusChanges.last())
        assertFalse("the disposed field never focuses again", focusChanges.dropWhile { !it }.drop(1).any { it })
    }

    @Test fun ownerHandlerSurvivesSearchFieldLeavingLazyContent() {
        var query by mutableStateOf("")
        var focused by mutableStateOf(false)
        var fallbackCalls = 0
        compose.setContent {
            unfocusRequester = remember { FocusRequester() }
            PrismTheme(AppSettings(reduceMotion = true), artworkColor = null) {
                BackHandler { fallbackCalls++ }
                SearchBackHandler(query, focused) { query = "" }
                LazyColumn(Modifier.height(220.dp).testTag("owner-lazy-search")) {
                    items(21) { index ->
                        if (index == 0) SearchField(
                            query = query,
                            hint = "Search",
                            onChange = { query = it },
                            onFocusedChange = { focused = it },
                            modifier = Modifier.fillMaxWidth().testTag("owner-search-field"),
                        ) else Box(Modifier.fillMaxWidth().height(80.dp))
                    }
                }
                Box(Modifier.size(1.dp).focusRequester(unfocusRequester).focusable())
            }
        }
        compose.waitForIdle()

        compose.onNode(hasSetTextAction()).performTextInput("needle")
        compose.waitForIdle()
        unfocus()
        compose.onNodeWithTag("owner-lazy-search").performScrollToIndex(10)
        compose.waitForIdle()
        assertTrue("the field left the list", compose.onAllNodes(hasTestTag("owner-search-field")).fetchSemanticsNodes().isEmpty())

        back()
        assertEquals("", query)
        assertEquals(0, fallbackCalls)

        compose.onNodeWithTag("owner-lazy-search").performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertTextEquals("")
        back()
        assertEquals(1, fallbackCalls)
    }
}
