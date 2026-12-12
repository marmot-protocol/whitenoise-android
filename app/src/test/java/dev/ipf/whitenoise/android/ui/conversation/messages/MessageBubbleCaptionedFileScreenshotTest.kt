package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.media.fileAttachmentCardTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * A captioned file as MarmotKit 0.10 projects it: attachments as outcomes, no imeta tags. The caption
 * must render on both sides, and the time and delivery state sit on the caption, not in the file card.
 */
@Config(qualifiers = "en-rUS-w360dp-h480dp-mdpi")
class MessageBubbleCaptionedFileScreenshotTest : MessageBubbleV1ClockedScreenshotTest() {
    /** Both directions keep their caption, and the caption carries the footer below the card. */
    @Test fun captionedFileProjectedWithoutEngineTagsKeepsItsCaptionAndFooterOnIt() {
        val sent =
            fileTimelineMessage(
                index = 300,
                fileName = SENT_FILE,
                mine = true,
                caption = SENT_CAPTION,
                engineEchoesTags = false,
            )
        val received =
            fileTimelineMessage(
                index = 360,
                fileName = RECEIVED_FILE,
                caption = RECEIVED_CAPTION,
                engineEchoesTags = false,
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                Column(
                    Modifier
                        .width(360.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Bubble(sent)
                    Bubble(received, showSenderAvatar = true)
                }
            }
        }
        composeRule.waitForIdle()
        awaitSentFileTerminalTransferState()

        val sentCard = fileAttachmentCardTestTag(sent.record.messageIdHex, 0)
        val receivedCard = fileAttachmentCardTestTag(received.record.messageIdHex, 0)
        // Compose idleness does not await the outgoing file's IO cache probe. Capture its settled
        // failure state, not the transient "Preparing download" frame from that probe.
        val sentRetry =
            hasContentDescription(context.getString(R.string.media_tap_to_retry)) and
                hasAnyAncestor(hasTestTag(sentCard))
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodes(sentRetry, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        composeRule.onNodeWithText(SENT_CAPTION, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(RECEIVED_CAPTION, useUnmergedTree = true).assertIsDisplayed()
        composeRule.assertNodeBelowCard(sentCard, text = SENT_CAPTION)
        composeRule.assertNodeBelowCard(sentCard, text = SENT_TIME)
        composeRule.assertDescriptionBelowCard(sentCard, description = "Sent")
        composeRule.assertNodeBelowCard(receivedCard, text = RECEIVED_CAPTION)
        composeRule.assertNodeBelowCard(receivedCard, text = RECEIVED_TIME)
        assertCardNamesOnlyTheFile(sentCard, SENT_FILE)
        assertCardNamesOnlyTheFile(receivedCard, RECEIVED_FILE)
        // The received card stays hidden until its cache refresh answers, which Compose idleness does not await.
        composeRule.awaitFileCardsVisible(expectedCards = 2)
        composeRule.onRoot().captureRoboImage(SNAPSHOT_PATH)
    }

    /**
     * Waits for the uncached own file to settle on its retryable state before anything is captured.
     *
     * An own file with no cached bytes starts its automatic materialization on a background
     * dispatcher, so [androidx.compose.ui.test.ComposeTestRule.waitForIdle] returns while the card
     * still shows the Resolving spinner. The baseline holds the terminal frame, and capturing before
     * it is reached is a race, not a rendering change.
     */
    private fun awaitSentFileTerminalTransferState() {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule
                .onAllNodesWithContentDescription("Tap to retry", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    private fun assertCardNamesOnlyTheFile(
        cardTag: String,
        fileName: String,
    ) {
        val mergedText =
            composeRule
                .onNodeWithTag(cardTag)
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.Text)
                .orEmpty()
                .map { it.text }
        assertEquals(1, mergedText.count { it == fileName })
        assertTrue("no time inside $cardTag: $mergedText", mergedText.none { it.endsWith("AM") || it.endsWith("PM") })
    }
}

private const val SENT_FILE = "story.pdf"
private const val SENT_CAPTION = "Chapter three, final draft"
private const val SENT_TIME = "1:05\u202FAM"
private const val RECEIVED_FILE = "agenda.pdf"
private const val RECEIVED_CAPTION = "Agenda for Thursday"
private const val RECEIVED_TIME = "1:06\u202FAM"
private const val SNAPSHOT_PATH = "src/test/snapshots/message_bubble_file_caption_without_engine_tags_light.png"
