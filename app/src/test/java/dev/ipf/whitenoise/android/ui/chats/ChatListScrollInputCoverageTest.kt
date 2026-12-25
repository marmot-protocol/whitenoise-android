package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.SwipeAction
import dev.ipf.whitenoise.android.state.SwipePreferenceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The chat list keeps following a finger while its rows change, and a press during the change
 * still opens nothing (#1828). Every test holds the animation clock and checks that the change
 * really closed row input, so a pass cannot come from an open gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatListScrollInputCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private var itemIds by mutableStateOf((0 until ROW_COUNT).map { "row-$it" })
    private lateinit var listState: LazyListState
    private var rowInputOpen = true
    private val openedIds = mutableListOf<String>()
    private val swipeActions = mutableListOf<SwipeAction>()
    private val swipeScope = AtomicBoolean(true)

    /** Two chats on screen change places under a dragging finger. */
    @Test fun aVisibleReorderDoesNotStopTheDrag() = assertDragSurvives { ids -> ids.swapped(24, 27) }

    /** A chat far below the screen receives a message and becomes the first one. */
    @Test fun anOffscreenPromotionDoesNotStopTheDrag() = assertDragSurvives { ids -> listOf(ids[50]) + (ids - ids[50]) }

    /** The next page of chats loads during the drag. */
    @Test fun anAppendedPageDoesNotStopTheDrag() {
        val nextPage = (0 until ROW_COUNT).map { "older-$it" }
        assertDragSurvives { ids -> ids + nextPage }
    }

    /** A swipe that begins while the rows still move scrolls and flings like any other. */
    @Test fun aSwipeStartedDuringTheChangeScrolls() {
        mountList()
        changeRows { ids -> ids.swapped(24, 27) }
        touch { down(center) }
        val pressed = anchorOffset()
        drag()
        assertTrue("the swipe must scroll the list", anchorOffset() <= pressed - STEP_PX)
        assertFalse("the swipe must end before the rows settle", rowInputOpen)
        assertFlingAfterRelease()
    }

    /** A finger that catches a running fling keeps the list even before it passes touch slop. */
    @Test fun aFingerThatCatchesAFlingKeepsTheList() {
        mountList()
        touch { down(center) }
        drag()
        touch { up() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { assertTrue("the list must still fling", listState.isScrollInProgress) }
        touch { down(center) }
        changeRows { ids -> ids.swapped(0, 1) }
        touch { moveBy(Offset(0f, -2f)) }
        assertFollowsFinger()
        assertFlingAfterRelease()
    }

    /** Neither a still press nor one that trembles below touch slop may open a chat. */
    @Test fun aPressDuringTheChangeOpensNothing() {
        mountList()
        touch { down(center) }
        changeRows { ids -> ids.swapped(24, 27) }
        touch { up() }
        touch {
            down(center)
            moveBy(Offset(0f, -2f))
        }
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        composeRule.runOnIdle { assertTrue("the rows must have settled", rowInputOpen) }
        touch { up() }
        assertNothingOpened()
    }

    /** A second finger that taps a row while the first one scrolls opens nothing. */
    @Test fun aSecondFingerDuringAScrollOpensNothing() {
        mountList()
        touch { down(0, center) }
        drag()
        changeRows { ids -> ids.swapped(24, 27) }
        touch { down(1, Offset(center.x, center.y + 200f)) }
        touch { up(1) }
        assertFollowsFinger()
        touch { up(0) }
        assertNothingOpened()
    }

    /** The change springs a held swipe back. The same finger may not move the row or act on it afterwards. */
    @Test fun aSwipeCanceledByTheChangeStaysCanceled() {
        mountList(swipes = true)
        touch { down(center) }
        touch { moveBy(Offset(SWIPE_PX, 0f)) }
        composeRule.mainClock.advanceTimeBy(DRAW_MILLIS)
        composeRule.onNodeWithTag(SWIPE_CUE).assertExists()
        changeRows { ids -> ids.swapped(24, 27) }
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        composeRule.runOnIdle { assertTrue("the rows must have settled", rowInputOpen) }
        composeRule.onNodeWithTag(SWIPE_CUE).assertDoesNotExist()
        touch { moveBy(Offset(2f, 0f)) }
        composeRule.mainClock.advanceTimeBy(DRAW_MILLIS)
        composeRule.onNodeWithTag(SWIPE_CUE).assertDoesNotExist()
        assertOnlyTheNextPressSwipes()
    }

    /** A press that lies still through the whole change may not start a swipe once the rows have settled. */
    @Test fun aPressHeldThroughTheChangeStartsNoSwipe() {
        mountList(swipes = true)
        touch { down(center) }
        changeRows { ids -> ids.swapped(24, 27) }
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        composeRule.runOnIdle { assertTrue("the rows must have settled", rowInputOpen) }
        touch { moveBy(Offset(SWIPE_PX, 0f)) }
        composeRule.mainClock.advanceTimeBy(DRAW_MILLIS)
        val cueShown = composeRule.onAllNodesWithTag(SWIPE_CUE).fetchSemanticsNodes().isNotEmpty()
        assertOnlyTheNextPressSwipes()
        assertFalse("the row must not follow the finger", cueShown)
    }

    /** Lifts the finger without an action, then swipes with a new press, which must act. */
    private fun assertOnlyTheNextPressSwipes() {
        touch { up() }
        assertNothingOpened()
        assertEquals(emptyList<SwipeAction>(), swipeActions)

        touch { down(center) }
        touch { moveBy(Offset(SWIPE_PX, 0f)) }
        touch { up() }
        assertNothingOpened()
        assertEquals("the next swipe must act", listOf(SwipeAction.PinUnpin), swipeActions)
    }

    /** Starts a drag, applies [change] between two move events and checks the drag and its fling. */
    private fun assertDragSurvives(change: (List<String>) -> List<String>) {
        mountList()
        touch { down(center) }
        drag()
        composeRule.runOnIdle { assertTrue("the drag must have started", listState.isScrollInProgress) }
        changeRows(change)
        assertFollowsFinger()
        assertFlingAfterRelease()
    }

    /** Every pixel the finger moves is a pixel the anchor row moves. */
    private fun assertFollowsFinger() {
        val before = anchorOffset()
        drag()
        val moved = before - anchorOffset()
        assertTrue("the list must follow the finger, moved $moved", moved in STEPS * STEP_PX - 1..STEPS * STEP_PX + 1)
    }

    /** Lifts the finger and expects the list to run on without opening a row. */
    private fun assertFlingAfterRelease() {
        touch { up() }
        val released = scrollPosition()
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        val settled = scrollPosition()
        assertTrue("a fling must follow the release: $released to $settled", settled > released + STEP_PX)
        assertNothingOpened()
    }

    /** Lets everything settle, then checks that no row was activated. */
    private fun assertNothingOpened() {
        composeRule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        composeRule.runOnIdle { assertEquals(emptyList<String>(), openedIds) }
    }

    /** Publishes a new order and draws its first frame, which must have closed row input. */
    private fun changeRows(change: (List<String>) -> List<String>) {
        composeRule.runOnUiThread { itemIds = change(itemIds) }
        composeRule.runOnIdle { }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { assertFalse("the change must close row input", rowInputOpen) }
    }

    /** Moves the finger up in steps short enough for the row change to stay in progress. */
    private fun drag() {
        repeat(STEPS) { touch { moveBy(Offset(0f, -STEP_PX.toFloat())) } }
        composeRule.mainClock.advanceTimeByFrame()
    }

    /** Sends one part of a gesture to the list. */
    private fun touch(block: TouchInjectionScope.() -> Unit) {
        composeRule.onNodeWithTag(CHAT_LIST_HEAD_REORDER_LIST_TAG).performTouchInput(block)
        composeRule.runOnIdle { }
    }

    /** Where a row that never changes place is laid out, free of placement animation. */
    private fun anchorOffset(): Int =
        composeRule.runOnIdle {
            listState.layoutInfo.visibleItemsInfo
                .first { it.key == ANCHOR_ID }
                .offset
        }

    /** Pixels between the top of the list and the top of the screen. */
    private fun scrollPosition(): Int =
        composeRule.runOnIdle {
            listState.firstVisibleItemIndex * ROW_HEIGHT + listState.firstVisibleItemScrollOffset
        }

    /** Shows the list scrolled well below its first row, with the clock held. Rows can be swiped if [swipes] is set. */
    private fun mountList(swipes: Boolean = false) {
        composeRule.setContent {
            listState = rememberLazyListState(initialFirstVisibleItemIndex = FIRST_VISIBLE)
            ChatListHeadReorderMotionHarness(
                itemIds = itemIds,
                listState = listState,
                rowHeight = ROW_HEIGHT.dp,
                onRowsComposed = { _, enabled -> rowInputOpen = enabled },
                // Always clickable, like the production row: only the list container guards the tap.
                rowContent = { id, modifier, enabled ->
                    Box(modifier) {
                        SwipeRow(id, enabled = enabled && swipes) {
                            Box(Modifier.fillMaxWidth().height(ROW_HEIGHT.dp).clickable { openedIds += id })
                        }
                    }
                },
            )
        }
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
    }

    /** The production swipe around a row, which closes together with the row input. */
    @Composable
    private fun SwipeRow(
        id: String,
        enabled: Boolean,
        row: @Composable () -> Unit,
    ) {
        ChatSwipeActions(
            owner = id,
            settings = SwipePreferenceState(chatRight = SwipeAction.PinUnpin),
            enabled = enabled,
            leftAllowed = false,
            rightAllowed = true,
            hasUnread = false,
            isMuted = false,
            isPinned = false,
            gestureScope = { swipeScope },
            onCommit = { swipeActions += it },
            content = row,
        )
    }

    /** The same rows with two of them exchanged. */
    private fun List<String>.swapped(
        first: Int,
        second: Int,
    ): List<String> =
        toMutableList().also {
            it[first] = this[second]
            it[second] = this[first]
        }

    private companion object {
        const val ROW_COUNT = 60
        const val ROW_HEIGHT = 48
        const val FIRST_VISIBLE = 20
        const val ANCHOR_ID = "row-30"
        const val STEPS = 3
        const val STEP_PX = 30
        const val SETTLE_MILLIS = 1_000L
        const val DRAW_MILLIS = 48L
        const val SWIPE_PX = 110f
        const val SWIPE_CUE = "chat.swipe.cue"
    }
}
