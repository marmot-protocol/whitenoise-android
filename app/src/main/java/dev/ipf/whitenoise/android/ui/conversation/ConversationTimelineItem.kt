package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canSendWithSeededMembership
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerThumbnailHost
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageMenuKeyboardOwner
import dev.ipf.whitenoise.android.ui.group.isCurrentGroupMutationOwner

private val MEMBERSHIP_FRAME_EVENT_TYPES = setOf("member_added", "member_removed")

/** One transcript row: the message, its gestures and its selection, inside the media viewer's thumbnail host. */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun ConversationTimelineItem(
    item: TimelineMessage,
    older: TimelineMessage?,
    newer: TimelineMessage?,
    selectable: Boolean,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    rows: ConversationTimelineRowInputs,
) {
    val navigationState = rows.navigationState
    val timelineViewport = rows.timelineViewport
    val mediaViewerSessionState = rows.mediaViewerSessionState
    val sendMotionRuntime = rows.sendMotionRuntime
    val tailEntrance = rows.tailEntrance
    val claimedSendPresentation = rows.claimedSendPresentation
    val reactionViewport = rows.reactionViewport
    val transcriptLocale = rows.transcriptLocale
    val entryUnreadCount = rows.entryUnreadCount
    val entryUnreadDividerRetired by rows.entryUnreadDividerRetiredState
    val entryFirstUnreadMessageId = rows.entryFirstUnreadMessageId
    val eventCardResolver = rows.eventCardResolver
    val documentSaveFallback = rows.documentSaveFallback
    val selectionMode = rows.selectionMode
    var textSelectionMessageId by rows.textSelectionMessageIdState
    var textSelectionBubbleBounds by rows.textSelectionBubbleBoundsState
    var openActionMenuId by rows.openActionMenuIdState
    val readAloudFollow = rows.readAloudFollow
    val batchDeleteInFlight by rows.batchDeleteStates.inFlight
    val batchDeleteRetryState by rows.batchDeleteStates.retryState
    val selectedMessages = rows.selectedMessages
    val currentSelectionTimeline by rows.currentSelectionTimelineState
    val messageDragSelection = rows.messageDragSelection
    val currentMessageDragSelection by rows.currentMessageDragSelectionState
    val quickReactionEmojis by rows.quickReactionEmojisState
    val focus = rows.focus
    val scrollCoordinator = focus.scrollCoordinator
    val menuIme = focus.menuIme
    val displayedMenuImeBottom = rows.displayedMenuImeBottom
    val imeInsets = rows.imeInsets
    val density = rows.density
    val focusManager = rows.focusManager
    val keyboardController = rows.keyboardController
    val messageNavigator = rows.messageNavigator
    var acceptedSendRevealedTranscript by rows.acceptedSendRevealedTranscriptState
    val bodyExpansionPosition = rows.bodyExpansionPosition
    val collapseLongMessages = rows.collapseLongMessages
    val actions = rows.actions
    val barActions = rows.barActions

    val messageId = item.record.messageIdHex
    val presentationId = item.presentationId
    // A menu transfer invalidates only its previous and next rows, even during the edit handoff.
    val ownsMenu by remember(rows.openActionMenuIdState, presentationId) {
        derivedStateOf(structuralEqualityPolicy()) { openActionMenuId == presentationId }
    }
    val membershipFrameModifier =
        if (
            item.projected?.groupSystem?.systemType in MEMBERSHIP_FRAME_EVENT_TYPES
        ) {
            Modifier.membershipVisibleDraw(timelineViewport) {
                controller.membershipTimings.projectionFrame(messageId)
            }
        } else {
            Modifier
        }
    MediaViewerThumbnailHost(
        mediaViewerSessionState.thumbnails,
        readingViewport = { timelineViewport.readingBoundsInWindow },
        enabled = controller.isCurrentGroupMutationOwner(appState, sendMotionRuntime),
    ) {
        TimelineRow(
            modifier =
                Modifier
                    .timelineReadingExposure(timelineViewport)
                    .conversationTailEntranceMotion(
                        tailEntrance,
                        presentationId,
                        claimedSendPresentation,
                    ).then(membershipFrameModifier),
            item = item,
            tailEntrance = tailEntrance,
            reactionViewport = reactionViewport,
            senderGapMeasurements = timelineViewport.senderGapMeasurements,
            older = older,
            newer = newer,
            transcriptLocale = transcriptLocale,
            entryUnreadCount = entryUnreadCount,
            entryUnreadDividerRetired = entryUnreadDividerRetired,
            entryFirstUnreadMessageId = entryFirstUnreadMessageId,
            onMeasured = { id, height ->
                if (navigationState.timelineItemHeightsPx[id] != height) {
                    navigationState.timelineItemHeightsPx[id] = height
                }
            },
            appState = appState,
            controller = controller,
            onOpenConversationMedia = { request ->
                mediaViewerSessionState.open(request)
            },
            eventCardResolver = eventCardResolver,
            documentSaveFallback = documentSaveFallback,
            highlighted =
                messageId == navigationState.targetHighlight.highlightedMessageId,
            selectionMode = selectionMode,
            textSelectionMode =
                textSelectionMessageId == messageId,
            onTextSelectionModeChange = { enabled ->
                if (enabled) {
                    readAloudFollow.suspendForDirectDrag()
                    openActionMenuId = null
                    textSelectionMessageId = messageId
                    textSelectionBubbleBounds = null
                } else if (textSelectionMessageId == messageId) {
                    actions.clearSelectedText()
                }
            },
            onTextSelectionBoundsChange = { bounds ->
                if (textSelectionMessageId == messageId) {
                    textSelectionBubbleBounds = bounds
                }
            },
            batchSelectable =
                selectable &&
                    batchDeleteRetryState == null &&
                    !batchDeleteInFlight,
            selected = rememberBatchMessageSelected(selectedMessages, messageId),
            onToggleSelection = {
                if (batchDeleteRetryState == null && !batchDeleteInFlight) {
                    if (selectedMessages.containsKey(messageId)) {
                        selectedMessages.remove(messageId)
                    } else {
                        currentSelectionTimeline.selectableMessages[messageId]?.let { selectable ->
                            selectedMessages[messageId] = selectable
                        }
                    }
                }
            },
            rangeDragActive =
                messageDragSelection.dragAnchorTimelineId == presentationId,
            onDragSelectionStart = { pointerWindowY ->
                openActionMenuId = null
                actions.clearSelectedText()
                readAloudFollow.suspendForDirectDrag()
                scrollCoordinator.onUserGestureStarted(barActions.scrollAnchor())
                controller.onPagingGestureStarted()
                messageDragSelection.startMessageDrag(
                    timelineId = presentationId,
                    pointerWindowY = pointerWindowY,
                )
            },
            onDragSelection = { pointerWindowY ->
                messageDragSelection.moveMessageDragPointer(pointerWindowY)
                currentMessageDragSelection.updateMessageDragSelection(
                    pointerWindowY,
                )
            },
            onDragSelectionEnd = {
                messageDragSelection.finishMessageDrag(clearSelection = false)
            },
            onDragSelectionCancel = {
                messageDragSelection.finishMessageDrag(clearSelection = true)
            },
            quickReactionEmojis = quickReactionEmojis,
            recentEmojis = emptyList(),
            onEmojiUsed = rows.recentEmojis::onEmojiUsed,
            acceptsSecondaryClick = { textSelectionMessageId == null },
            isActionMenuOpen = ownsMenu,
            onActionMenuOpenChange = { open ->
                if (open) actions.clearSelectedText()
                if (open) {
                    if (openActionMenuId == null &&
                        menuIme.policy.open(
                            focus.imeIsOpen,
                            controller.replyingTo?.messageIdHex,
                            controller.editingMessageId,
                            focusOwner =
                                if (navigationState.searchOpen) {
                                    MessageMenuKeyboardOwner.Search
                                } else {
                                    MessageMenuKeyboardOwner.Composer
                                },
                            // A previous show request can outlive its zero inset.
                            restoreInFlight = menuIme.backdropBottom != null,
                        )
                    ) {
                        menuIme.composerWasEditing =
                            focus.focused &&
                            !focus.dismissInProgress
                        // Freeze the visible handoff geometry.
                        menuIme.backdropBottom =
                            captureMenuImeBackdrop(
                                displayedMenuImeBottom,
                                imeInsets.getBottom(density),
                            )
                        menuIme.backdropReturning = false
                        focusManager.clearFocus(force = true)
                        keyboardController?.hide()
                    }
                    openActionMenuId = presentationId
                } else if (openActionMenuId == presentationId) {
                    openActionMenuId = null
                }
            },
            onForwardMenuHandoff = {
                menuIme.policy.cancel()
                menuIme.releaseBackdrop()
                menuIme.composerWasEditing = false
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
            },
            onReplyPreviewClick = { messageNavigator.navigateToReplyTarget(it) },
            composerGate = rows.composerGate,
            // Only group events offer Wave. Plain rows need no edit or reply subscription.
            onWave =
                if (
                    rows.composerGate == ComposerGate.COMPOSER &&
                    MessageProjector.isGroupSystem(item.record) &&
                    controller.canWave()
                ) {
                    wave@{ accountIdHex, onAccepted ->
                        if (!controller.canWave()) return@wave
                        val npub = appState.resolveNpubForDisplay(accountIdHex)
                        if (!controller.canWave()) return@wave
                        if (npub.isBlank()) {
                            appState.present(R.string.send_failed)
                            return@wave
                        }
                        controller.send("👋 @$npub", onAccepted = {
                            onAccepted()
                            acceptedSendRevealedTranscript = true
                            barActions.revealSent()
                        })
                    }
                } else {
                    null
                },
            onBeforeBodyExpand = {
                bodyExpansionPosition.preserveReadingPositionOnExpansion(item)
            },
            onBeforeBodyCollapse = {
                bodyExpansionPosition.preserveReadingPositionOnCollapse(item)
            },
            collapseLongMessages = collapseLongMessages,
            ttsQuickTransportViewportLock = rows.ttsQuickTransportViewportLock,
            ttsSentenceLayoutSink = readAloudFollow.sentenceLayouts,
            onTtsSentenceSeek = { state -> readAloudFollow.onSentenceSeek(state) },
        )
    }
}

/** Check again when a previously enabled Wave is tapped after a change to the draft. */
private fun ConversationController.canWave() =
    canSendWithSeededMembership &&
        editingMessageId == null &&
        replyingTo == null
