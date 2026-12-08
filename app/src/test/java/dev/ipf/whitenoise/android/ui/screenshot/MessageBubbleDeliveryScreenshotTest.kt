package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.DurablePendingEditIntent
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.OptimisticEdit
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleFrame
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageInlineFooter
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleTimestampColor
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Pixel baselines for the delivery footer of a message bubble: a durably admitted revision and recent elapsed times. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class MessageBubbleDeliveryScreenshotTest : ShotsComposeTest() {
    @Test fun durablyAdmittedRevisionLight() {
        val edit =
            OptimisticEdit(
                "Revision retained for delivery",
                "Original message",
                MessageStatus.Pending,
                DurablePendingEditIntent("original-token", "edit-token"),
            )
        gallery(Arrangement.Top) { RevisionBubble(edit) }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/message_durable_revision_light.png")
    }

    /** Recent labels stay compact beside incoming and outgoing delivery chrome. */
    @Test fun recentElapsedTimeFootersLight() {
        gallery(Arrangement.spacedBy(12.dp)) {
            ElapsedBubble(text = "Just sent", time = "now", mine = true)
            ElapsedBubble(text = "Recent reply", time = "1m", mine = false)
            ElapsedBubble(text = "Approaching clock time", time = "59m", mine = true)
        }
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/message_bubble_recent_elapsed_times_light.png")
    }

    private fun gallery(
        arrangement: Arrangement.Vertical,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(
                        modifier = Modifier.width(360.dp).padding(16.dp).testTag(TAG),
                        verticalArrangement = arrangement,
                        content = content,
                    )
                }
            }
        }
    }

    @Composable
    private fun ColumnScope.RevisionBubble(edit: OptimisticEdit) {
        MessageBubbleFrame(
            presentation = messageBubblePresentation(deleted = false, mine = true),
            highlighted = false,
            mine = true,
            mentionedSelf = false,
            mentionedYouLabel = "Mentioned you",
            modifier = Modifier.align(Alignment.End),
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                Text(edit.text)
                MessageInlineFooter(
                    timeText = "12:36",
                    color = messageBubbleTimestampColor(mine = true, deleted = false),
                    showStatus = true,
                    status = edit.status,
                    editedLabel = "Edited",
                    onEditedClick = null,
                    modifier = Modifier.align(Alignment.End),
                )
            }
        }
    }

    @Composable
    private fun ElapsedBubble(
        text: String,
        time: String,
        mine: Boolean,
    ) {
        MessageBubbleFrame(
            presentation = messageBubblePresentation(deleted = false, mine = mine),
            highlighted = false,
            mine = mine,
            mentionedSelf = false,
            mentionedYouLabel = "Mentioned you",
        ) {
            Column {
                Text(text)
                MessageInlineFooter(
                    timeText = time,
                    color = messageBubbleTimestampColor(mine = mine, deleted = false),
                    showStatus = mine,
                    status = if (mine) MessageStatus.Sent else MessageStatus.Received,
                    editedLabel = null,
                    onEditedClick = null,
                    modifier = Modifier.align(Alignment.End),
                )
            }
        }
    }

    private companion object {
        const val TAG = "bubble-delivery"
    }
}
