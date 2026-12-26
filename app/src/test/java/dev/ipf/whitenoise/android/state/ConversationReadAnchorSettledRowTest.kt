package dev.ipf.whitenoise.android.state

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineViewport
import dev.ipf.whitenoise.android.ui.conversation.ConversationUnreadTracking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The read anchor follows the row the transcript settles on, not one it showed for a single frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
internal class ConversationReadAnchorSettledRowTest : ConversationVisibleReadTestSupport() {
    @get:Rule val rule = createComposeRule()
    private var rows by mutableStateOf<List<TimelineMessage>>(emptyList())
    private val readAnchor = mutableStateOf<String?>(null)
    private val readable = mutableStateOf(true)
    private lateinit var list: LazyListState

    /** The list first keeps the previous row in place, so the new one lies below the edge until the list follows. */
    @Test
    fun newestMessageCountsAsReadOnceAnOverflowingChatFollowsIt() = arrival(earlier = 30, follow = true)

    @Test
    fun newestMessageCountsAsReadWhenTheChatFits() = arrival(earlier = 2, follow = true)

    /** Nobody has seen a message the list has not brought into view. */
    @Test
    fun newestMessageBelowTheEdgeStaysUnread() = arrival(earlier = 30, follow = false)

    /** A full window drops its oldest row as the new one arrives, so the number of rows gives no hint of the change. */
    @Test
    fun newestMessageBelowASlidingWindowStaysUnread() = arrival(earlier = 30, follow = false, dropsOldest = true)

    /** Rows a hidden first landing rests on stay unread, also once its older window has replaced them. */
    @Test
    fun rowsHiddenBehindAPendingLandingStayUnread() = hiddenLanding(replacedByOlderWindow = true)

    /** When the hidden landing ends where it started, the rows it uncovers count from then on. */
    @Test
    fun rowsUncoveredWhenTheLandingEndsCountAsRead() = hiddenLanding(replacedByOlderWindow = false)

    /** Rests on unread rows while not readable, then uncovers either an older window or those same rows. */
    private fun hiddenLanding(replacedByOlderWindow: Boolean) {
        val row = reminderRow()
        val fixture = fixture(row) { row }
        try {
            val controller = controller(fixture.appState, row)
            val ids = (1..60).map { it.toString(16).padStart(64, '0') }
            val messages = ids.mapIndexed { i, id -> localTimelineMessage(timelineAppMessage(id, (i + 1).toULong())) }
            val readBefore = ids[39]
            controller.lastReadMessageId = readBefore
            readAnchor.value = readBefore
            readable.value = false
            rows = messages.drop(30)
            controller.timeline = rows
            show(controller, follow = true)
            assertEquals("the hidden rows are not read", readBefore, readAnchor.value)
            rule.runOnIdle {
                if (replacedByOlderWindow) {
                    rows = messages.take(30)
                    controller.timeline = rows
                    controller.hasMoreAfter = true
                }
            }
            rule.waitForIdle()
            rule.runOnIdle { readable.value = true }
            rule.waitForIdle()
            assertEquals(if (replacedByOlderWindow) readBefore else ids.last(), readAnchor.value)
        } finally {
            closeFixture(fixture)
        }
    }

    /** Publishes one message after [earlier] read ones; it counts as read only if the list [follow]s it. */
    private fun arrival(
        earlier: Int,
        follow: Boolean,
        dropsOldest: Boolean = false,
    ) {
        val row = reminderRow()
        val fixture = fixture(row) { row }
        try {
            val controller = controller(fixture.appState, row)
            val ids = (1..earlier + 1).map { it.toString(16).padStart(64, '0') }
            val messages = ids.mapIndexed { i, id -> localTimelineMessage(timelineAppMessage(id, (i + 1).toULong())) }
            val readBefore = ids[earlier - 1]
            controller.lastReadMessageId = readBefore
            readAnchor.value = readBefore
            rows = messages.dropLast(1)
            controller.timeline = rows
            show(controller, follow)
            assertEquals(readBefore, readAnchor.value)
            rule.runOnIdle {
                rows = if (dropsOldest) messages.drop(1) else messages
                controller.timeline = rows
            }
            rule.waitForIdle()
            assertEquals("the new row is in view", follow, list.firstVisibleItemIndex == 0)
            assertEquals(if (follow) ids.last() else readBefore, readAnchor.value)
        } finally {
            closeFixture(fixture)
        }
    }

    /** Shows [rows] newest at the bottom in a 480 dp transcript of 60 dp rows. */
    private fun show(
        controller: ConversationController,
        follow: Boolean,
    ) {
        rule.setContent {
            val rendered = rows
            list = rememberLazyListState()
            ConversationUnreadTracking(
                controller = controller,
                renderedTimeline = rendered,
                timelineViewport = remember(list) { ConversationTimelineViewport(list) },
                trailingRowCount = 0,
                initialTimelineAnchored = true,
                readable = { readable.value },
                projectionUnread = null,
                readAnchor = readAnchor,
                badge = remember { mutableStateOf(ConversationUnreadBadge()) },
            )
            LazyColumn(Modifier.fillMaxWidth().height(480.dp), state = list, reverseLayout = true) {
                items(rendered.asReversed(), key = { it.id }) { Box(Modifier.fillMaxWidth().height(60.dp)) }
            }
            LaunchedEffect(rendered.last().id) { if (follow) list.scrollToItem(0) }
        }
        rule.waitForIdle()
    }
}
