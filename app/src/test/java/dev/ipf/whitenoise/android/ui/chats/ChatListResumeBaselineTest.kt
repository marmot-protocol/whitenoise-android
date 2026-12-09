package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Issue #3780: rows reordered while the app was in the background must accept
 * a tap on the first frame after resume, while live reorders keep the #1828 gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatListResumeBaselineTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val rowHeight = 48.dp
    private val lifecycleOwner = ResumeTestLifecycleOwner()

    // Enough rows to scroll, so a keyed anchor could hide a promoted head above the viewport.
    private val filler = (0 until 27).map { "R$it" }
    private var itemIds by mutableStateOf(order("A", "B", "C"))
    private val openedIds = mutableListOf<String>()
    private var interactionsEnabled = true
    private var headCorrectionsStarted = 0
    private lateinit var listState: LazyListState

    private fun order(vararg head: String): List<String> = head.toList() + filler

    private fun setHarness() {
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                listState = rememberLazyListState()
                ChatListHeadReorderMotionHarness(
                    itemIds = itemIds,
                    listState = listState,
                    rowHeight = rowHeight,
                    onOpen = openedIds::add,
                    onRowsComposed = { _, enabled -> interactionsEnabled = enabled },
                    onHeadScrollCorrectionStarted = { headCorrectionsStarted += 1 },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
    }

    /** Models a background change that lands in the same main-thread turn as ON_START. */
    private fun resumeWith(order: List<String>) {
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.CREATED }
        composeRule.runOnUiThread {
            itemIds = order
            lifecycleOwner.currentState = Lifecycle.State.RESUMED
        }
    }

    private fun advanceFrames(count: Int) {
        repeat(count) {
            // Publishes pending state changes, so the next frame composes them.
            composeRule.runOnIdle { }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.runOnIdle { }
        }
    }

    private fun tap(id: String) {
        composeRule.onNodeWithTag(chatListHeadReorderRowTag(id)).performTouchInput {
            down(center)
            up()
        }
        composeRule.runOnIdle { }
    }

    private fun rowTop(id: String): Float =
        composeRule
            .onNodeWithTag(chatListHeadReorderRowTag(id))
            .fetchSemanticsNode()
            .boundsInRoot
            .top

    private fun tapListAt(y: Float) {
        composeRule.onNodeWithTag(CHAT_LIST_HEAD_REORDER_LIST_TAG).performTouchInput {
            down(Offset(centerX, y))
            up()
        }
        composeRule.runOnIdle { }
    }

    private fun tapListTop() = tapListAt(24f)

    private fun stopAndResume() {
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.CREATED }
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.RESUMED }
    }

    /** Every row is in its final slot with the list flush at the top (bounds clip, so check the scroll too). */
    private fun assertFlushResumedOrder(expected: List<String> = listOf("C", "A", "B")) {
        composeRule.runOnIdle {
            assertEquals(0, listState.firstVisibleItemIndex)
            assertEquals(0, listState.firstVisibleItemScrollOffset)
        }
        expected.forEachIndexed { index, id -> assertEquals(48f * index, rowTop(id), 0.5f) }
    }

    @Test fun headPromotedInTheBackgroundIsPlacedAndTappableOnTheFirstResumedFrame() {
        setHarness()
        resumeWith(order("C", "A", "B"))
        advanceFrames(1)
        assertFlushResumedOrder()
        tapListTop()
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun listFirstComposedWhileStoppedGetsABaselineWhenItStarts() {
        // The observer is added after the stop, so only the seeded state knows the list is hidden.
        lifecycleOwner.currentState = Lifecycle.State.CREATED
        setHarness()
        composeRule.runOnUiThread { itemIds = order("C", "A", "B") }
        advanceFrames(1)
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.RESUMED }
        advanceFrames(1)
        assertFlushResumedOrder()
        tapListTop()
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun headPromotionComposedWhileStoppedIsTappableOnTheFirstResumedFrame() {
        setHarness()
        // A stopped window keeps recomposing; only its animation clock pauses.
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.CREATED }
        composeRule.runOnUiThread { itemIds = order("C", "A", "B") }
        advanceFrames(2)
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.RESUMED }
        advanceFrames(1)
        assertFlushResumedOrder()
        tapListTop()
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun liveHeadMotionInterruptedByTheBackgroundDoesNotHoldInputAfterResume() {
        setHarness()
        composeRule.runOnUiThread { itemIds = order("C", "A", "B") }
        advanceFrames(1)
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.CREATED }
        advanceFrames(1)
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.RESUMED }
        advanceFrames(1)
        composeRule.runOnIdle { assertEquals(0, listState.firstVisibleItemIndex) }
        tap("C")
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun headCorrectionInterruptedWithoutAStoppedFrameIsSettledOnTheFirstResumedFrame() {
        setHarness()
        composeRule.runOnUiThread { itemIds = order("C", "A", "B") }
        advanceFrames(1)
        composeRule.runOnIdle {
            assertEquals("the live promotion must start a head correction", 1, headCorrectionsStarted)
            assertTrue("the correction must still be running when the app stops", listState.isScrollInProgress)
            assertFalse(interactionsEnabled)
        }
        // Stop and start before the stopped window composes again.
        stopAndResume()
        advanceFrames(1)
        assertFlushResumedOrder()
        tapListTop()
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun placementStillRunningWhenStoppedIsSettledOnTheFirstResumedFrame() {
        setHarness()
        composeRule.runOnUiThread { itemIds = order("A", "C", "B") }
        advanceFrames(1)
        stopAndResume()
        advanceFrames(1)
        assertEquals(48f, rowTop("C"), 0.5f)
        assertEquals(96f, rowTop("B"), 0.5f)
        tapListAt(72f)
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun rowInsertedWhileStoppedIsInPlaceAndTappableOnTheFirstResumedFrame() {
        setHarness()
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.CREATED }
        composeRule.runOnUiThread { itemIds = order("A", "N", "B", "C") }
        advanceFrames(1)
        composeRule.runOnUiThread { lifecycleOwner.currentState = Lifecycle.State.RESUMED }
        advanceFrames(1)
        assertEquals(48f, rowTop("N"), 0.5f)
        tapListAt(72f)
        composeRule.runOnIdle { assertEquals(listOf("N"), openedIds) }
    }

    @Test fun sameHeadReorderInTheBackgroundIsTappableOnTheFirstResumedFrame() {
        setHarness()
        resumeWith(order("A", "C", "B"))
        advanceFrames(1)
        assertEquals(48f, rowTop("C"), 0.5f)
        tap("C")
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun liveReorderAfterTheResumedFrameKeepsTheMotionGate() {
        setHarness()
        resumeWith(order("B", "A", "C"))
        advanceFrames(2)
        composeRule.runOnUiThread { itemIds = order("C", "B", "A") }
        advanceFrames(1)
        // Live motion starts from the snapped slot (index 2), not from a list edge.
        val movingTop = rowTop("C")
        assertTrue(
            "C should be moving up from its resumed slot, was at $movingTop",
            movingTop > 0.5f && movingTop <= 96.5f,
        )
        // Read the gate rather than tapping: a press on the scrolling list would catch the
        // head correction like a user drag.
        composeRule.runOnIdle { assertFalse("live motion must close row input", interactionsEnabled) }
        composeRule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + 500L)
        composeRule.runOnIdle { assertTrue(interactionsEnabled) }
        assertFlushResumedOrder(listOf("C", "B", "A"))
        tap("C")
        composeRule.runOnIdle { assertEquals(listOf("C"), openedIds) }
    }

    @Test fun reorderWithoutABackgroundTripKeepsTheMotionGate() {
        setHarness()
        // ON_START without a preceding ON_STOP (initial registration replay) is not a resume.
        composeRule.runOnUiThread {
            itemIds = order("A", "C", "B")
            lifecycleOwner.currentState = Lifecycle.State.RESUMED
        }
        advanceFrames(1)
        tap("C")
        composeRule.runOnIdle { assertEquals(emptyList<String>(), openedIds) }
    }

    /** A real drag advances the viewport without invalidating the chat-list motion caller. */
    @Test fun startingADragLeavesTheListMotionCallerComposed() {
        val itemIds = List(30) { it.toString() }
        var compositions = 0
        lateinit var state: LazyListState
        composeRule.setContent {
            state = rememberLazyListState()
            ChatListHeadReorderMotionHarness(
                itemIds = itemIds,
                listState = state,
                rowHeight = 48.dp,
                onRowsComposed = { _, _ -> compositions++ },
            )
        }
        val before = composeRule.runOnIdle { compositions }
        composeRule.onNodeWithTag(CHAT_LIST_HEAD_REORDER_LIST_TAG).performTouchInput {
            down(center)
            moveTo(center - Offset(0f, height / 3f))
            up()
        }
        composeRule.runOnIdle {
            assertTrue(state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0)
            assertEquals(before, compositions)
        }
    }
}

private class ResumeTestLifecycleOwner : LifecycleOwner {
    private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
    override val lifecycle: Lifecycle = registry
    var currentState: Lifecycle.State
        get() = registry.currentState
        set(value) {
            registry.currentState = value
        }
}
