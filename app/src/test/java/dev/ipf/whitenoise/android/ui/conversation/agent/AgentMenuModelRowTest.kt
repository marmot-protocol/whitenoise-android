package dev.ipf.whitenoise.android.ui.conversation.agent

import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** The Model row of an open agent menu whose agent reports another model. */
@Config(qualifiers = "en-rUS-w360dp-h800dp-xhdpi")
class AgentMenuModelRowTest : ShotsComposeV2Test() {
    private var model by mutableStateOf("gpt-5.5")

    /** At Android's largest font size a longer model wraps in the room the row had at first, so Stop stays in place. */
    @Test fun aLongerModelIsWholeAndMovesNoStop() = assertALongerModelFits(rtl = false)

    /** The same, right to left. */
    @Test fun aLongerModelIsWholeAndMovesNoStopRtl() = assertALongerModelFits(rtl = true)

    /** At the normal size the row stays compact, and a model too long for its line is cut cleanly. */
    @Test
    fun aModelTooLongForItsLineMovesNoStop() {
        open(fontScale = 1f)
        val stop = stopOnScreen()

        model = "gpt-5.2-codex-max-with-a-very-long-name"
        composeRule.waitForIdle()
        val layout = layoutOf("GPT-5.2 Codex")
        assertEquals(1, layout.lineCount)
        assertTrue(layout.isLineEllipsized(0))
        assertTrue("the line is cut off", layout.getLineBottom(0) <= layout.size.height)
        assertEquals(stop, stopOnScreen())
    }

    private fun assertALongerModelFits(rtl: Boolean) {
        open(LARGEST_FONT_SCALE, rtl)
        assertEquals(1, layoutOf("GPT-5.5").lineCount)
        val stop = stopOnScreen()

        model = "gpt-5.2-codex-max"
        composeRule.waitForIdle()
        val layout = layoutOf("GPT-5.2 Codex Max")
        assertEquals(2, layout.lineCount)
        assertEquals("GPT-5.2 Codex Max".length, layout.getLineEnd(1, visibleEnd = true))
        assertFalse("the second line is cut off", layout.didOverflowHeight)
        assertEquals(stop, stopOnScreen())
    }

    private fun open(
        fontScale: Float,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = false, fontScale = fontScale, rtl = rtl) {
                Surface {
                    Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                        AgentComposerSelector(
                            entries = listOf(codex()),
                            onSet = { _, _, _ -> },
                            onDetails = {},
                            onTarget = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.waitForIdle()
    }

    private fun codex() =
        AgentSelectorEntry(
            pubkeyHex = CODEX,
            name = "Codex",
            pictureUrl = null,
            status = AgentStatus.Working,
            session = "session",
            lab = AgentLab.OpenAi,
            settings = listOf(AgentSelectorSetting(AgentSessionSetting("model", "Model", model, listOf(model)), true)),
            stop = AgentItemActions(agentName = "Codex", enabled = true, onSend = {}),
        )

    /** Where Stop is on the screen: its place in the menu's window, and where that window is now. */
    private fun stopOnScreen(): Rect {
        val node = composeRule.onNodeWithTag("$AGENT_MENU_STOP_TAG_PREFIX.$CODEX").fetchSemanticsNode()
        val window = (node.root as ViewRootForTest).view.rootView.layoutParams as WindowManager.LayoutParams
        return node.boundsInRoot.translate(window.x.toFloat(), window.y.toFloat())
    }

    private fun layoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text, substring = true, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private companion object {
        val CODEX = "a1".repeat(32)

        /** What Android's 200% makes of the 14 sp of a row's value: 26 dp. */
        const val LARGEST_FONT_SCALE = 26f / 14f
    }
}
