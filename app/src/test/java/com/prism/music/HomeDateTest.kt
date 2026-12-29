package com.prism.music

import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.prism.music.ui.screens.HomeDate
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.9.1 check: at font size 1.3 Home's date was cut off ("THURSDAY, DECEMBER ..."). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class HomeDateTest {
    @get:Rule val compose = createComposeRule()

    @Test fun theDateIsWholeAtLargeText() {
        RuntimeEnvironment.setFontScale(1.3f)
        // The room left beside Home's three round buttons on a 360 dp phone.
        compose.setContent { MaterialTheme { Box(Modifier.width(176.dp)) { HomeDate("Thursday, December 24") } } }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("THURSDAY, DECEMBER 24").fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertFalse(layouts.single().hasVisualOverflow)
    }

    private fun rows(greeting: String): Pair<Int, Float> {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(greeting).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.single().lineCount to layouts.single().layoutInput.style.fontSize.value
    }

    /** 1.9.2's round on the A16 (384 dp): "Good morning" stood on two rows beside the three round buttons. */
    @Test fun theGreetingStaysOnOneRow() {
        compose.setContent {
            com.prism.music.ui.theme.PrismTheme(com.prism.music.data.prefs.AppSettings(), artworkColor = null) {
                androidx.compose.foundation.layout.Column {
                    Box(Modifier.width(200.dp)) { com.prism.music.ui.screens.GreetingText("Good morning") }
                    Box(Modifier.width(360.dp)) { com.prism.music.ui.screens.GreetingText("Good evening") }
                    Box(Modifier.width(200.dp)) { com.prism.music.ui.screens.GreetingText("Welcome back to your own music") }
                }
            }
        }
        val (one, size) = rows("Good morning")
        val (wide, full) = rows("Good evening")
        val (long, longSize) = rows("Welcome back to your own music")
        org.junit.Assert.assertEquals(1, one)
        org.junit.Assert.assertEquals(1, wide)
        org.junit.Assert.assertTrue("$size of $full", size in full * 0.78f..full)
        // One that can't fit keeps its size.
        org.junit.Assert.assertTrue(long > 1)
        org.junit.Assert.assertEquals(full, longSize)
    }
}
