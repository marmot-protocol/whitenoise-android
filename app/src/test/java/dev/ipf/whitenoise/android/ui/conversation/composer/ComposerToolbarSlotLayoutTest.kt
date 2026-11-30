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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The packed toolbar keeps its footprint while slots come and go, and touches follow what is drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerToolbarSlotLayoutTest {
    @get:Rule val composeRule = createComposeRule()
    private var jumpShown by mutableStateOf(false)
    private val clicks = mutableListOf<String>()

    /** A jump wrapping into a reserved second row leaves the group's bounds and its first slot where they were. */
    @Test
    fun wrappingSlotKeepsTheGroupInPlace() {
        renderToolbar(listOf(ComposerShortcut.Emoji, ComposerShortcut.JumpBottom), width = 48.dp, heightLimit = 96.dp)
        val group = bounds(TOOLBAR)
        val first = bounds(slotTag(ComposerShortcut.Emoji))
        assertEquals(2f * SLOT_DP, group.height, 0.5f)

        jumpShown = true
        composeRule.waitForIdle()
        assertEquals(group, bounds(TOOLBAR))
        assertEquals(first, bounds(slotTag(ComposerShortcut.Emoji)))
    }

    /** Hiding a jump while the toolbar is scrolled to its last row never leaves that viewport empty. */
    @Test
    fun hiddenSlotNeverStrandsTheScrolledRow() {
        jumpShown = true
        renderToolbar(
            listOf(ComposerShortcut.More, ComposerShortcut.JumpBottom, ComposerShortcut.Emoji),
            width = 96.dp,
            heightLimit = 48.dp,
        )
        composeRule.onNodeWithTag(slotTag(ComposerShortcut.Emoji)).performScrollTo()
        composeRule.waitForIdle()

        jumpShown = false
        composeRule.waitForIdle()
        val viewport = bounds(TOOLBAR)
        composeRule.onNodeWithTag(slotTag(ComposerShortcut.Emoji)).assertIsDisplayed()
        val emoji = bounds(slotTag(ComposerShortcut.Emoji))
        val inside = emoji.top >= viewport.top - 1f && emoji.bottom <= viewport.bottom + 1f
        assertTrue("Emoji stays inside the viewport, was $emoji in $viewport", inside)
    }

    /** While a slot glides aside for a newcomer, a tap on the gliding slot reaches it rather than the newcomer. */
    @Test
    fun glidingSlotKeepsItsTouches() {
        composeRule.setContent {
            ComposerToolbarSlotLayout(
                columns = 2,
                endAligned = true,
                motion = true,
                modifier = Modifier.width((2 * SLOT_DP).dp),
            ) {
                Slot(FIRST)
                if (jumpShown) Slot(SECOND)
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        jumpShown = true
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        val drawn = bounds(FIRST)
        composeRule.onRoot().performTouchInput { click(drawn.center) }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(listOf(FIRST), clicks)
    }

    /** Renders a configured toolbar of [shortcuts] whose jumps follow [jumpShown]. */
    private fun renderToolbar(
        shortcuts: List<ComposerShortcut>,
        width: Dp,
        heightLimit: Dp,
    ) {
        val bindings =
            ComposerToolbarBindings(
                settings = ComposerToolbarSettings(),
                shortcuts = shortcuts,
                attachmentActions = emptyMap(),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                ExplanationHost {
                    ComposerConfiguredToolbar(
                        bindings = bindings,
                        width = width,
                        heightLimit = heightLimit,
                        shown = { it != ComposerShortcut.JumpBottom || jumpShown },
                    ) { _, modifier -> Box(modifier) }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** The bounds of the node tagged [tag]. */
    private fun bounds(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    /** The test tag of [shortcut]'s toolbar slot. */
    private fun slotTag(shortcut: ComposerShortcut) = "composer.shortcut.${shortcut.id}"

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
        const val TOOLBAR = "composer.shortcuts"
        const val FIRST = "first"
        const val SECOND = "second"
    }
}
