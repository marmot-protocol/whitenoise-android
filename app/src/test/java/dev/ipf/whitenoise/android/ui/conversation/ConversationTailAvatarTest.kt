package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleBottomAlignmentLine
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSenderAvatarSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Reproduces the frame where a new last bubble takes the old bubble's avatar below the composer. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ConversationTailAvatarTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var rows by mutableStateOf((1..8).map { "m$it" })
    private var followed by mutableStateOf("m1")
    private lateinit var list: LazyListState
    private lateinit var entrance: ConversationTailEntrance
    private var clicked: String? = null

    /** Check painted pixels and input ownership while a new message continues the same sender run. */
    @Test
    fun singleAvatarStaysPaintedAtTheTailBeforePinAndThroughoutTheEntrance() {
        setTimeline(continuesRun = true)
        val top = avatarTop()
        val color = avatarPixel(top)
        assertNotEquals(android.graphics.Color.WHITE, color)

        append()
        assertEquals("the row starts under the composer", 0f, entrance.shiftPx, 0f)
        assertEquals(top, avatarTop(), 1f)
        assertEquals(color, avatarPixel(top))
        pinTail()
        assertEquals(top, avatarTop(), 1f)
        assertTrue("the bubble is rising", entrance.shiftPx > 0f)
        assertEquals(color, avatarPixel(top))
        repeat(20) {
            composeRule.mainClock.advanceTimeByFrame()
            assertEquals("avatar on frame $it", top, avatarTop(), 1f)
        }
        assertEquals(0f, entrance.shiftPx, 0f)
        assertEquals(color, avatarPixel(top))
        composeRule.onNode(hasClickAction()).performClick()
        assertEquals("arrival", clicked)
    }

    /** A reacted first bubble hands off to a plain bubble, then to one with a taller reaction area. */
    @Test
    fun consecutiveArrivalsFollowBothMeasuredReactionEdges() {
        setTimeline(continuesRun = true, reactionHeights = mapOf("m1" to 14, "again" to 32))
        val top = avatarTop()
        val color = avatarPixel(top)
        append()
        assertEquals(top, avatarTop(), 1f)
        assertEquals(color, avatarPixel(top))
        pinTail()
        assertTravel(top, top + 14f)

        append("again")
        assertEquals(top + 14f, avatarTop(), 1f)
        pinTail()
        assertTravel(top + 14f, top + 14f - 32f)
        composeRule.onNode(hasClickAction()).performClick()
        assertEquals("again", clicked)
    }

    /** A second arrival inherits the current in-between edge while the old entrance still has travel left. */
    @Test
    fun interruptedReactionHandoffKeepsTheVisiblePosition() {
        setTimeline(continuesRun = true, reactionHeights = mapOf("m1" to 24))
        val start = avatarTop()
        val target = start + 24f
        append()
        pinTail()
        val distance = entrance.shiftPx
        composeRule.mainClock.advanceTimeBy(64)
        val middle = avatarTop()
        assertTrue(middle > start && middle < target)

        append("again")
        val held = avatarTop()
        val continued = target - 24f * entrance.shiftPx / distance
        assertTrue("no rewind", held >= middle - 1f)
        assertTrue("no jump to the destination", held <= continued + 1f && held < target)
        pinTail()
        assertTravel(held, target)
    }

    /** Compare every avatar position with the row's remaining travel, including takeover and release. */
    private fun assertTravel(
        from: Float,
        to: Float,
    ) {
        assertEquals("pin", from, avatarTop(), 1f)
        val distance = entrance.shiftPx
        assertTrue(distance > 0f)
        var intermediate = false
        repeat(20) { frame ->
            composeRule.mainClock.advanceTimeByFrame()
            val actual = avatarTop()
            val expected = to + (from - to) * entrance.shiftPx / distance
            assertEquals("avatar on frame $frame", expected, actual, 1f)
            if (actual > minOf(from, to) + 1f && actual < maxOf(from, to) - 1f) intermediate = true
        }
        assertTrue("avatar passed through intermediate positions", intermediate)
        assertEquals(0f, entrance.shiftPx, 0f)
        assertEquals("settled", to, avatarTop(), 1f)
    }

    /** A different sender has no existing tail avatar to hold in place. */
    @Test
    fun firstAvatarOfANewRunEntersWithItsOwnBubble() {
        setTimeline(continuesRun = false)
        append()
        pinTail()
        val start = avatarTop()
        val distance = entrance.shiftPx
        assertTrue(distance > 0f)
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(start - distance, avatarTop(), 1f)
    }

    /** An oversized arrival must release avatar compensation when the viewport switches anchors. */
    @Test
    fun tallArrivalDropsThePendingAvatarOffsetWhenReadingStartTakesOver() {
        setTimeline(continuesRun = true, reactionHeights = mapOf("m1" to 14))
        append()
        composeRule.runOnIdle {
            assertTrue(entrance.senderAvatarTranslationY("arrival") < 0f)
            assertEquals(0f, entrance.senderAvatarTranslationY("m1"), 0f)
            entrance.snap()
            assertEquals(0f, entrance.senderAvatarTranslationY("arrival"), 0f)
        }
    }

    /** Drive a reversed timeline with exactly one actionable avatar. */
    private fun setTimeline(
        continuesRun: Boolean,
        reactionHeights: Map<String, Int> = emptyMap(),
    ) {
        composeRule.setContent {
            list = rememberLazyListState()
            entrance =
                rememberConversationTailEntrance(
                    latestItemId = rows.first(),
                    lastFollowedLatestId = followed,
                    previousIsNewestButOne = rows.getOrNull(1) == followed,
                    followingTail = true,
                    initialTimelineAnchored = true,
                    motionEnabled = true,
                    tailReached = { list.firstVisibleItemIndex == 0 },
                )
            LazyColumn(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .background(Color.White)
                        .testTag("timeline"),
                state = list,
                reverseLayout = true,
                contentPadding = PaddingValues(bottom = 100.dp),
                verticalArrangement = CONVERSATION_TIMELINE_VERTICAL_ARRANGEMENT,
            ) {
                items(rows, key = { it }) { id ->
                    val newest = id == rows.first()
                    TimelineBubbleColumn(
                        modifier = Modifier.conversationTailEntranceMotion(entrance, id),
                        itemId = id,
                        avatarEntrance = if (newest) entrance else null,
                        continuesRun = continuesRun && id != "m1",
                    ) {
                        Row {
                            MessageSenderAvatarSlot(
                                showSenderAvatar = newest && (continuesRun || id == "arrival"),
                                title = "Dana Mills",
                                seed = "sender",
                                pictureUrl = null,
                                enabled = true,
                                alignToBubbleBottom = id in reactionHeights,
                                onClick = { clicked = id },
                                allowRemoteFetch = false,
                            )
                            val height = reactionHeights[id]
                            val alignment =
                                if (height == null) Modifier else Modifier.alignBy(MessageBubbleBottomAlignmentLine)
                            Column(alignment) {
                                Box(Modifier.fillMaxWidth().height(72.dp))
                                if (height != null) ReactionSpace(height)
                            }
                        }
                    }
                }
            }
        }
        composeRule.mainClock.autoAdvance = false
        composeRule.waitForIdle()
    }

    /** Publish the reaction host's alignment line at a deterministic protrusion below the bubble. */
    @Composable
    @Suppress("FunctionNaming")
    private fun ReactionSpace(height: Int) {
        Box(
            Modifier.fillMaxWidth().height(height.dp).layout { measurable, constraints ->
                val host = measurable.measure(constraints)
                layout(host.width, host.height, alignmentLines = mapOf(MessageBubbleBottomAlignmentLine to 0)) {
                    host.placeRelative(0, 0)
                }
            },
        )
    }

    /** Observe the first layout after arrival, before pinning the newest row. */
    private fun append(id: String = "arrival") {
        composeRule.runOnUiThread {
            rows = listOf(id) + rows
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    /** Apply the follow request in a separate frame to expose transient avatar loss. */
    private fun pinTail() {
        composeRule.runOnIdle {
            followed = rows.first()
            list.requestScrollToItem(0, 0)
        }
        composeRule.mainClock.advanceTimeByFrame()
    }

    // Exactly one clickable avatar. Read its painted location independently of its row's bounds.

    /** Measure the only clickable avatar independently of its row bounds. */
    private fun avatarTop() =
        composeRule
            .onNode(hasClickAction())
            .fetchSemanticsNode()
            .positionInRoot.y

    /** Sample the avatar interior to detect a transparent frame at the expected location. */
    private fun avatarPixel(top: Float): Int {
        val node = composeRule.onNodeWithTag("timeline")
        val y = (top - node.fetchSemanticsNode().positionInRoot.y).toInt() + 15
        return node.captureToImage().asAndroidBitmap().getPixel(5, y)
    }
}
