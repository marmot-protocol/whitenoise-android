package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerThumbnailHost
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageMenuKeyboardOwner
import dev.ipf.whitenoise.android.ui.group.isCurrentGroupMutationOwner

private val MEMBERSHIP_FRAME_EVENT_TYPES = setOf("member_added", "member_removed")

/** One transcript row: the message, its gestures and its selection, inside the media viewer's thumbnail host. */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
@NonRestartableComposable
internal fun ConversationTimelineItem(
    index: Int,
    item: TimelineMessage,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    rows: ConversationTimelineRowInputs,
) {
    val navigationState = rows.navigationState
    val timelineViewport = rows.timelineViewport
    val renderedTimelineNewestFirst = rows.renderedTimelineNewestFirst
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
    val selectableMessages = rows.selectableMessages
    val batchDeleteInFlight by rows.batchDeleteStates.inFlight
    val batchDeleteRetryState by rows.batchDeleteStates.retryState
    val selectedMessages = rows.selectedMessages
    val currentSelectableMessages by rows.currentSelectableMessagesState
    val messageDragSelection = rows.messageDragSelection
    val currentMessageDragSelection by rows.currentMessageDragSelectionState
    val quickReactionEmojis by rows.quickReactionEmojisState
    val recentEmojiRecentsOwner = rows.recentEmojis
    val focus = rows.focus
    val scrollCoordinator = focus.scrollCoordinator
    val menuIme = focus.menuIme
    val displayedMenuImeBottom = rows.displayedMenuImeBottom
    val imeInsets = rows.imeInsets
    val density = rows.density
    val focusManager = rows.focusManager
    val keyboardController = rows.keyboardController
    val messageNavigator = rows.messageNavigator
    val composerGate = rows.composerGate
    var acceptedSendRevealedTranscript by rows.acceptedSendRevealedTranscriptState
    val bodyExpansionPosition = rows.bodyExpansionPosition
    val collapseLongMessages = rows.collapseLongMessages
    val ttsQuickTransportViewportLock = rows.ttsQuickTransportViewportLock
    val actions = rows.actions
    val barActions = rows.barActions

    fun canWave(): Boolean =
        controller.canSendMessages &&
            controller.editingMessageId == null &&
            controller.replyingTo == null
    val messageId = item.record.messageIdHex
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
        enabled =
            controller.isCurrentGroupMutationOwner(
                appState,
                sendMotionRuntime,
            ),
    ) {
        TimelineRow(
            modifier =
                Modifier
                    .timelineReadingExposure(timelineViewport)
                    .conversationTailEntranceMotion(
                        tailEntrance,
                        item.presentationId,
                        claimedSendPresentation,
                    ).then(membershipFrameModifier),
            item = item,
            reactionViewport = reactionViewport,
            senderGapMeasurements = timelineViewport.senderGapMeasurements,
            // The next row in the newest-first list is the older neighbor.
            older = renderedTimelineNewestFirst.getOrNull(index + 1),
            newer = renderedTimelineNewestFirst.getOrNull(index - 1),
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
                messageId in selectableMessages &&
                    batchDeleteRetryState == null &&
                    !batchDeleteInFlight,
            selected = selectedMessages.containsKey(messageId),
            onToggleSelection = {
                if (batchDeleteRetryState == null && !batchDeleteInFlight) {
                    if (selectedMessages.containsKey(messageId)) {
                        selectedMessages.remove(messageId)
                    } else {
                        currentSelectableMessages[messageId]?.let { selectable ->
                            selectedMessages[messageId] = selectable
                        }
                    }
                }
            },
            rangeDragActive =
                messageDragSelection.dragAnchorTimelineId == item.presentationId,
            onDragSelectionStart = { pointerWindowY ->
                openActionMenuId = null
                actions.clearSelectedText()
                readAloudFollow.suspendForDirectDrag()
                scrollCoordinator.onUserGestureStarted(barActions.scrollAnchor())
                controller.onOlderPagingGestureStarted()
                messageDragSelection.startMessageDrag(
                    timelineId = item.presentationId,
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
            recentEmojis = recentEmojiRecentsOwner.recents,
            onEmojiUsed = { recentEmojiRecentsOwner.onEmojiUsed(it) },
            isActionMenuOpen = openActionMenuId == item.presentationId,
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
                    openActionMenuId = item.presentationId
                } else if (openActionMenuId == item.presentationId) {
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
            onQuickReactionsSave = { actions.saveQuickReactions(it) },
            onReplyPreviewClick = { messageNavigator.navigateToReplyTarget(it) },
            composerGate = composerGate,
            onWave =
                if (composerGate == ComposerGate.COMPOSER && canWave()) {
                    wave@{ accountIdHex, onAccepted ->
                        if (!canWave()) {
                            return@wave
                        }
                        val npub = appState.npubForDisplay(accountIdHex)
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
            ttsQuickTransportViewportLock = ttsQuickTransportViewportLock,
            ttsSentenceLayoutSink = readAloudFollow.sentenceLayouts,
            onTtsSentenceSeek = { state -> readAloudFollow.onSentenceSeek(state) },
        )
    }
}
