package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SettingsSwitchHyphenationTest {
    @get:Rule val rule = createComposeRule()

    /** Ordinary wrapping at spaces must not switch a row to hyphenation. */
    @Test
    fun textThatFitsWrapsBetweenWordsAndStaysUnhyphenated() {
        val layout = layoutAt("Collapse long messages in this chat", 120.dp)

        assertTrue(layout.lineCount > 1)
        assertFalse(layout.breaksInsideWord())
    }

    /** A word wider than its line forces a break inside it, which the detector reports. */
    @Test
    fun wordWiderThanItsLineIsDetected() {
        val layout = layoutAt("Customized messages", 40.dp)

        assertTrue(layout.lineCount > 1)
        assertTrue(layout.breaksInsideWord())
    }

    /** Breaks at spaces, after hyphens and between CJK characters are not word splits. */
    @Test
    fun onlyBreaksBetweenTwoLettersOfOneWordCount() {
        assertFalse(breaksInsideWord("Wide group messages", listOf(5, 11, 19)))
        assertFalse(breaksInsideWord("Read aloud", listOf(10)))
        assertFalse(breaksInsideWord("Read-aloud", listOf(5, 10)))
        assertFalse(breaksInsideWord("折叠长消息", listOf(2, 5)))
        assertTrue(breaksInsideWord("Customized", listOf(6, 10)))
        assertTrue(breaksInsideWord("Wide group messages", listOf(5, 11, 14, 19)))
    }

    /** Lays [text] out at [width] with a fixed font size and returns the measured result. */
    private fun layoutAt(
        text: String,
        width: Dp,
    ): TextLayoutResult {
        var result: TextLayoutResult? = null
        rule.setContent {
            Text(
                text = text,
                modifier = Modifier.width(width),
                style = TextStyle(fontSize = 16.sp),
                onTextLayout = { result = it },
            )
        }
        rule.waitForIdle()
        return checkNotNull(result)
    }
}
