package dev.ipf.whitenoise.android.ui.navigation

import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalWindowFolds
import dev.ipf.whitenoise.android.ui.common.LocalWindowLayout
import dev.ipf.whitenoise.android.ui.common.WindowFold
import dev.ipf.whitenoise.android.ui.common.WindowFolds
import dev.ipf.whitenoise.android.ui.common.WindowLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.sign

/** Dragging the divider between the chat list and the chat, through the production frame (#6449). Density is 1. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w960dp-h432dp-mdpi")
class ChatPaneDividerTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val stops = ChatPaneStops()
    private val conversationOpen = mutableStateOf(true)
    private val folds = mutableStateOf(WindowFolds.None)
    private val window = mutableStateOf(LANDSCAPE)
    private val listCompositions = mutableListOf<Any>()
    private val conversationCompositions = mutableListOf<Any>()
    private val backs = mutableListOf<String>()
    private val rowTouches = mutableListOf<String>()
    private lateinit var view: View

    /** Each pane follows the finger pixel by pixel while it is held, before anything is chosen. */
    @Test fun thePanesFollowTheFinger() {
        mount()
        dragHandle(release = false, -100f)
        val before = conversationLeft()
        moveHandle(-60f)
        assertEquals(before - 60f, conversationLeft(), TOLERANCE)
        moveHandle(130f)
        assertEquals(before + 70f, conversationLeft(), TOLERANCE)
        assertEquals("nothing is chosen while the finger is down", ChatPaneStop.Both, stops.chosen)
        assertTrue(stops.dragging)
    }

    /** Letting go settles on the nearest of the three stops, in both directions and back. */
    @Test fun lettingGoSettlesOnTheNearestStop() {
        mount()
        dragHandle(release = true, 350f)
        assertAtRest(ChatPaneStop.ListOnly)
        dragHandle(release = true, -420f)
        assertAtRest(ChatPaneStop.Both)
        dragHandle(release = true, -300f)
        assertAtRest(ChatPaneStop.ConversationOnly)
        dragHandle(release = true, 460f)
        assertAtRest(ChatPaneStop.Both)
        dragHandle(release = true, 60f)
        assertAtRest(ChatPaneStop.Both)
    }

    /** A flick that starts and ends within one frame, too short to leave its stop, still brings the divider back. */
    @Test fun aDragWithinOneFrameSettles() {
        mount()
        val rest = conversationLeft()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).performTouchInput {
            down(center)
            moveBy(Offset(viewConfiguration.touchSlop + SHORT_DRAG, 0f))
            up()
        }
        composeRule.mainClock.autoAdvance = true
        assertAtRest(ChatPaneStop.Both)
        assertEquals(rest, conversationLeft(), TOLERANCE)
    }

    /** Right to left the list is on the right, so dragging right uncovers the chat and dragging left the list. */
    @Test fun rightToLeftMirrorsTheDrag() {
        mount(LayoutDirection.Rtl)
        dragHandle(release = true, 350f)
        assertAtRest(ChatPaneStop.ConversationOnly)
        dragHandle(release = true, -460f)
        assertAtRest(ChatPaneStop.Both)
        dragHandle(release = true, -350f)
        assertAtRest(ChatPaneStop.ListOnly)
        val handle = composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).getUnclippedBoundsInRoot()
        assertEquals("the handle waits at the left edge", 0f, handle.left.value, TOLERANCE)
    }

    /** At both edges the handle keeps its full touch area on screen and out of reach of the system Back gesture. */
    @Test fun theHandleIsReachableAtBothEdges() {
        mount()
        listOf(ChatPaneStop.ListOnly to 912f, ChatPaneStop.ConversationOnly to 0f).forEach { (stop, left) ->
            composeRule.runOnIdle { stops.chosen = stop }
            val handle = composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG)
            handle.assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            val bounds = handle.getUnclippedBoundsInRoot()
            assertEquals("handle at $stop", left, bounds.left.value, TOLERANCE)
            composeRule.runOnIdle {
                val excluded = view.systemGestureExclusionRects.single()
                assertEquals("excluded at $stop", bounds.left.value, excluded.left.toFloat(), TOLERANCE)
                assertEquals("excluded at $stop", bounds.right.value, excluded.right.toFloat(), TOLERANCE)
            }
        }
    }

    /** Above and below the handle a swipe on the divider's column still belongs to the pane under it. */
    @Test fun theHandleLeavesTheRestOfTheEdgeToThePanes() {
        mount()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.ConversationOnly }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ROWS_TAG).performTouchInput {
            down(Offset(20f, 40f))
            repeat(10) { moveBy(Offset(40f, 0f)) }
            up()
        }
        assertAtRest(ChatPaneStop.ConversationOnly)
    }

    /** The handle takes only drags. A tap or long press on it belongs to the row or button of the pane under it. */
    @Test fun tapsOnTheHandleReachThePaneUnderIt() {
        mount()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.ConversationOnly }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).performTouchInput { click() }
        composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals(listOf("tap", "hold"), rowTouches)
        assertAtRest(ChatPaneStop.ConversationOnly)
    }

    /** A drag on the handle is not also a swipe on the row under it, so it cannot start a reply. */
    @Test fun aDragOnTheHandleDoesNotSwipeThePaneUnderIt() {
        mount()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.ConversationOnly }
        composeRule.waitForIdle()
        dragHandle(release = true, 460f)
        assertAtRest(ChatPaneStop.Both)
        assertEquals(emptyList<String>(), rowTouches)
    }

    /** TalkBack gets one action for each other stop, named by what it leaves on screen, and each one works. */
    @Test fun accessibilityActionsNameTheResult() {
        mount()
        assertEquals(listOf(SHOW_LIST, SHOW_CHAT), actionLabels())
        performAction(SHOW_LIST)
        assertAtRest(ChatPaneStop.ListOnly)
        assertEquals(listOf(SHOW_BOTH, SHOW_CHAT), actionLabels())
        performAction(SHOW_CHAT)
        assertAtRest(ChatPaneStop.ConversationOnly)
        performAction(SHOW_BOTH)
        assertAtRest(ChatPaneStop.Both)
        composeRule.runOnIdle { conversationOpen.value = false }
        assertEquals("no chat to fill the window with", listOf(SHOW_LIST), actionLabels())
    }

    /** Neither pane is rebuilt by moving through every stop: typed text and the scroll position are still there. */
    @Test fun movingTheDividerKeepsBothPanes() {
        mount()
        composeRule.onNodeWithTag(FIELD_TAG).performTextInput(DRAFT)
        composeRule.onNodeWithTag(ROWS_TAG).performScrollToIndex(SCROLLED_ROW)
        val scrolled = composeRule.onNodeWithTag("row-$SCROLLED_ROW").getUnclippedBoundsInRoot().top
        ChatPaneStop.entries.forEach { stop ->
            composeRule.runOnIdle { stops.chosen = stop }
            assertAtRest(stop)
        }
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.Both }
        composeRule.onNodeWithTag(FIELD_TAG).assertTextContains(DRAFT)
        assertEquals(scrolled, composeRule.onNodeWithTag("row-$SCROLLED_ROW").getUnclippedBoundsInRoot().top)
        assertEquals("one list composition", 1, listCompositions.distinct().size)
        assertEquals("one conversation composition", 1, conversationCompositions.distinct().size)
    }

    /** A drag moves and resizes the panes in layout alone. Neither pane's content recomposes on any frame of it. */
    @Test fun draggingDoesNotRecomposeThePanes() {
        mount()
        val list = listCompositions.size
        val conversation = conversationCompositions.size
        dragHandle(release = false, -40f)
        repeat(DRAG_FRAMES) { moveHandle(-8f) }
        repeat(DRAG_FRAMES) { moveHandle(20f) }
        assertEquals("list recompositions", list, listCompositions.size)
        assertEquals("conversation recompositions", conversation, conversationCompositions.size)
    }

    /** Turning the window upright shows the one pane it always did, and turning it back returns to the last stop. */
    @Test fun turningTheWindowKeepsTheStop() {
        mount()
        dragHandle(release = true, 350f)
        assertAtRest(ChatPaneStop.ListOnly)
        window.value = PORTRAIT
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(CONVERSATION_TAG).assertIsDisplayed()
        window.value = LANDSCAPE
        assertAtRest(ChatPaneStop.ListOnly)
        assertEquals("the chat survives both turns", 1, conversationCompositions.distinct().size)
    }

    /** A half-open fold puts a pane on either side of the hinge again, with no handle, and gives the stop back. */
    @Test fun aHalfOpenFoldTakesTheHandleAway() {
        mount()
        dragHandle(release = true, 350f)
        folds.value = WindowFolds(upright = listOf(WindowFold(500.dp, 500.dp, separating = true)))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).assertIsDisplayed()
        assertEquals(501f, conversationLeft(), TOLERANCE)
        folds.value = WindowFolds.None
        assertAtRest(ChatPaneStop.ListOnly)
    }

    /** Folding half open under a held finger lets go of the divider, so the next drag starts clean. */
    @Test fun foldingDuringADragReleasesTheDivider() {
        mount()
        dragHandle(release = false, 200f)
        folds.value = WindowFolds(upright = listOf(WindowFold(500.dp, 500.dp, separating = true)))
        composeRule.waitForIdle()
        assertEquals(false, stops.dragging)
        assertEquals(501f, conversationLeft(), TOLERANCE)
    }

    /**
     * The first frame of a half-open fold already has a pane on either side of the hinge, from a full-width list and
     * from a held divider, so nothing slides across it.
     */
    @Test fun theFirstFoldedFrameKeepsBothPanesOffTheHinge() {
        mount()
        listOf(true, false).forEach { release ->
            dragHandle(release = true, 350f)
            dragHandle(release, -100f)
            composeRule.mainClock.autoAdvance = false
            folds.value = WindowFolds(upright = listOf(WindowFold(500.dp, 500.dp, separating = true)))
            Snapshot.sendApplyNotifications()
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals("released: $release", 501f, conversationLeft(), TOLERANCE)
            val list = composeRule.onNodeWithTag(TWO_PANE_LIST_TAG).getUnclippedBoundsInRoot()
            assertEquals("released: $release", 500f, list.right.value, TOLERANCE)
            composeRule.mainClock.autoAdvance = true
            folds.value = WindowFolds.None
            assertAtRest(ChatPaneStop.ListOnly)
        }
    }

    /** Only a pane on screen receives Back, so a hidden screen cannot swallow it. */
    @Test fun aHiddenPaneDoesNotReceiveBack() {
        mount()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.ListOnly }
        pressBack()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.ConversationOnly }
        pressBack()
        assertEquals(listOf("list", "conversation"), backs)
    }

    /** Hiding the pane that is typed into takes its focus, which also closes the keyboard. */
    @Test fun hidingTheTypedPaneClearsItsFocus() {
        mount()
        composeRule.onNodeWithTag(FIELD_TAG).requestFocus().assertIsFocused()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.ConversationOnly }
        composeRule.onNodeWithTag(FIELD_TAG).assertIsFocused()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.ListOnly }
        composeRule.waitForIdle()
        composeRule.runOnIdle { stops.chosen = ChatPaneStop.Both }
        composeRule.onNodeWithTag(FIELD_TAG).assertIsNotFocused()
    }

    /** Mounts the frame the way the shell does, with a list, and a chat that has a field and scrolling rows. */
    private fun mount(direction: LayoutDirection = LayoutDirection.Ltr) {
        composeRule.setContent {
            view = LocalView.current
            CompositionLocalProvider(
                LocalWindowLayout provides WindowLayout.fromSize(window.value),
                LocalWindowFolds provides folds.value,
                LocalLayoutDirection provides direction,
            ) {
                val panes by stops.currentPanes(conversationOpen.value)
                Box(Modifier.size(window.value)) {
                    TwoPaneChatFrame(panes.room, { ListContent() }, panes, stops) { ConversationContent() }
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** The list pane's content, which records each of its compositions and would take Back. */
    @Suppress("FunctionNaming")
    @Composable
    private fun ListContent() {
        val identity = remember { Any() }
        SideEffect { listCompositions += identity }
        BackHandler { backs += "list" }
        Text("list", Modifier.fillMaxSize())
    }

    /** The conversation's content, which records each of its compositions and would take Back. */
    @Suppress("FunctionNaming")
    @Composable
    private fun ConversationContent() {
        val identity = remember { Any() }
        var text by remember { mutableStateOf("") }
        SideEffect { conversationCompositions += identity }
        BackHandler { backs += "conversation" }
        Column(Modifier.fillMaxSize().testTag(CONVERSATION_TAG)) {
            BasicTextField(text, { text = it }, Modifier.testTag(FIELD_TAG))
            LazyColumn(Modifier.testTag(ROWS_TAG), rememberLazyListState()) {
                items(List(ROW_COUNT) { it }) { Text("row $it", rowTouch().size(300.dp, 60.dp).testTag("row-$it")) }
            }
        }
    }

    /** Records taps, holds and sideways swipes on a row, the touches a message takes. */
    @Composable
    private fun rowTouch(): Modifier =
        Modifier
            .draggable(rememberDraggableState { rowTouches += "swipe" }, Orientation.Horizontal)
            .combinedClickable(onLongClick = { rowTouches += "hold" }) { rowTouches += "tap" }

    /** Takes the handle and moves it by [distance] pixels past the touch slop, then lets go when [release] is set. */
    private fun dragHandle(
        release: Boolean,
        distance: Float,
    ) {
        composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).performTouchInput {
            down(center)
            moveBy(Offset(sign(distance) * viewConfiguration.touchSlop, 0f))
            moveBy(Offset(distance, 0f))
            if (release) up()
        }
        composeRule.waitForIdle()
    }

    /** Moves the finger that already holds the handle by [distance] pixels and draws the frame. */
    private fun moveHandle(distance: Float) {
        composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).performTouchInput { moveBy(Offset(distance, 0f)) }
        composeRule.waitForIdle()
    }

    /** Asserts [stop] is chosen and that exactly its panes are on screen, each filling its place. */
    private fun assertAtRest(stop: ChatPaneStop) {
        composeRule.waitForIdle()
        assertEquals(stop, stops.chosen)
        val list = composeRule.onNodeWithTag(TWO_PANE_LIST_TAG)
        val conversation = composeRule.onNodeWithTag(CONVERSATION_TAG)
        val full = LANDSCAPE.width.value
        if (stop == ChatPaneStop.ConversationOnly) list.assertIsNotDisplayed() else list.assertIsDisplayed()
        if (stop == ChatPaneStop.ListOnly) conversation.assertIsNotDisplayed() else conversation.assertIsDisplayed()
        val pane =
            when (stop) {
                ChatPaneStop.ListOnly -> list to full
                ChatPaneStop.Both -> list to ShortWindowListMaxWidth.value
                ChatPaneStop.ConversationOnly -> conversation to full
            }
        val bounds = pane.first.getUnclippedBoundsInRoot()
        assertEquals("pane width at $stop", pane.second, (bounds.right - bounds.left).value, TOLERANCE)
    }

    /** Where the conversation pane starts, in pixels from the left of the frame. */
    private fun conversationLeft(): Float {
        val bounds = composeRule.onNodeWithTag(CONVERSATION_TAG).getUnclippedBoundsInRoot()
        return bounds.left.value
    }

    /** The labels TalkBack offers on the handle, in order. */
    private fun actionLabels(): List<String> = customActions().map { it.label }

    /** Runs the handle's accessibility action called [label]. */
    private fun performAction(label: String) {
        val action = customActions().single { it.label == label }
        composeRule.runOnIdle { assertTrue(action.action()) }
    }

    /** The handle's custom accessibility actions. */
    private fun customActions(): List<CustomAccessibilityAction> {
        val handle = composeRule.onNodeWithTag(CHAT_PANE_HANDLE_TAG).fetchSemanticsNode()
        return handle.config[SemanticsActions.CustomActions]
    }

    /** Sends one system Back through the window. */
    private fun pressBack() {
        composeRule.waitForIdle()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }

    private companion object {
        val LANDSCAPE = DpSize(960.dp, 432.dp)
        val PORTRAIT = DpSize(432.dp, 432.dp)
        const val TOLERANCE = 1f
        const val CONVERSATION_TAG = "divider_conversation"
        const val FIELD_TAG = "divider_field"
        const val ROWS_TAG = "divider_rows"
        const val ROW_COUNT = 40
        const val SCROLLED_ROW = 12
        const val DRAG_FRAMES = 10

        /** Pixels past the slop that leave the divider nearest to the stop it came from. */
        const val SHORT_DRAG = 30f
        const val DRAFT = "kept while hidden"
        const val SHOW_LIST = "Show only the chat list"
        const val SHOW_BOTH = "Show the chat list and the chat"
        const val SHOW_CHAT = "Show only the chat"
    }
}
