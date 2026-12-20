package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionEmojiFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineUserReactionFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.MsgMediaBubble
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.conversationAppState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking

internal const val SWIPE_TEST_ACCOUNT_REF = "personal"
internal val SWIPE_TEST_ACCOUNT_ID = "01" + "00".repeat(31)
internal val SWIPE_TEST_SENDER_ID = "02" + "00".repeat(31)
internal val SWIPE_TEST_GROUP_ID = "04" + "00".repeat(31)
internal val SWIPE_TEST_MESSAGE_ID = "05" + "00".repeat(31)
internal const val SWIPE_TEST_MESSAGE_BODY = "Reacted swipe body"
internal const val SWIPE_TEST_FILE_NAME = "release-notes.pdf"
internal const val SWIPE_TEST_REACTION_EMOJI = "\ud83d\udc4d"
internal const val SWIPE_TEST_HOST_TAG = "swipe-translation-host"

/** One live controller plus its single reacted (or plain) timeline item. */
internal data class SwipeTestSurface(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
    val item: TimelineMessage,
)

internal fun swipeTestSurface(
    context: Context,
    reacted: Boolean,
    mine: Boolean,
    media: Boolean,
): SwipeTestSurface {
    val appState = swipeTestAppState(context)
    val controller = ConversationController(appState = appState, initialGroup = swipeTestGroup())
    runBlocking {
        controller.testRefreshCurrentTimeline(SWIPE_TEST_ACCOUNT_REF) {
            TimelinePageFfi(
                messages = listOf(swipeTestProjectedRecord(reacted = reacted, mine = mine, media = media)),
                hasMoreBefore = false,
                hasMoreAfter = false,
            )
        }
    }
    return SwipeTestSurface(appState, controller, controller.timeline.single())
}

/** Hosts one real [MessageBubble] inside the stationary full-width gesture row. */
@Composable
@Suppress("FunctionName", "LongMethod")
internal fun SwipeTestBubbleHost(
    surface: SwipeTestSurface,
    rtl: Boolean = false,
    amoled: Boolean = false,
    readOnly: Boolean = false,
    restrictLocalActions: Boolean = readOnly,
    selecting: Boolean = false,
    collapseLongMessages: Boolean = true,
    isActionMenuOpen: Boolean = false,
    onActionMenuOpenChange: (Boolean) -> Unit = {},
) {
    val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        WhiteNoiseTheme(darkTheme = true, amoled = amoled) {
            Box(Modifier.fillMaxWidth().testTag(SWIPE_TEST_HOST_TAG)) {
                MsgMediaBubble(
                    item = surface.item,
                    controller = surface.controller,
                    appState = surface.appState,
                    showSenderAvatar = surface.item.record.direction != "sent",
                    readOnly = readOnly,
                    restrictLocalActions = restrictLocalActions,
                    selectionMode = selecting,
                    isActionMenuOpen = isActionMenuOpen,
                    onActionMenuOpenChange = onActionMenuOpenChange,
                    collapseLongMessages = collapseLongMessages,
                ).Content()
            }
        }
    }
}

internal fun swipeTestProjectedRecord(
    reacted: Boolean,
    mine: Boolean,
    media: Boolean,
): TimelineMessageRecordFfi {
    val reference =
        attachmentReference(
            locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$SWIPE_TEST_FILE_NAME")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = SWIPE_TEST_FILE_NAME,
            mediaType = "application/pdf",
        )
    return TimelineMessageRecordFfi(
        agentItem = null,
        agentItemFirstEventMissing = false,
        clientToken = null,
        messageIdHex = SWIPE_TEST_MESSAGE_ID,
        sourceMessageIdHex = SWIPE_TEST_MESSAGE_ID,
        direction = if (mine) "sent" else "received",
        groupIdHex = SWIPE_TEST_GROUP_ID,
        sender = if (mine) SWIPE_TEST_ACCOUNT_ID else SWIPE_TEST_SENDER_ID,
        plaintext = if (media) "" else SWIPE_TEST_MESSAGE_BODY,
        contentTokens = emptyMarkdownDocument(),
        kind = 9uL,
        tags = emptyList(),
        timelineAt = 1uL,
        receivedAt = 1uL,
        replyToMessageIdHex = null,
        replyPreview = null,
        mediaJson = null,
        media = MessageAttachments.acceptedOutcomes(if (media) listOf(reference) else emptyList()),
        thread = null,
        poll = null,
        groupSystem = null,
        reactions = swipeTestReactions(reacted),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        deletedByMessageIdHex = null,
        invalidationStatus = null,
        hasReports = false,
        edit = null,
        sourceEpoch = if (media) 1uL else null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        sticker = null,
        importedFrom = null,
        recipientConfirmed = false,
        historyImportProvenance = null,
    )
}

/** One thumbs-up reaction summary, or the empty summary for the control case. */
private fun swipeTestReactions(reacted: Boolean): TimelineReactionSummaryFfi =
    if (reacted) {
        TimelineReactionSummaryFfi(
            byEmoji = listOf(TimelineReactionEmojiFfi(SWIPE_TEST_REACTION_EMOJI, 1u, listOf(SWIPE_TEST_SENDER_ID))),
            userReactions =
                listOf(
                    TimelineUserReactionFfi(
                        reactionMessageIdHex = "06" + "00".repeat(31),
                        targetMessageIdHex = SWIPE_TEST_MESSAGE_ID,
                        sender = SWIPE_TEST_SENDER_ID,
                        emoji = SWIPE_TEST_REACTION_EMOJI,
                        reactedAt = 2uL,
                    ),
                ),
        )
    } else {
        TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList())
    }

private fun swipeTestAppState(context: Context) =
    conversationAppState(
        SWIPE_TEST_ACCOUNT_REF,
        SWIPE_TEST_ACCOUNT_ID,
        context,
    )

private fun swipeTestGroup() =
    conversationTimelineTestGroup().copy(
        groupIdHex = SWIPE_TEST_GROUP_ID,
        name = "Swipe group",
        admins = listOf(SWIPE_TEST_ACCOUNT_ID),
        nostrGroupIdHex = "03".repeat(32),
    )
