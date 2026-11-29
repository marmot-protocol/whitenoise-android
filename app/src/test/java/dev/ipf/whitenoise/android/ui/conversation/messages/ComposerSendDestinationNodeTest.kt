package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.ComposerSendMotion
import dev.ipf.whitenoise.android.ui.conversation.ComposerSendSource
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The send destination is a value-equal modifier node: bubbles that are not the active destination keep an equal
 * modifier across recompositions so their frame can skip, and only the active destination tracks its position.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerSendDestinationNodeTest {
    @get:Rule
    val rule = createComposeRule()

    /** Elements built from equal inputs are equal; a different presentation id is a different element. */
    @Test
    fun inactiveModifierIsEqualAcrossRecompositions() {
        val motion = ComposerSendMotion().apply { enabled = true }
        val captured = mutableListOf<Pair<Modifier, Modifier>>()
        var tick by mutableIntStateOf(0)
        rule.setContent {
            WhiteNoiseTheme {
                tick.let {}
                val presentation = messageBubblePresentation(deleted = false, mine = true)
                captured +=
                    Modifier.composerSendDestination("row-1", motion, presentation, true) to
                    Modifier.composerSendDestination("row-1", null, presentation, true)
                Box(Modifier.size(10.dp))
            }
        }
        rule.runOnIdle { tick++ }
        rule.runOnIdle { tick++ }
        rule.waitForIdle()
        assertTrue("Expected recompositions, saw ${captured.size}", captured.size >= 2)
        captured.forEach { (withMotion, withoutMotion) ->
            assertEquals(captured.first().first, withMotion)
            assertEquals(captured.first().second, withoutMotion)
        }
    }

    /** The destination receives its frame when its flight starts, even though it was laid out before acceptance. */
    @Test
    fun destinationReceivesItsFrameWhenTheFlightStartsAfterLayout() {
        val motion = ComposerSendMotion().apply { enabled = true }
        var textLayout: TextLayoutResult? = null
        rule.setContent {
            WhiteNoiseTheme {
                val presentation = messageBubblePresentation(deleted = false, mine = true)
                Text("x", onTextLayout = { textLayout = it })
                Box(Modifier.composerSendDestination("accepted", motion, presentation, true).size(40.dp))
                Box(Modifier.composerSendDestination("sibling", motion, presentation, true).size(40.dp))
            }
        }
        rule.waitForIdle()
        assertTrue(motion.diagnosticState.contains("destinationFrame=false"))
        val bounds = Rect(0f, 0f, 300f, 80f)
        val source =
            ComposerSendSource(
                text = "x",
                ownerGeneration = 0L,
                layout = checkNotNull(textLayout),
                surface = bounds,
                editor = bounds,
                fill = Color.Black,
                border = Color.Transparent,
                topRadius = 0f,
                bottomRadius = 0f,
                strokeWidth = 0f,
                paragraphDirection = ResolvedTextDirection.Ltr,
            )
        rule.runOnIdle { assertTrue(motion.accept(source, "accepted", 1L)) }
        rule.waitForIdle()
        rule.onNodeWithTag(composerSendDestinationTag("accepted")).assertIsDisplayed()
        rule.onNodeWithTag(composerSendDestinationTag("sibling")).assertIsDisplayed()
        assertTrue(motion.diagnosticState, motion.diagnosticState.contains("destinationFrame=true"))
        assertTrue(motion.presentation("accepted").coversNative)
        assertFalse(motion.presentation("sibling").coversNative)
    }
}
