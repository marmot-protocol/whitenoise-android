package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.captureThumbnailBodyToken
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOpenRequest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises a confirmed photo through the production bubble and its viewer hand-off. */
@RunWith(AndroidJUnit4::class)
class CaptionedPhotoMessageBubbleAndroidTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** The accepted photo opens once and keeps its caption and sent footer below the tile. */
    @Test
    fun confirmedCaptionedPhotoOpensFromTheBubbleWithOneFooter() {
        val group = conversationTimelineTestGroup()
        val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group)
        val appState = conversationTimelineTestAppState(subscriptions.subscriptions)
        val controller = ConversationController(appState, group, startOnConstruction = false)
        val photo = photoReference()
        val opens = mutableListOf<ConversationMediaViewerOpenRequest>()
        try {
            val row =
                composeRule.runOnUiThread {
                    val page = timelinePage(photoRecord(photo))
                    runBlocking { controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true) }
                    controller.timeline.single().also { message ->
                        val messageId = message.record.messageIdHex
                        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.BLUE)
                        val bodyToken = controller.captureThumbnailBodyToken(null)
                        assertTrue(controller.cacheThumbnail(messageId, 0, bitmap, bodyToken = bodyToken))
                        assertSame(bitmap, controller.thumbnailEntryFor(messageId, 0)?.bitmap)
                    }
                }
            composeRule.setContent { WhiteNoiseTheme { PhotoBubble(row, controller) { opens += it } } }

            val tile =
                composeRule.onNodeWithContentDescription(photo.fileName, useUnmergedTree = true).assertIsDisplayed()
            val caption = composeRule.onNodeWithText(CAPTION, useUnmergedTree = true).assertIsDisplayed()
            val sent = composeRule.activity.getString(R.string.sent)
            val footers =
                composeRule.onAllNodesWithContentDescription(sent, useUnmergedTree = true).assertCountEquals(1)
            val photoBottom = tile.getUnclippedBoundsInRoot().bottom
            assertTrue(caption.getUnclippedBoundsInRoot().top >= photoBottom)
            assertTrue(footers[0].getUnclippedBoundsInRoot().top >= photoBottom)
            tile.performClick()
            composeRule.runOnIdle {
                val request = opens.single()
                assertEquals(row.record.messageIdHex, request.messageIdHex)
                assertEquals(0, request.tappedAttachmentIndex)
                assertEquals(photo, request.attachments.single().value)
            }
        } finally {
            composeRule.runOnUiThread { controller.onCleared() }
        }
    }

    /** Hosts the production bubble with the fixture controller and records its viewer hand-off. */
    @Composable
    private fun PhotoBubble(
        item: TimelineMessage,
        controller: ConversationController,
        onOpen: (ConversationMediaViewerOpenRequest) -> Unit,
    ) {
        MessageBubble(
            item = item,
            controller = controller,
            appState = controller.appState,
            onOpenConversationMedia = onOpen,
            highlighted = false,
            selectionMode = false,
            textSelectionMode = false,
            onTextSelectionModeChange = {},
            onTextSelectionBoundsChange = {},
            batchSelectable = true,
            selected = false,
            onToggleSelection = {},
            rangeDragActive = false,
            onDragSelectionStart = {},
            onDragSelection = { false },
            onDragSelectionEnd = {},
            onDragSelectionCancel = {},
            quickReactionEmojis = emptyList(),
            recentEmojis = emptyList(),
            onEmojiUsed = {},
            isActionMenuOpen = false,
            onActionMenuOpenChange = {},
            onReplyPreviewClick = {},
        )
    }

    /** Models a delivered outgoing message with an accepted image and a plain-text caption. */
    private fun photoRecord(photo: MediaAttachmentReferenceFfi) =
        timelineRecord("c".repeat(64), 60uL, CAPTION).copy(
            direction = "sent",
            sender = ConversationTimelineTestIds.ACCOUNT_ID,
            contentTokens =
                MarkdownDocumentFfi(
                    truncated = false,
                    blankLinesBefore = byteArrayOf(),
                    blocks = listOf(MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text(CAPTION)))),
                ),
            media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, photo)),
            sourceEpoch = photo.sourceEpoch,
            recipientConfirmed = true,
        )

    /** Matches the dimensions of the in-memory thumbnail used by this test. */
    private fun photoReference() =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "aa".repeat(32),
            plaintextSha256 = "bb".repeat(32),
            nonceHex = "cc".repeat(12),
            fileName = "photo.png",
            mediaType = "image/png",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = "64x64",
            thumbhash = null,
        )

    private companion object {
        const val CAPTION = "Photo from the trail"
    }
}
