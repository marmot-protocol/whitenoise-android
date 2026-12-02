package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.PollProjectionFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.core.TimelineReplyDisplay
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.ReceivedEmoji
import dev.ipf.whitenoise.android.ui.common.rememberedMessageBubbleTime
import dev.ipf.whitenoise.android.ui.conversation.PollCard
import dev.ipf.whitenoise.android.ui.conversation.replies.ReplyPreviewCard
import dev.ipf.whitenoise.android.ui.conversation.replies.isOwnReplySender
import dev.ipf.whitenoise.android.ui.conversation.replies.senderTitleForReply
import dev.ipf.whitenoise.android.ui.conversation.stickers.StickerMessageContent

/**
 * What one composition of the bubble rendered, which the action menu's focused copy redraws and its spoken
 * description reads: the body, media, sticker or poll, the reply quote, the footer and the bubble colors.
 */
internal class MessageBubbleFocusedContent(
    val bubblePresentation: BubblePresentation,
    val bubbleContentColor: Color,
    val replyQuoteColors: ReplyQuoteColors,
    val customBubbleColorActive: Boolean,
    val showSenderName: Boolean,
    val mentionedSelf: Boolean,
    val mentionedYouLabel: String,
    val replyPreview: TimelineReplyDisplay?,
    val replyReceivedEmoji: ReceivedEmoji,
    val bodyTextToRender: String?,
    val displayedMarkdownDocument: MarkdownDocumentFfi?,
    val completedTranscript: String?,
    val bodyOrWarningInsideBubble: Boolean,
    val invalidationWarning: String?,
    val outerInvalidationWarning: String?,
    val hasMedia: Boolean,
    val mediaPendingName: String?,
    val stickerRef: StickerRefFfi?,
    val visiblePoll: PollProjectionFfi?,
    val remoteGiphyMedia: RemoteGiphyMedia?,
    val fileFooterInCard: Boolean,
    val showOutgoingStatus: Boolean,
    val footerLabel: String?,
    val timestampColor: Color,
    val pollTimestampColor: Color,
    /** The layer the bubble's media draws into while the menu is open; null while it is closed. */
    val focusedMessageLayer: GraphicsLayer?,
    /** True without media; with media, once [focusedMessageLayer] holds a drawing. */
    val previewReady: Boolean,
)

/**
 * The bubble's action menu with the focused copy of the message it previews. Non-restartable, so every value
 * it reads belongs to the bubble's own recomposition scope, as when the menu was composed inline.
 */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList", "CyclomaticComplexMethod")
internal fun MessageBubbleActionMenu(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    surfaces: MessageBubbleSurfaceState,
    pressState: MessageBubblePressState,
    messageActions: MessageBubbleActions,
    readAloud: MessageBubbleReadAloud,
    textSelection: MessageBubbleTextSelection,
    actionInputs: MessageBubbleActions.Inputs,
    inputs: MessageBubbleOverlayInputs,
    focused: MessageBubbleFocusedContent,
    reportAudience: ReportAudience?,
) {
    val item = actionInputs.item
    val record = item.record
    val isPollRecord = actionInputs.isPollRecord
    val deleted = actionInputs.deleted
    val actionsReadOnly = actionInputs.actionsReadOnly
    val deleteCapability = actionInputs.deleteCapability
    val forwardPayload = actionInputs.forwardPayload
    val displayedBody = actionInputs.displayedBody
    val messageTextCopy = actionInputs.messageTextCopy
    val localReactionMotion = actionInputs.localReactionMotion
    val onActionMenuOpenChange = actionInputs.onActionMenuOpenChange
    val isActionMenuOpen = inputs.menuOpen
    val selectionMode = inputs.selectionMode
    val textSelectionMode = inputs.textSelectionMode
    val batchSelectable = inputs.batchSelectable
    val mine = inputs.mine
    val persistedFailure = inputs.persistedFailure
    val forwardEligibility = inputs.forwardEligibility
    val forwardPickerVisible = inputs.forwardPickerVisible
    var collapseOverride by inputs.collapseOverride
    val collapsible = inputs.collapsible
    val onBeforeBodyCollapse = inputs.onBeforeBodyCollapse
    val translationSource = inputs.translationSource
    val translationSession = inputs.translationSession
    val translationPreferences = inputs.translationPreferences
    val translationNoticeOpen = inputs.translationNoticeOpen
    val translateMessage = inputs.translateMessage
    val audioTranscription = inputs.audioTranscription
    val voiceTranscription = inputs.voiceTranscription
    val canSpeakAloud = inputs.canSpeakAloud
    val speakableProjection = inputs.ttsPresentation.speakableProjection
    val ttsBodyExpanded = inputs.ttsPresentation.ttsBodyExpanded
    val keptMessages = inputs.keptMessages
    val keptMessageKey = inputs.keptMessageKey
    val mediaReferences = inputs.mediaReferences
    val quickReactionEmojis = inputs.quickReactionEmojis
    val onEmojiUsed = inputs.onEmojiUsed
    val onToggleSelection = inputs.onToggleSelection
    val bodyTextToRender = focused.bodyTextToRender
    val displayedMarkdownDocument = focused.displayedMarkdownDocument
    val hasMedia = focused.hasMedia
    val showOutgoingStatus = focused.showOutgoingStatus
    MessageActionMenu(
        // A placeholder offers local removal and selection. Batch or partial
        // text selection still owns the row interaction completely.
        expanded = isActionMenuOpen && !selectionMode && !textSelectionMode,
        initiatingHoldActive = pressState.initiatingMenuHoldActive,
        anchorBoundsInWindow = pressState.actionMenuAnchorBounds,
        anchorWindowYPx = pressState.longPressWindowPosition?.y,
        anchorWindowXPx = pressState.longPressWindowPosition?.x,
        canReply = !deleted && !actionsReadOnly,
        canReact = !deleted && !actionsReadOnly,
        canDelete = deleteCapability.canDeleteAtAll,
        localDeleteOnly = deleted,
        canEdit = inputs.canEdit,
        canForward = !deleted && !actionsReadOnly && forwardPayload != null,
        forwardBlockedReason =
            if (!isPollRecord && !deleted && !actionsReadOnly) {
                (forwardEligibility as? ForwardEligibility.Blocked)?.reason
            } else {
                null
            },
        canSelect = !actionsReadOnly && batchSelectable,
        // Whole-message Copy keeps using its actual clipboard payload,
        // including card-style bubbles whose body is rendered by the
        // card rather than the text renderer — a poll card copies its
        // question and options. Partial selection is only available
        // when this bubble has selectable rendered text.
        canCopyText =
            messageBubbleCanCopyText(item, deleted, persistedFailure, displayedBody, messageTextCopy),
        // Speak aloud uses the same edit-aware user-authored text as TTS
        // projection, not the display fallback (filenames, placeholders,
        // reactions, system copy).
        canShowLess =
            record.kind == 9uL &&
                (item.status != MessageStatus.Failed || collapseOverride == false) &&
                !deleted &&
                !persistedFailure &&
                !collapsible &&
                !ttsBodyExpanded &&
                surfaces.bodyExceedsCollapseLimit,
        onShowLess = {
            onActionMenuOpenChange(false)
            onBeforeBodyCollapse()
            collapseOverride = true
        },
        canTranslate =
            !deleted &&
                translationSource != null &&
                translationSession != null &&
                translationPreferences != null,
        onTranslate = {
            onActionMenuOpenChange(false)
            if (translationPreferences?.providerNoticeAccepted() == true) {
                translateMessage()
            } else {
                translationNoticeOpen.value = true
            }
        },
        onTranscribe = audioTranscription?.takeUnless { deleted }?.menuAction(voiceTranscription),
        canSpeak = !deleted && canSpeakAloud,
        canSpeakCodeLiterally = !deleted && speakableProjection?.speechRoles?.isNotEmpty() == true,
        canSelectText = !isPollRecord && !deleted && !bodyTextToRender.isNullOrBlank(),
        canKeepOnScreen =
            !isPollRecord &&
                keptMessages != null &&
                keptMessageKey != null &&
                !deleted &&
                !keptMessages.isKept(keptMessageKey),
        canShare = inputs.canShare,
        canSave = !deleted && mediaReferences.isNotEmpty() && !surfaces.attachmentSaveInFlight,
        canInfo = !deleted,
        canReport = reportAudience != null,
        quickReactionEmojis = quickReactionEmojis,
        onDismissRequest = { if (!forwardPickerVisible) onActionMenuOpenChange(false) },
        onReactionOrigin = localReactionMotion::choose,
        onReact = { emoji ->
            if (!deleted && !actionsReadOnly) {
                onActionMenuOpenChange(false)
                onEmojiUsed(emoji)
                messageActions.reactWithEmoji(emoji)
            }
        },
        onKeepOnScreen = {
            onActionMenuOpenChange(false)
            if (keptMessageKey != null) keptMessages?.keep(keptMessageKey)
        },
        onOpenEmojiPicker = {
            if (!deleted && !actionsReadOnly) {
                onActionMenuOpenChange(false)
                surfaces.emojiPickerOpen = true
            }
        },
        onReply = messageActions::beginReply,
        onEdit = messageActions::beginEdit,
        onCopyText = messageActions::copyMessageText,
        onSpeak = {
            readAloud.speakFromHere()
            onActionMenuOpenChange(false)
        },
        onSpeakCodeLiterally = {
            readAloud.startSpeakAloud(literalCode = true)
            onActionMenuOpenChange(false)
        },
        onShare = inputs.onShare,
        onSave = inputs.onSave,
        onSelectText = textSelection::beginTextSelection,
        onForward = messageActions::beginForward,
        onSelect = {
            if (batchSelectable && !actionsReadOnly) {
                onActionMenuOpenChange(false)
                onToggleSelection()
            }
        },
        onInfo = messageActions::openInfoSheet,
        onInfoAt = { origin ->
            messageActions.openInfoSheet()
            surfaces.infoOrigin = origin
        },
        onForwardAt = { origin ->
            messageActions.beginForward()
            surfaces.forwardOrigin = origin
        },
        onReport = {
            onActionMenuOpenChange(false)
            surfaces.reportSheetOpen = true
        },
        onDelete = messageActions::requestDelete,
        mine = mine,
        selectedReactionEmojis = inputs.reactionTallies.filter { it.mine }.mapTo(mutableSetOf()) { it.emoji },
        previewDescription =
            if (isActionMenuOpen) {
                focusedMessagePreviewDescription(
                    author = appState.displayName(record.sender),
                    body =
                        focusedMessagePreviewText(
                            displayedBody,
                            displayedMarkdownDocument,
                            appState::mentionDisplayName,
                        ).text,
                    mediaLabels =
                        if (hasMedia) {
                            mediaReferences.map { it.fileName }.filter(String::isNotBlank).ifEmpty {
                                listOf(
                                    focused.mediaPendingName?.takeIf(String::isNotBlank)
                                        ?: stringResource(R.string.media_attachment),
                                )
                            }
                        } else {
                            emptyList()
                        },
                    time = rememberedMessageBubbleTime(record.recordedAt),
                    status =
                        if (showOutgoingStatus) {
                            when (item.status) {
                                MessageStatus.Pending -> stringResource(R.string.sending)
                                MessageStatus.Sent -> stringResource(R.string.sent)
                                MessageStatus.Failed -> stringResource(R.string.send_failed)
                                else -> null
                            }
                        } else {
                            null
                        },
                    warning = focused.invalidationWarning,
                )
            } else {
                ""
            },
        previewReady = focused.previewReady,
        preview = {
            MessageBubbleFocusedPreview(
                controller = controller,
                appState = appState,
                item = item,
                mine = mine,
                displayedBody = displayedBody,
                pressState = pressState,
                focused = focused,
            )
        },
    )
}

/**
 * The copy of the message the open menu shows: the poll card, the drawn media layer or the sticker, with the
 * reply quote and footer, or the text bubble that frames them.
 */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
private fun MessageBubbleFocusedPreview(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    item: TimelineMessage,
    mine: Boolean,
    displayedBody: String,
    pressState: MessageBubblePressState,
    focused: MessageBubbleFocusedContent,
) {
    val record = item.record
    val bubblePresentation = focused.bubblePresentation
    val bubbleContentColor = focused.bubbleContentColor
    val replyQuoteColors = focused.replyQuoteColors
    val replyFillColor = replyQuoteColors.container
    val replySecondaryColor = replyQuoteColors.secondary
    val customBubbleColorActive = focused.customBubbleColorActive
    val replyPreview = focused.replyPreview
    val replyReceivedEmoji = focused.replyReceivedEmoji
    val bodyTextToRender = focused.bodyTextToRender
    val displayedMarkdownDocument = focused.displayedMarkdownDocument
    val completedTranscript = focused.completedTranscript
    val bodyOrWarningInsideBubble = focused.bodyOrWarningInsideBubble
    val hasMedia = focused.hasMedia
    val stickerRef = focused.stickerRef
    val visiblePoll = focused.visiblePoll
    val remoteGiphyMedia = focused.remoteGiphyMedia
    val fileFooterInCard = focused.fileFooterInCard
    val showOutgoingStatus = focused.showOutgoingStatus
    val footerLabel = focused.footerLabel
    val timestampColor = focused.timestampColor
    val pollTimestampColor = focused.pollTimestampColor
    val focusedMessageLayer = focused.focusedMessageLayer
    val previewFooter: @Composable () -> Unit = {
        MessageInlineFooter(
            timeText = rememberedMessageBubbleTime(record.recordedAt),
            color = if (visiblePoll != null) pollTimestampColor else timestampColor,
            showStatus = showOutgoingStatus && !fileFooterInCard && remoteGiphyMedia == null,
            status = item.status,
            editedLabel = footerLabel.takeIf { remoteGiphyMedia == null },
            onEditedClick = null,
            showTime = !fileFooterInCard && remoteGiphyMedia == null,
            modifier =
                if (visiblePoll != null) Modifier.testTag("poll-preview-footer") else Modifier,
            statusContainerColor =
                if (visiblePoll != null) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    colorFromArgb(bubblePresentation.backgroundArgb)
                },
        )
    }
    val mediaPreview: (@Composable () -> Unit)? =
        if (visiblePoll != null) {
            {
                Box(Modifier.testTag("poll-preview-card")) {
                    PollCard(visiblePoll, canVote = false, onVote = {}, footer = previewFooter)
                }
            }
        } else if (hasMedia) {
            {
                FocusedRenderedMessagePreview(
                    layer = checkNotNull(focusedMessageLayer),
                    sourceSize = pressState.focusedMediaSize,
                )
            }
        } else if (stickerRef != null) {
            {
                StickerMessageContent(
                    ref = stickerRef,
                    mine = mine,
                    controller = controller,
                    appState = appState,
                )
            }
        } else {
            null
        }
    val mediaOnly = hasMedia && !bodyOrWarningInsideBubble && completedTranscript == null
    if (visiblePoll != null || mediaOnly) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            replyPreview?.let { preview ->
                ReplyPreviewCard(
                    appState = appState,
                    receivedEmoji = replyReceivedEmoji,
                    senderTitle =
                        if (preview.originalUnavailable) {
                            ""
                        } else {
                            senderTitleForReply(preview.sender, appState)
                        },
                    isOwn =
                        if (preview.originalUnavailable) {
                            mine
                        } else {
                            isOwnReplySender(preview.sender, appState)
                        },
                    body = preview.body,
                    mediaKind = preview.mediaKind,
                    mediaFileName = preview.mediaFileName,
                    mediaType = preview.mediaType,
                    originalUnavailable = preview.originalUnavailable,
                    warning = preview.warning,
                    onClick = null,
                    onDismiss = null,
                    fillWidth = true,
                    mentionDisplayName = appState::mentionDisplayName,
                    containerColor = null,
                    contentColor = null,
                    accentColor =
                        replyPreviewAccentArgb(
                            insideBubble = false,
                            customBubbleColorActive = customBubbleColorActive,
                            presentation = bubblePresentation,
                        )?.let(::colorFromArgb),
                )
            }
            mediaPreview?.invoke()
            // The bubble keeps time and status below its media, never overlaid on it,
            // so the footer follows the media unless a GIPHY card draws its own.
            if (visiblePoll == null) {
                if (remoteGiphyMedia == null) {
                    previewFooter()
                }
            }
        }
    } else {
        FocusedTextMessagePreview(
            presentation = bubblePresentation,
            mine = mine,
            text =
                bodyTextToRender
                    ?: completedTranscript
                    ?: displayedBody.takeUnless { hasMedia || stickerRef != null }.orEmpty(),
            document = displayedMarkdownDocument,
            time = rememberedMessageBubbleTime(record.recordedAt),
            status = item.status,
            showStatus = showOutgoingStatus,
            senderName = appState.displayName(record.sender).takeIf { focused.showSenderName },
            mentionDisplayName = appState::mentionDisplayName,
            media = mediaPreview,
            footerContent = previewFooter,
            warning = focused.outerInvalidationWarning,
            editedLabel = footerLabel,
            mentionedSelf = focused.mentionedSelf,
            mentionedYouLabel = focused.mentionedYouLabel,
            reply =
                replyPreview?.let { preview ->
                    {
                        ReplyPreviewCard(
                            appState = appState,
                            receivedEmoji = replyReceivedEmoji,
                            senderTitle =
                                if (preview.originalUnavailable) {
                                    ""
                                } else {
                                    senderTitleForReply(preview.sender, appState)
                                },
                            isOwn =
                                if (preview.originalUnavailable) {
                                    mine
                                } else {
                                    isOwnReplySender(preview.sender, appState)
                                },
                            body = preview.body,
                            mediaKind = preview.mediaKind,
                            mediaFileName = preview.mediaFileName,
                            mediaType = preview.mediaType,
                            originalUnavailable = preview.originalUnavailable,
                            warning = preview.warning,
                            onClick = null,
                            onDismiss = null,
                            fillWidth = true,
                            mentionDisplayName = appState::mentionDisplayName,
                            containerColor = replyFillColor.takeUnless { hasMedia },
                            contentColor = bubbleContentColor.takeUnless { hasMedia },
                            accentColor =
                                replyPreviewAccentArgb(
                                    insideBubble = !hasMedia,
                                    customBubbleColorActive = customBubbleColorActive,
                                    presentation = bubblePresentation,
                                )?.let(::colorFromArgb)
                                    ?: bubbleContentColor.takeUnless { hasMedia },
                            secondaryColor = replySecondaryColor.takeUnless { hasMedia },
                            warningColor = replyQuoteColors.warning.takeUnless { hasMedia },
                        )
                    }
                },
        )
    }
}
