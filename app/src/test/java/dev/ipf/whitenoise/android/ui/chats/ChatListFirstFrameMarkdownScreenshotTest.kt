package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.notifiedMessagePreview
import dev.ipf.whitenoise.android.ui.firstFrameAppState
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Test
import org.robolectric.annotation.Config

private const val FIRST_FRAME_MARKDOWN_TAG = "first-frame-markdown-row"

/** Visual contract that projected Markdown is already rendered on the first chat-list frame. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListFirstFrameMarkdownScreenshotTest : ShotsComposeV2Test() {
    /** Captures the first row only after proving styled text rendered and raw Markdown never did. */
    @Test fun projectedMarkdownRendersWithoutAPlaintextIntermediateFrame() {
        val item =
            chatListItemFromProjection(
                notificationChatListRow().copy(
                    lastMessage =
                        notifiedMessagePreview().copy(
                            plaintext = RAW_MARKDOWN,
                            contentTokens = styledTokens(),
                        ),
                ),
            )
        assertStyledRow(item)
        composeRule
            .onNodeWithTag(FIRST_FRAME_MARKDOWN_TAG)
            .captureRoboImage("src/test/snapshots/chat_list_first_frame_markdown_light.png")
    }

    /** Captures the first row only after proving styled text rendered and raw Markdown never did. */
    @Test fun acceptedEditHasParsedTokensOnTheFirstVisibleFrame() {
        val row = notificationChatListRow().copy(lastMessage = notifiedMessagePreview().copy(plaintext = "Before edit"))
        val accepted =
            row.copy(
                lastMessage =
                    row.lastMessage!!.copy(
                        plaintext = RAW_MARKDOWN,
                        contentTokens = styledTokens(),
                    ),
            )
        assertStyledRow(chatListItemFromProjection(accepted))
        composeRule
            .onNodeWithTag(FIRST_FRAME_MARKDOWN_TAG)
            .captureRoboImage("src/test/snapshots/chat_list_edited_first_frame_markdown_light.png")
    }

    private fun assertStyledRow(item: ChatListItem) {
        val appState = firstFrameAppState(ACCOUNT_REF, ACCOUNT_ID)
        composeRule.setFeatureShotSurface(darkTheme = false, useBackgroundColor = true) {
            Box(Modifier.fillMaxWidth().testTag(FIRST_FRAME_MARKDOWN_TAG)) {
                ChatRow(
                    item = item,
                    appState = appState,
                    interactionsEnabled = true,
                    onClick = {},
                    onOpenProfile = {},
                )
            }
        }
        composeRule.onNodeWithText("Rendered first after launch").assertIsDisplayed()
        composeRule.onNodeWithText(RAW_MARKDOWN).assertDoesNotExist()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(1)
    }

    private fun styledTokens() = mdParagraphDoc(mdStrong("Rendered first"), mdText(" after launch"))

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val RAW_MARKDOWN = "**Rendered first** after launch"
        val ACCOUNT_ID = "aa".repeat(32)
    }
}
