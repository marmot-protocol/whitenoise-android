package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * A `.vcf` sent without the contact picker's caption, as older builds and other clients send it.
 * It stays a file card until its bytes are on this device, then draws the picker's contact card.
 */
@Config(qualifiers = "en-rUS-w360dp-h560dp-mdpi")
class MessageBubbleRawVCardScreenshotTest : MessageBubbleV1ClockedScreenshotTest() {
    /**
     * The cached file becomes a contact card with its footer, a sender's caption that mentions a number stays
     * visible beside the card drawn from the file, and the remote file stays a file card.
     */
    @Test fun rawVCardDrawsContactCardOnceItsBytesAreLocal() {
        val cached = fileTimelineMessage(index = 200, fileName = CACHED_FILE, mediaType = "text/x-vcard")
        val captioned =
            fileTimelineMessage(index = 300, fileName = CAPTIONED_FILE, mediaType = "text/x-vcard", caption = PROSE)
        val remote = fileTimelineMessage(index = 360, fileName = REMOTE_FILE, mediaType = "text/x-vcard")
        composeRule.setContent {
            WhiteNoiseTheme {
                Column(Modifier.width(360.dp)) {
                    Bubble(cached)
                    Bubble(captioned)
                    Bubble(remote)
                }
            }
        }
        composeRule.onNodeWithText(CACHED_FILE).assertExists()
        composeRule.runOnIdle {
            listOf(cached, captioned).forEach { item ->
                appState.cacheMediaPlaintext(
                    mediaCacheKey(
                        requireNotNull(controller.boundAccountRef),
                        controller.group.groupIdHex,
                        item.record.messageIdHex,
                        0,
                    ),
                    VCARD.toByteArray(),
                )
            }
        }

        // The vCard parses off the main thread, outside Compose's idling resources.
        composeRule.waitUntil(PARSE_TIMEOUT_MS) {
            composeRule.onAllNodesWithText(CONTACT_NAME).fetchSemanticsNodes().size == 2
        }
        composeRule.onAllNodesWithText(CACHED_FILE).assertCountEquals(0)
        composeRule.onAllNodesWithText(CAPTIONED_FILE).assertCountEquals(0)
        composeRule.onNodeWithText(PROSE, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(REMOTE_FILE).assertExists()
        composeRule.onAllNodesWithText(CACHED_TIME, useUnmergedTree = true).assertCountEquals(1)
        composeRule.onRoot().captureRoboImage(SNAPSHOT_PATH)
    }
}

private const val CACHED_FILE = "ada.vcf"
private const val CAPTIONED_FILE = "ada-with-note.vcf"
private const val PROSE = "Please call 555-0100 after six"
private const val REMOTE_FILE = "not-downloaded.vcf"
private const val CONTACT_NAME = "Ada Example"
private const val VCARD = "BEGIN:VCARD\r\nVERSION:2.1\r\nFN:$CONTACT_NAME\r\nTEL;CELL:+1 555 0100\r\nEND:VCARD\r\n"
private const val CACHED_TIME = "1:03\u202FAM"
private const val PARSE_TIMEOUT_MS = 5_000L
private const val SNAPSHOT_PATH = "src/test/snapshots/message_bubble_raw_vcard_contact_light.png"
