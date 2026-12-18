package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ConversationUnreadBadge
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.reconcile
import dev.ipf.whitenoise.android.ui.conversation.ConversationJumpToNewestButton
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual coverage of the unread count on the Jump to newest button. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ConversationUnreadJumpScreenshotTest : ShotsComposeV2Test() {
    /** Pins the projection-backed badge rendered when paging has evicted the durable read watermark. */
    @Test fun offWindowReadAnchorRendersProjectedUnreadBadge() {
        val projectedUnreadCount = 93
        val badge =
            ConversationUnreadBadge().reconcile(
                timeline = listOf(receivedMessage("historical-1"), receivedMessage("historical-2")),
                readAnchorMessageId = "newest-read-message",
                projectionUnread = projectedUnreadCount,
                windowReachesTail = false,
            )
        assertEquals(ConversationUnreadBadge.Source.PROJECTION, badge.source)
        val unreadIncomingCount = badge.count
        assertEquals(projectedUnreadCount, unreadIncomingCount)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                Surface(modifier = Modifier.size(96.dp).testTag(OFF_WINDOW_ROOT_TAG)) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ConversationJumpToNewestButton(
                            unreadIncomingCount = unreadIncomingCount,
                            onClick = {},
                        )
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag(OFF_WINDOW_ROOT_TAG)
            .captureRoboImage("src/test/snapshots/conversation_unread_jump_off_window_projection_dark.png")
    }

    /** Pins the `999+` cap (#2970) in dark theme: the badge widens past its two-digit circle without clipping. */
    @Test fun thousandUnreadRendersCappedBadge() {
        renderBadgeOnly(unreadIncomingCount = 1000, darkTheme = false, fontScale = 1f)
        composeRule.onNodeWithText("999+", useUnmergedTree = true).assertExists()
    }

    /** Pins the exact `999` boundary in light theme at 200% text, the widest label the badge must fit. */
    @Test fun nineHundredNinetyNineUnreadRendersExactBadgeLightLargeText() {
        renderBadgeOnly(unreadIncomingCount = 999, darkTheme = false, fontScale = 2f)
        composeRule
            .onNodeWithTag(OFF_WINDOW_ROOT_TAG)
            .captureRoboImage("src/test/snapshots/conversation_unread_jump_999_light_200.png")
    }

    /** Mounts only the jump button inside the off-window frame with the given count and theme. */
    private fun renderBadgeOnly(
        unreadIncomingCount: Int,
        darkTheme: Boolean,
        fontScale: Float,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, fontScale = fontScale) {
                Surface(modifier = Modifier.size(96.dp).testTag(OFF_WINDOW_ROOT_TAG)) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ConversationJumpToNewestButton(unreadIncomingCount = unreadIncomingCount, onClick = {})
                    }
                }
            }
        }
    }

    private fun receivedMessage(id: String): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record = StateRecords.messageRecord(messageIdHex = id, sender = "peer", plaintext = "Historical message"),
            status = MessageStatus.Received,
        )

    private companion object {
        const val OFF_WINDOW_ROOT_TAG = "conversation-unread-jump-off-window-root"
    }
}
