package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Placement callbacks run every scroll frame, so geometry is read at gesture time instead of written per frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp-mdpi")
class ScrollGeometrySamplingTest {
    @get:Rule val rule = createComposeRule()

    private lateinit var swipe: MessageReplySwipeState
    private var rowRoot: Rect? = null
    private var bubbleRoot: Rect? = null
    private var shift by mutableIntStateOf(0)
    private var observedBoundsReads = 0

    private fun renderSwipeRow() {
        rule.setContent {
            swipe = rememberMessageReplySwipeState("m1")
            // A composition-time reader would restart on every placement if the bounds were snapshot state.
            swipe.rowBoundsInRoot
            observedBoundsReads++
            Box(
                Modifier
                    .offset { IntOffset(0, shift) }
                    .size(200.dp, 80.dp)
                    .swipeRow(swipe)
                    .onGloballyPositioned { rowRoot = it.boundsInRoot() },
            ) {
                Box(
                    Modifier
                        .offset { IntOffset(10, 0) }
                        .size(100.dp, 40.dp)
                        // Same order as MessageBubble: the placement is recorded outside the swipe offset.
                        .swipeBubble(swipe)
                        .offset { IntOffset(swipe.displayedDistance.toInt(), 0) }
                        .onGloballyPositioned { bubbleRoot = it.boundsInRoot() },
                )
            }
        }
    }

    /** Placement at rest records no bounds and never restarts a reader of them. */
    @Test
    fun placementAtRestWritesNoObservableState() {
        renderSwipeRow()
        rule.waitForIdle()
        val readsAfterFirstFrame = observedBoundsReads
        assertNotNull(swipe.rowCoordinates)
        assertNotNull(swipe.bubbleCoordinates)
        assertNull(swipe.rowBoundsInRoot)
        assertNull(swipe.bubbleBoundsInRoot)

        repeat(5) {
            shift += 7
            rule.waitForIdle()
        }

        assertEquals(readsAfterFirstFrame, observedBoundsReads)
        assertNull(swipe.rowBoundsInRoot)
    }

    /** The bounds a drag uses are the at-rest bounds from the moment it starts, and stay frozen while it runs. */
    @Test
    fun dragStartFreezesTheAtRestBounds() {
        renderSwipeRow()
        shift = 12
        rule.waitForIdle()
        val restRow = rowRoot
        val restBubble = bubbleRoot

        rule.runOnIdle { swipe.dragTo(30f) }
        rule.waitForIdle()
        assertEquals(restRow, swipe.rowBoundsInRoot)
        assertEquals(restBubble, swipe.bubbleBoundsInRoot)

        // The bubble has moved with the drag and the list scrolled; the sample must not chase either.
        shift = 90
        rule.runOnIdle { swipe.dragTo(60f) }
        rule.waitForIdle()
        assertNotEquals(restBubble, bubbleRoot)
        assertEquals(restRow, swipe.rowBoundsInRoot)
        assertEquals(restBubble, swipe.bubbleBoundsInRoot)
    }

    /** A drag that returns to zero and leaves rest again before layout still samples the at-rest bubble. */
    @Test
    fun reversalBeforeLayoutKeepsTheAtRestBubbleBounds() {
        renderSwipeRow()
        rule.waitForIdle()
        val restBubble = bubbleRoot

        rule.runOnIdle { swipe.dragTo(30f) }
        rule.waitForIdle()
        assertNotEquals(restBubble, bubbleRoot)
        rule.runOnIdle {
            swipe.dragTo(0f)
            swipe.dragTo(30f)
        }
        assertEquals(restBubble, swipe.bubbleBoundsInRoot)
    }

    /** A control's bounds are computed when it is tapped, matching its placement at that moment. */
    @Test
    fun measuredControlClickReadsCurrentBoundsAtTap() {
        var delivered: Rect? = null
        var window: Rect? = null
        var moved by mutableStateOf(0)
        rule.setContent {
            val (modifier, click) = rememberMeasuredControlClick { delivered = it }
            Box(
                Modifier
                    .offset { IntOffset(moved, moved) }
                    .size(60.dp)
                    .then(modifier)
                    .onGloballyPositioned { window = it.boundsInWindow() }
                    .testTag("control")
                    .clickable(onClick = click),
            )
        }
        moved = 25
        rule.waitForIdle()
        rule.onNodeWithTag("control").performClick()
        assertEquals(window, delivered)
        assertNotNull(delivered)
    }
}
