package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies row-indexed [conversationScrollAnchor] matches list-ID anchors without eager ID copies. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationScrollAnchorLookupTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Capturing from [TimelineMessage] rows skips trailing chrome and preserves distinct presentation/message IDs. */
    @Test
    fun timelineRowAnchorMatchesListOverloadAcrossTrailingRows() {
        val listState = LazyListState()
        val rows = (0 until 30).map(::timelineRow)
        val trailingRowCount = 2
        composeRule.setContent {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.fillMaxWidth().height(100.dp),
            ) {
                items(trailingRowCount) { Box(modifier = Modifier.fillMaxWidth().height(24.dp)) }
                items(rows.size) { Box(modifier = Modifier.fillMaxWidth().height(40.dp)) }
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { listState.requestScrollToItem(index = 1, scrollOffset = 8) }
        composeRule.waitForIdle()

        val rowAnchor =
            conversationScrollAnchor(
                listState = listState,
                renderedTimeline = rows,
                trailingRowCount = trailingRowCount,
            )
        val listAnchor =
            conversationScrollAnchor(
                listState = listState,
                renderedItemIds = rows.map { it.presentationId },
                renderedMessageIds = rows.map { it.record.messageIdHex },
                trailingRowCount = trailingRowCount,
            )

        assertEquals(listAnchor, rowAnchor)
        assertEquals(trailingRowCount, rowAnchor.listIndex)
        assertEquals("item-29", rowAnchor.itemId)
        assertEquals("message-29", rowAnchor.messageId)
    }

    /** Builds one synthetic sent row with distinct presentation and message IDs. */
    private fun timelineRow(index: Int): TimelineMessage =
        TimelineMessage(
            id = "item-$index",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = "message-$index",
                    direction = "sent",
                    groupIdHex = "group-1",
                    sender = "author-1",
                    plaintext = "Body $index",
                    contentTokens = MarkdownDocumentFfi(emptyList(), false, byteArrayOf()),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = null,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = index.toULong(),
                    receivedAt = index.toULong(),
                    sticker = null,
                ),
            status = MessageStatus.Sent,
        )

    /** When no transcript row is visible, row-indexed anchor capture falls back cleanly to raw list geometry. */
    @Test
    fun emptyTimelineAnchorFallsBackToListGeometry() {
        val listState = LazyListState()
        composeRule.setContent {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.fillMaxWidth().height(100.dp),
            ) {
                items(2) {
                    Box(modifier = Modifier.fillMaxWidth().height(40.dp))
                }
            }
        }
        composeRule.waitForIdle()

        val anchor =
            conversationScrollAnchor(
                listState = listState,
                renderedTimeline = emptyList(),
                trailingRowCount = 2,
            )
        assertEquals(0, anchor.listIndex)
        assertEquals(0, anchor.pixelOffset)
        assertNull(anchor.itemId)
        assertNull(anchor.messageId)
    }
}
