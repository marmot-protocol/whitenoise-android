package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.notifiedMessagePreview
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

private const val FIRST_FRAME_MARKDOWN_TAG = "first-frame-markdown-row"

/** Visual contract that projected Markdown is already rendered on the first chat-list frame. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListFirstFrameMarkdownScreenshotTest : ShotsComposeV2Test() {
    /** Captures the first row only after proving styled text rendered and raw Markdown never did. */
    @Test fun projectedMarkdownRendersWithoutAPlaintextIntermediateFrame() {
        val appState = appState()
        val tokens =
            MarkdownDocumentFfi(
                truncated = false,
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("Rendered first"))),
                                MarkdownInlineFfi.Text(" after launch"),
                            ),
                        ),
                    ),
                blankLinesBefore = ByteArray(0),
            )
        val item =
            chatListItemFromProjection(
                notificationChatListRow().copy(
                    lastMessage =
                        notifiedMessagePreview().copy(
                            plaintext = "**Rendered first** after launch",
                            contentTokens = tokens,
                        ),
                ),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.background) {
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
            }
        }
        composeRule.onNodeWithText("Rendered first after launch").assertIsDisplayed()
        composeRule.onNodeWithText("**Rendered first** after launch").assertDoesNotExist()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(1)
        composeRule
            .onNodeWithTag(FIRST_FRAME_MARKDOWN_TAG)
            .captureRoboImage("src/test/snapshots/chat_list_first_frame_markdown_light.png")
    }

    /** Captures the first row only after proving styled text rendered and raw Markdown never did. */
    @Test fun acceptedEditHasParsedTokensOnTheFirstVisibleFrame() {
        val appState = appState()
        val tokens =
            MarkdownDocumentFfi(
                truncated = false,
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("Rendered first"))),
                                MarkdownInlineFfi.Text(" after launch"),
                            ),
                        ),
                    ),
                blankLinesBefore = ByteArray(0),
            )
        val row = notificationChatListRow().copy(lastMessage = notifiedMessagePreview().copy(plaintext = "Before edit"))
        val accepted =
            row.copy(
                lastMessage =
                    row.lastMessage!!.copy(
                        plaintext = "**Rendered first** after launch",
                        contentTokens = tokens,
                    ),
            )
        val item = chatListItemFromProjection(accepted)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface(color = MaterialTheme.colorScheme.background) {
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
            }
        }
        composeRule.onNodeWithText("Rendered first after launch").assertIsDisplayed()
        composeRule.onNodeWithText("**Rendered first** after launch").assertDoesNotExist()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(1)
        composeRule
            .onNodeWithTag(FIRST_FRAME_MARKDOWN_TAG)
            .captureRoboImage("src/test/snapshots/chat_list_edited_first_frame_markdown_light.png")
    }

    private fun appState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(ShotsFixtures.NoDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(ShotsFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
        )

    private companion object {
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "aa".repeat(32)
    }
}
