package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The old last line and timestamp must be gone before the compact preview blends in. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FocusedCompactEndingTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun measuredEndingIsOpaqueBeforePreviewInEitherDirection() {
        val style = FocusedLiftContainerStyle(fillColor = Color.Black, lastLineDepth = { 60f })
        composeRule.setContent {
            Canvas(Modifier.size(200.dp, 160.dp).testTag("ending")) {
                drawRect(Color.Magenta)
                drawCompactBottomFeather(Rect(Offset.Zero, size), 1f, style)
            }
        }
        val pixels = composeRule.onNodeWithTag("ending").captureToImage().toPixelMap()
        assertEquals("earlier line remains", Color.Magenta, pixels[100, 88])
        for (y in 100 until 160) {
            assertEquals("old ending at y=$y", Color.Black, pixels[100, y])
        }
    }
}
