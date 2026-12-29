package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import android.graphics.Color
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.captureThumbnailBodyToken
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.StationaryMousePress
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOpenRequest
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.keyboard.LocalHardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.keyboard.installHardwareShortcuts
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises a confirmed photo through the production bubble and its viewer hand-off. */
@PullRequestDeviceSmoke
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
            val row = composeRule.runOnUiThread { loadPhoto(controller, photo) }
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

    /** A loaded photo rejects a stationary chord, keeps its menu hold, and still opens the viewer by primary click. */
    @Test
    fun stationaryMouseChordOnLoadedPhotoDoesNotOpenMessageActions() =
        withMousePhoto { photo, opens ->
            val tile = composeRule.onNodeWithContentDescription(photo.fileName, useUnmergedTree = true)
            val mouse = assertChordAndStandalonePrimaryHold(tile)
            composeRule.runOnUiThread {
                mouse.press(MotionEvent.BUTTON_PRIMARY)
                mouse.release(MotionEvent.BUTTON_PRIMARY)
            }
            composeRule.runOnIdle {
                val request = opens.single()
                assertEquals(0, request.tappedAttachmentIndex)
                assertEquals(photo, request.attachments.single().value)
            }
            composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
        }

    /** The nested group sender name follows the same chord rule and still opens actions on a standalone hold. */
    @Test
    fun stationaryMouseChordOnSenderHeaderDoesNotOpenMessageActions() =
        withMousePhoto { _, opens ->
            assertChordAndStandalonePrimaryHold(
                composeRule
                    .onNodeWithTag(MESSAGE_SENDER_HEADER_TEST_TAG, useUnmergedTree = true)
                    .assertTextEquals(SENDER_NAME),
            )
            composeRule.runOnIdle { assertTrue(opens.isEmpty()) }
        }

    /** Hosts a loaded received photo with its group sender header and the production window router. */
    private fun withMousePhoto(check: (MediaAttachmentReferenceFfi, List<ConversationMediaViewerOpenRequest>) -> Unit) {
        val group = conversationTimelineTestGroup()
        val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group)
        val appState = conversationTimelineTestAppState(subscriptions.subscriptions)
        val controller = ConversationController(appState, group, startOnConstruction = false)
        val photo = photoReference()
        val opens = mutableListOf<ConversationMediaViewerOpenRequest>()
        val window = composeRule.activity.window
        val originalCallback = window.callback
        val router = HardwareShortcutRouter()
        try {
            val row =
                composeRule.runOnUiThread {
                    installHardwareShortcuts(window, router)
                    appState.applyAccountSwitchProfileSeed(
                        AccountSwitchProfileSeed(ConversationTimelineTestIds.SENDER_ID, null, SENDER_NAME, null),
                    )
                    loadPhoto(controller, photo, received = true)
                }
            composeRule.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalHardwareShortcutRouter provides router) {
                        Box(Modifier.safeDrawingPadding()) {
                            PhotoBubble(row, controller, showSenderName = true) { opens += it }
                        }
                    }
                }
            }
            check(photo, opens)
        } finally {
            composeRule.runOnUiThread {
                window.callback = originalCallback
                controller.onCleared()
            }
        }
    }

    /** Holds primary before adding secondary, then proves a new primary stream still reaches the same child. */
    private fun assertChordAndStandalonePrimaryHold(target: SemanticsNodeInteraction): StationaryMousePress {
        val point =
            target
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow.center
        val mouse = StationaryMousePress(composeRule.activity.window, point)
        val menu = composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG)
        val primary = MotionEvent.BUTTON_PRIMARY
        val secondary = MotionEvent.BUTTON_SECONDARY
        val pastHoldThreshold = ViewConfiguration.getLongPressTimeout() + 100L
        composeRule.runOnUiThread {
            mouse.press(primary)
            mouse.press(secondary)
        }
        try {
            composeRule.mainClock.advanceTimeBy(pastHoldThreshold)
            menu.assertDoesNotExist()
        } finally {
            composeRule.runOnUiThread {
                mouse.release(secondary)
                mouse.release(primary)
            }
        }
        menu.assertDoesNotExist()
        composeRule.runOnUiThread { mouse.press(primary) }
        try {
            composeRule.mainClock.advanceTimeBy(pastHoldThreshold)
            menu.assertIsDisplayed()
        } finally {
            composeRule.runOnUiThread { mouse.release(primary) }
        }
        val closeLabel = composeRule.activity.getString(R.string.close)
        val close = menu.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == closeLabel }
        composeRule.runOnIdle { assertTrue(close.action()) }
        menu.assertDoesNotExist()
        return mouse
    }

    /** Hosts the production bubble with its real menu and records viewer hand-off. */
    @Composable
    private fun PhotoBubble(
        item: TimelineMessage,
        controller: ConversationController,
        showSenderName: Boolean = false,
        onOpen: (ConversationMediaViewerOpenRequest) -> Unit,
    ) {
        var menuOpen by remember { mutableStateOf(false) }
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
            isActionMenuOpen = menuOpen,
            onActionMenuOpenChange = { menuOpen = it },
            onReplyPreviewClick = {},
            showSenderName = showSenderName,
        )
    }

    /** Seeds the same decoded thumbnail used by the production tile after download. */
    private fun loadPhoto(
        controller: ConversationController,
        photo: MediaAttachmentReferenceFfi,
        received: Boolean = false,
    ): TimelineMessage {
        val record = photoRecord(photo)
        val page =
            timelinePage(
                if (received) {
                    record.copy(direction = "received", sender = ConversationTimelineTestIds.SENDER_ID)
                } else {
                    record
                },
            )
        runBlocking { controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true) }
        return controller.timeline.single().also { message ->
            val messageId = message.record.messageIdHex
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.BLUE)
            val bodyToken = controller.captureThumbnailBodyToken(null)
            assertTrue(controller.cacheThumbnail(messageId, 0, bitmap, bodyToken = bodyToken))
            assertSame(bitmap, controller.thumbnailEntryFor(messageId, 0)?.bitmap)
        }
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
        const val SENDER_NAME = "Photo sender"
    }
}
