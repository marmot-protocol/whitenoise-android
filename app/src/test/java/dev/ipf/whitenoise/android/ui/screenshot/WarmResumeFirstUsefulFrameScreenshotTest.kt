package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_BOTTOM_BAR_TAG
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TIMELINE_TAIL_GAP
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for #812: recreation paints retained content, never a loading replacement. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class WarmResumeFirstUsefulFrameScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun retainedChatListFirstFrameLight() =
        captureChatListFirstFrame(
            snapshotName = "warm_resume_chat_list_first_frame_light",
            darkTheme = false,
            amoled = false,
        )

    /** Captures the retained chat row on AMOLED black under large-font RTL rendering. */
    @Test fun retainedChatListFirstFrameAmoledLargeFontRtl() =
        captureChatListFirstFrame(
            snapshotName = "warm_resume_chat_list_first_frame_amoled_large_rtl",
            darkTheme = true,
            amoled = true,
            fontScale = 1.5f,
            layoutDirection = LayoutDirection.Rtl,
        )

    /** Captures a retained conversation with the #415 single-tail-gap contract. */
    @Test fun retainedConversationFirstFrameLight() =
        captureConversationFirstFrame(
            snapshotName = "warm_resume_conversation_first_frame_light",
            darkTheme = false,
            amoled = false,
        )

    /** Repeats the retained #415 contract under large-font RTL rendering without a golden. */
    @Test fun retainedConversationFirstFrameLargeFontRtl() =
        captureConversationFirstFrame(
            snapshotName = null,
            darkTheme = false,
            amoled = false,
            fontScale = 1.5f,
            layoutDirection = LayoutDirection.Rtl,
        )

    private fun captureChatListFirstFrame(
        snapshotName: String?,
        darkTheme: Boolean,
        amoled: Boolean,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        val appState = appState()
        val chat = chatItem()
        composeRule.setContent {
            ShotsScaledTheme(darkTheme, amoled, fontScale, layoutDirection) {
                Surface(
                    modifier = Modifier.fillMaxSize().testTag(SCREENSHOT_TAG),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    Column {
                        Text(
                            text = "Chats",
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 18.dp),
                            style = MaterialTheme.typography.headlineSmall,
                        )
                        HorizontalDivider()
                        ChatRow(
                            item = chat,
                            appState = appState,
                            interactionsEnabled = false,
                            onClick = {},
                            onOpenProfile = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithText(CACHED_MESSAGE, substring = true).assertIsDisplayed()
        progressNodes().assertCountEquals(0)
        if (snapshotName != null) {
            composeRule.onNodeWithTag(SCREENSHOT_TAG).captureRoboImage("src/test/snapshots/$snapshotName.png")
        }
    }

    private fun captureConversationFirstFrame(
        snapshotName: String?,
        darkTheme: Boolean,
        amoled: Boolean,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        val appState = appState()
        val group = group()
        val preview = cachedPreview()
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialTimelinePreview = preview,
            )
        controller.markAuthoritativeTimelinePublishedForTest()
        val chat = chatItem(group, preview, unread = false)
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.setContent {
                ShotsScaledTheme(darkTheme, amoled, fontScale, layoutDirection) {
                    ConversationScreen(appState = appState, chat = chat, controller = controller, onBack = {})
                }
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithText(CACHED_MESSAGE).assertIsDisplayed()
            progressNodes().assertCountEquals(0)
            assertSingleTailGap(CACHED_MESSAGE_ID)
            if (snapshotName != null) {
                composeRule.onRoot().captureRoboImage("src/test/snapshots/$snapshotName.png")
            }
        } finally {
            composeRule.mainClock.autoAdvance = true
            controller.onCleared()
        }
    }

    private fun progressNodes() =
        composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo),
        )

    private fun assertSingleTailGap(messageId: String) {
        val composerTop =
            composeRule
                .onNodeWithTag(CONVERSATION_BOTTOM_BAR_TAG)
                .fetchSemanticsNode()
                .boundsInRoot.top
        val tailBottom =
            composeRule
                .onNodeWithTag(messageBubbleRowTestTag(messageId), useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot.bottom
        assertEquals(
            with(composeRule.density) { CONVERSATION_TIMELINE_TAIL_GAP.toPx() },
            composerTop - tailBottom,
            1f,
        )
    }

    private fun appState() = ShotsFixtures.singleAccountAppState(ACCOUNT_REF, ACCOUNT_ID, context)

    private fun chatItem(
        group: AppGroupRecordFfi = group(),
        preview: ChatListMessagePreviewFfi = cachedPreview(),
        unread: Boolean = true,
    ) = ChatListItem(
        group = group,
        latest = null,
        otherMemberAccount = null,
        memberCount = 2,
        memberSnapshot = null,
        projection = cachedProjection(preview, unread),
    )

    /** Builds the cached chat-list preview shown in the first frame after a warm resume. */
    private fun cachedPreview() =
        StateRecords.chatListPreview(
            messageIdHex = CACHED_MESSAGE_ID,
            sender = "02" + "00".repeat(31),
            senderDisplayName = "Cached sender",
            plaintext = CACHED_MESSAGE,
            timelineAt = 10uL,
        )

    private fun cachedProjection(
        preview: ChatListMessagePreviewFfi,
        unread: Boolean,
    ) = StateRecords.chatListRow(
        groupIdHex = GROUP_ID,
        title = GROUP_NAME,
        groupName = GROUP_NAME,
        lastMessage = preview,
        unreadCount = if (unread) 2uL else 0uL,
        hasUnread = unread,
        firstUnreadMessageIdHex = preview.messageIdHex.takeIf { unread },
        lastReadMessageIdHex = preview.messageIdHex.takeUnless { unread },
        lastReadTimelineAt = preview.timelineAt.takeUnless { unread },
        activitySortAt = preview.timelineAt,
        updatedAt = preview.timelineAt,
    )

    private fun group() =
        ShotsFixtures
            .group(
                groupIdHex = GROUP_ID,
                name = GROUP_NAME,
                admins = listOf(ACCOUNT_ID),
                nostrGroupIdHex = "03".repeat(32),
            ).copy(profilePresent = true)

    private companion object {
        const val SCREENSHOT_TAG = "warm-resume-chat-list-first-frame"
        const val ACCOUNT_REF = "personal"
        const val GROUP_NAME = "Restored project room"
        const val CACHED_MESSAGE = "Cached hello on the first frame"
        val CACHED_MESSAGE_ID = "05" + "00".repeat(31)
        val ACCOUNT_ID = "01" + "00".repeat(31)
        val GROUP_ID = "04" + "00".repeat(31)
    }
}
