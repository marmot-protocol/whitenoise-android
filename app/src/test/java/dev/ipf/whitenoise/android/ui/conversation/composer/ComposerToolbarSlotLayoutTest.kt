@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** The packed toolbar keeps its footprint while slots come and go, and touches follow what is drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerToolbarSlotLayoutTest {
    @get:Rule val composeRule = createComposeRule()
    private var jumpShown by mutableStateOf(false)
    private val clicks = mutableListOf<String>()

    /** Reordering an already mounted toolbar must not replay the entrance on every surviving action. */
    @Test
    fun insertingAndRemovingGalleryPreservesTheExistingSlotNodes() {
        val more = ComposerShortcut.More
        val camera = ComposerShortcut.Camera
        val gallery = ComposerShortcut.Gallery
        var actions by mutableStateOf(listOf(more, camera))
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    ExplanationHost {
                        ComposerConfiguredToolbar(
                            bindings = ComposerToolbarBindings(ComposerToolbarSettings(actions), actions, emptyMap()),
                            width = 144.dp,
                            heightLimit = 48.dp,
                            motion = rememberComposerAccessoryEntranceGate(),
                        ) { _, modifier -> Box(modifier) }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val moreNode = composeRule.onNodeWithTag(slotTag(more))
        val cameraNode = composeRule.onNodeWithTag(slotTag(camera))
        val moreId = moreNode.fetchSemanticsNode().id
        val cameraId = cameraNode.fetchSemanticsNode().id
        for (next in listOf(listOf(camera, gallery, more), listOf(more, camera))) {
            composeRule.mainClock.autoAdvance = false
            composeRule.runOnUiThread {
                actions = next
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals(cameraId, cameraNode.fetchSemanticsNode().id)
            assertEquals(moreId, moreNode.fetchSemanticsNode().id)
            composeRule.mainClock.autoAdvance = true
            composeRule.waitForIdle()
            val left = bounds(TOOLBAR).left
            assertEquals(left + next.indexOf(camera) * SLOT_DP, bounds(slotTag(camera)).left, 0.5f)
            assertEquals(left + next.indexOf(more) * SLOT_DP, bounds(slotTag(more)).left, 0.5f)
        }
    }

    /** Exercise both directions of the two-slot swap with a third icon entering between them. */
    @Test
    fun crossingGlyphsHaveClearanceAndTheRowNeverGoesBlank() {
        for (pitch in listOf(36, 48)) {
            for (step in 0..pitch) {
                checkClearance(listOf(pitch - step, pitch, step * 2), listOf(0, 2), pitch)
                checkClearance(listOf((pitch - step) * 2, step), listOf(0, 1), pitch)
            }
        }
    }

    /** The top glyph stays opaque while lower glyphs have enough room whenever visible. */
    private fun checkClearance(
        x: List<Int>,
        moving: List<Int>,
        pitch: Int,
    ) {
        val offsets = x.map { IntOffset(it, 0) }
        val alpha = x.indices.map { composerSlotOpacity(it, offsets, moving, pitch, 24) }
        assertEquals(1f, alpha[moving.first()], 0f)
        val visible = x.indices.filter { alpha[it] > 0f }
        for (index in visible) {
            assertTrue(visible.all { it == index || abs(x[index] - x[it]) > 24 })
        }
    }

    /** A jump wrapping into a reserved second row keeps the group's bounds and anchors its primary slot at bottom. */
    @Test
    fun wrappingSlotKeepsTheGroupInPlace() {
        renderToolbar(listOf(ComposerShortcut.Emoji, ComposerShortcut.JumpBottom), width = 48.dp, heightLimit = 96.dp)
        val group = bounds(TOOLBAR)
        val first = bounds(slotTag(ComposerShortcut.Emoji))
        assertEquals(2f * SLOT_DP, group.height, 0.5f)
        assertEquals("primary slot stays anchored to the bottom row", group.bottom, first.bottom, 0.5f)

        jumpShown = true
        composeRule.waitForIdle()
        assertEquals(group, bounds(TOOLBAR))
        assertEquals(first, bounds(slotTag(ComposerShortcut.Emoji)))
        val jump = bounds(slotTag(ComposerShortcut.JumpBottom))
        assertEquals("overflow slot rises cleanly above the primary row", group.top, jump.top, 0.5f)
    }

    /** Changing adaptive slot pitch glides existing slots smoothly rather than snapping immediately. */
    @Test
    fun adaptivePitchChangeGlidesSlotsSmoothly() {
        var slotPitch by mutableStateOf(48.dp)
        composeRule.setContent {
            ComposerToolbarSlotLayout(
                columns = 2,
                endAligned = false,
                motion = true,
                modifier = Modifier.width(slotPitch * 2),
            ) {
                Box(Modifier.layoutId(FIRST).size(slotPitch, 48.dp).testTag(FIRST))
                Box(Modifier.layoutId(SECOND).size(slotPitch, 48.dp).testTag(SECOND))
            }
        }
        composeRule.waitForIdle()
        val startX = bounds(SECOND).left
        assertEquals(48f, startX, 0.5f)

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread {
            slotPitch = 40.dp
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(40f, bounds(SECOND).width, 0.5f)
        val midX = bounds(SECOND).left
        assertTrue("slot glides smoothly between 48dp and 40dp, was $midX", midX in 40.5f..47.5f)

        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(40f, bounds(SECOND).left, 0.5f)
    }

    /** Wrapping from 1 row to 2 rows inside a bottom-aligned container never lifts primary bottom-row slots upward. */
    @Test
    fun wrappingToSecondRowKeepsBottomRowStationaryInWindowCoordinates() {
        var count by mutableStateOf(2)
        composeRule.setContent {
            Box(Modifier.size(96.dp, 144.dp), contentAlignment = androidx.compose.ui.Alignment.BottomStart) {
                ComposerToolbarSlotLayout(
                    columns = 2,
                    endAligned = false,
                    motion = true,
                    modifier = Modifier.width(96.dp),
                ) {
                    Box(Modifier.layoutId(FIRST).size(48.dp).testTag(FIRST))
                    Box(Modifier.layoutId(SECOND).size(48.dp).testTag(SECOND))
                    if (count >= 3) {
                        Box(Modifier.layoutId("third").size(48.dp).testTag("third"))
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val initialFirst = bounds(FIRST)
        assertEquals(144f, initialFirst.bottom, 0.5f)

        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread {
            count = 3
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("frame 0 keeps primary slot pinned to bottom", initialFirst.top, bounds(FIRST).top, 0.5f)
        assertEquals("overflow slot appears on upper row", initialFirst.top, bounds("third").bottom, 0.5f)
        composeRule.mainClock.advanceTimeBy(64)
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("mid-animation keeps primary slot pinned to bottom", initialFirst.top, bounds(FIRST).top, 0.5f)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals("settled keeps primary slot pinned to bottom", initialFirst.top, bounds(FIRST).top, 0.5f)
        assertEquals("overflow rises above bottom row", initialFirst.top, bounds("third").bottom, 0.5f)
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
