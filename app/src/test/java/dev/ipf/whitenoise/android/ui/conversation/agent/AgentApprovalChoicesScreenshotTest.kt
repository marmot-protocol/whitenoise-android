package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentApprovalChoice
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AppFontScale
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Three choices of an approval: one compact row while short, and full-width buttons when they do not fit. */
@Config(qualifiers = "en-rUS-w360dp-h800dp-xhdpi")
class AgentApprovalChoicesScreenshotTest : ShotsComposeV2Test() {
    private val sent = mutableListOf<AgentRequest>()

    /** Three short choices share a row, with refusing at one edge and allowing at the other. */
    @Test fun threeShortChoicesLight() {
        show("agent_approval_three_short_light", SHORT)
        val (once, always, deny) = SHORT.map(::boundsOf)
        assertEquals("one row", setOf(once.top), setOf(once.top, always.top, deny.top))
        assertTrue("allowing once is last", always.right <= once.left)
        val gap = always.left - deny.right
        assertTrue("refusing keeps its distance", gap > once.left - always.right)
        SHORT.forEach { button(it).assertHeightIsAtLeast(48.dp) }
    }

    @Test fun threeShortChoicesAmoled() = show("agent_approval_three_short_amoled", SHORT, amoled = true)

    /** In a group the sender's avatar leaves the card less room, where the short choices still share a row. */
    @Test fun threeShortChoicesInAGroupRow() {
        show("agent_approval_three_short_group", SHORT, amoled = true, width = 300.dp)
        assertEquals("one row", 1, SHORT.map { boundsOf(it).top }.toSet().size)
        SHORT.forEach { button(it).assertHeightIsAtLeast(48.dp) }
    }

    /** At double font scale the same choices stack at full width instead of breaking inside a word. */
    @Test fun threeShortChoicesAmoledLargeRtl() {
        show("agent_approval_three_short_amoled_large_rtl", SHORT, amoled = true, rtlLarge = true)
        assertStacked(SHORT)
    }

    /** Large text stacks them on a wide card too, where they would fit side by side. */
    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp-xhdpi")
    fun threeShortChoicesOnAWideCardStackWithLargeText() {
        show(name = null, SHORT, rtlLarge = true, width = 840.dp)
        assertStacked(SHORT)
    }

    /** The system's own font size counts as well as the app's. */
    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp-xhdpi")
    fun threeShortChoicesOnAWideCardStackWithALargeSystemFont() {
        show(name = null, SHORT, width = 840.dp) { 2f }
        assertStacked(SHORT)
    }

    /** The app's largest font size is not enough alone, but is together with a larger system font. */
    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp-xhdpi")
    fun threeShortChoicesOnAWideCardStackWithBothFontSizesLarge() {
        var system by mutableFloatStateOf(1f)
        show(name = null, SHORT, width = 840.dp, appFontScale = AppFontScale.ExtraLarge.factor) { system }
        assertEquals("one row", 1, SHORT.map { boundsOf(it).top }.toSet().size)
        system = 1.2f
        composeRule.waitForIdle()
        assertStacked(SHORT)
    }

    /** A long label gives every choice the full width, the primary first and refusing last. */
    @Test fun aLongChoiceStacksAmoled() {
        show("agent_approval_three_long_amoled", LONG, amoled = true)
        assertStacked(LONG)
    }

    /** On a narrow card short choices that do not fit side by side stack too. */
    @Test fun threeShortChoicesOnANarrowCard() {
        show(name = null, SHORT, width = 240.dp)
        assertStacked(SHORT)
    }

    /** Each button of the row sends its own choice, whatever order it is drawn in. */
    @Test fun eachChoiceSendsItself() {
        show(name = null, SHORT)
        SHORT.forEach { button(it).performClick() }
        assertEquals(SHORT.map { AgentRequest.Choice(choiceId = it.id, words = it.label) }, sent)
    }

    /** Each choice sits below the one before it at the same full width. */
    private fun assertStacked(choices: List<AgentApprovalChoice>) {
        val bounds = choices.map(::boundsOf)
        assertEquals("equal width", 1, bounds.map { it.width }.toSet().size)
        bounds.zipWithNext { upper, lower -> assertTrue("one below the other", upper.bottom <= lower.top) }
    }

    private fun button(choice: AgentApprovalChoice) = composeRule.onNode(hasText(choice.label) and hasClickAction())

    private fun boundsOf(choice: AgentApprovalChoice): Rect = button(choice).fetchSemanticsNode().boundsInRoot

    /** Draws a waiting approval with [choices], and records it when [name] is given. */
    private fun show(
        name: String?,
        choices: List<AgentApprovalChoice>,
        amoled: Boolean = false,
        rtlLarge: Boolean = false,
        width: Dp = 360.dp,
        appFontScale: Float = if (rtlLarge) 2f else 1f,
        systemFontScale: () -> Float = { 1f },
    ) {
        composeRule.setContent {
            ShotsTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = appFontScale,
                rtl = rtlLarge,
            ) {
                val density = Density(LocalDensity.current.density, systemFontScale())
                CompositionLocalProvider(LocalDensity provides density) {
                    Surface {
                        Box(Modifier.width(width).padding(12.dp).testTag(TAG)) {
                            AgentApprovalCard(
                                approval(choices),
                                AgentItemActions(agentName = "Codex", enabled = true, onSend = { sent += it }),
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        name?.let { composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$it.png") }
    }

    /** A command approval as Codex sends it, offering [choices]. */
    private fun approval(choices: List<AgentApprovalChoice>) =
        AgentItem(
            rowId = "approval",
            agentPubkeyHex = "c0de",
            version = 1,
            state = AgentItemState.Waiting,
            title = "Run command",
            text = "npm test",
            itemId = "approval",
            session = "s",
            turn = "t",
            body = AgentItemBody.Approval(choices, null),
        )

    private companion object {
        const val TAG = "agent-approval-choices"
        val SHORT = listOf(choice("Allow once", true), choice("Always allow", true), choice("Deny", false))
        val LONG = listOf(choice("Allow once", true), choice("Allow for this session", true), choice("Deny", false))

        fun choice(
            label: String,
            allows: Boolean,
        ) = AgentApprovalChoice(id = label.lowercase(), label = label, allows = allows)
    }
}
