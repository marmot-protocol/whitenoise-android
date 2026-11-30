@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The packed slot layout keeps its footprint while slots come and go, and touches follow what is drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerToolbarSlotLayoutTest {
    @get:Rule val composeRule = createComposeRule()
    private var secondShown by mutableStateOf(false)
    private val clicks = mutableListOf<String>()

    /** A slot wrapping into a reserved second row leaves the group's height and its first slot where they were. */
    @Test
    fun wrappingSlotKeepsTheGroupInPlace() {
        render(width = 48, motion = false)
        val group = composeRule.onNodeWithTag(GROUP).fetchSemanticsNode().boundsInRoot
        val first = composeRule.onNodeWithTag(FIRST).fetchSemanticsNode().boundsInRoot
        assertEquals(2f * SLOT_DP, group.height, 0.5f)

        secondShown = true
        composeRule.waitForIdle()
        assertEquals(group, composeRule.onNodeWithTag(GROUP).fetchSemanticsNode().boundsInRoot)
        assertEquals(first, composeRule.onNodeWithTag(FIRST).fetchSemanticsNode().boundsInRoot)
    }

    /** While a slot glides aside for a newcomer, a tap on the gliding slot reaches it rather than the newcomer. */
    @Test
    fun glidingSlotKeepsItsTouches() {
        render(width = 96, motion = true)
        composeRule.mainClock.autoAdvance = false
        secondShown = true
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        val drawn = composeRule.onNodeWithTag(FIRST).fetchSemanticsNode().boundsInRoot
        composeRule.onRoot().performTouchInput { click(drawn.center) }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(listOf(FIRST), clicks)
    }

    /** Renders an end-aligned group [width] dp wide reserving two 48 dp slots, the second shown on demand. */
    private fun render(
        width: Int,
        motion: Boolean,
    ) {
        composeRule.setContent {
            ComposerToolbarSlotLayout(
                columns = width / SLOT_DP,
                reserved = 2,
                endAligned = true,
                motion = motion,
                modifier = Modifier.width(width.dp).testTag(GROUP),
            ) {
                Slot(FIRST)
                if (secondShown) Slot(SECOND)
            }
        }
        composeRule.waitForIdle()
    }

    /** A clickable 48 dp slot keyed and tagged [tag]. */
    @Composable
    private fun Slot(tag: String) {
        Box(
            Modifier
                .layoutId(tag)
                .size(SLOT_DP.dp)
                .testTag(tag)
                .clickable { clicks += tag },
        )
    }

    private companion object {
        const val SLOT_DP = 48
        const val GROUP = "group"
        const val FIRST = "first"
        const val SECOND = "second"
    }
}
