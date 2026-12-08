package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.isDeviceRemovedCopy
import dev.ipf.whitenoise.android.state.mediaReferencesFor
import dev.ipf.whitenoise.android.ui.chats.ConversationSearchNavBar
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRunningBar
import dev.ipf.whitenoise.android.ui.conversation.agent.ConversationAgentActivity
import dev.ipf.whitenoise.android.ui.conversation.agent.addressed
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentCommandSets
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentComposerSelector
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentWaitingItems
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberComposerStopAction
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberWorkingAgentTurns
import dev.ipf.whitenoise.android.ui.conversation.composer.BlockedDmComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentSheetState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.DisbandedGroupComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.ExplainAboveComposer
import dev.ipf.whitenoise.android.ui.conversation.composer.FrozenGroupComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.RemovedMemberComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import dev.ipf.whitenoise.android.ui.conversation.composer.composerDraftOwnerKey
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberReplyReceivedEmoji
import dev.ipf.whitenoise.android.ui.group.BlockedLeaveComposerNotice
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor

private val ConversationTopInteractionClearance = 64.dp

/** The whole bottom chrome, whose top edge is where the timeline's resting tail gap ends. */
internal const val CONVERSATION_BOTTOM_BAR_TAG = "conversation.bottom_bar"

/** Renders the conversation action/composer surface from one generation-pinned state frame. */
@Composable
@Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod")
internal fun ConversationBottomBar(
    // Compact-height windows shrink the top bar, so the full-screen composer
    // reserves correspondingly less clearance below it.
    compactHeight: Boolean = false,
    // Opens the full-screen composer settings route owned by the conversation screen.
    onCustomizeComposer: (() -> Unit)? = null,
    onReviewAgentItem: (String) -> Unit = {},
    dictationControlsVisible: Boolean = true,
    dictationOriginVisible: Boolean = dictationControlsVisible,
    selectionMode: Boolean,
    selectionActionAvailability: BatchSelectionActionAvailability,
    selectionForwardBlockedReason: ForwardBlockedReason?,
    onCopySelection: () -> Unit,
    onForwardSelection: () -> Unit,
    onSaveSelection: () -> Unit,
    onReplySelection: () -> Unit,
    onInfoSelection: () -> Unit,
    onSelectionRouteOrigin: (MessageSelectionBarAction, Rect?) -> Unit = { _, _ -> },
    onDeleteSelection: () -> Unit,
    batchDeleteRetryState: BatchDeleteRetryState?,
    batchDeleteInFlight: Boolean,
    onRetryBatchDelete: () -> Unit,
    onDismissBatchDeleteFailure: () -> Unit,
    onCopyBatchDeleteReport: () -> Unit,
    searchOpen: Boolean,
    searchMatchCount: Int,
    searchActiveIndex: Int,
    searchScanStatus: ConversationSearchScanStatus,
    onPreviousSearchMatch: () -> Unit,
    onNextSearchMatch: () -> Unit,
    onRetrySearchScan: () -> Unit,
    hasError: Boolean,
    composerGate: ComposerGate,
    blockedDmUnblockInFlight: Boolean = false,
    onUnblockBlockedDm: () -> Unit = {},
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    // The chat's agents, which the composer's agent selector lists; null leaves the selector out.
    agentActivity: ConversationAgentActivity? = null,
    messageTextCopy: MessageTextCopy,
    onBack: () -> Unit,
    initialDraft: TextFieldValue,
    onDraftChange: (TextFieldValue, Boolean) -> Unit,
    composerTextState: ComposerTextState,
    composerAttachmentSheet: ComposerAttachmentSheetState,
    attachmentContent: (@Composable () -> Unit)? = null,
    hasPendingAttachments: Boolean = false,
    attachmentsPreparing: Boolean = false,
    onSendAttachments: ((String, (Boolean) -> Unit) -> Unit)? = null,
    onAfterSend: () -> Unit,
    onPickFromGallery: () -> Unit,
    onCaptureFromCamera: () -> Unit,
    onPickDocument: () -> Unit,
    onShareLocation: () -> Unit,
    onAttachmentRouteOrigin: (ComposerShortcut, Rect?) -> Unit = { _, _ -> },
    onShareUser: () -> Unit,
    onShareContact: () -> Unit,
    onCreatePoll: (() -> Unit)? = null,
    onOpenStickers: (() -> Unit)? = null,
    onSearchGifs: (() -> Unit)? = null,
    onBrowseEmojiSets: (() -> Unit)? = null,
    onOpenEmojiSettings: (() -> Unit)? = null,
    onPasteImageUris: (List<Uri>) -> Unit,
    voiceRecordingController: VoiceRecordingController,
    voiceReview: VoiceRecordingReview? = null,
    mentionCandidates: List<MentionComposer.Candidate>,
    mentionPickerEnabled: Boolean,
    autoFocusOnEnter: Boolean,
    autoFocusOnDraftRestore: Boolean,
    autoFocusConsumedState: MutableState<Boolean>,
    composerFocus: FocusRequester,
    onComposerFocusChanged: (Boolean) -> Unit,
    onComposerPreImeBack: () -> Unit,
    /** True while system Back is closing the keyboard, so the composer collapses in the same frame. */
    composerDismissInProgress: Boolean = false,
    preserveComposerEditingLayout: Boolean = false,
    onBottomInputChanged: () -> Unit,
    onKeyboardRestoreFromCustomInput: () -> Unit,
    onKeyboardRestoreFromCustomInputFailed: () -> Unit,
    recentEmojis: List<String>,
    onEmojiUsed: (String) -> Unit,
    onBottomChromeMeasured: (heightPx: Int) -> Unit,
    onTimelineComposerMeasured: (foregroundHeightPx: Int, compactHeightPx: Int) -> Unit = { _, _ -> },
) {
    val normalComposer = !selectionMode && !searchOpen && !hasError && composerGate == ComposerGate.COMPOSER
    val renderedInviteGroupIdHex = controller.group.groupIdHex
    val renderedInviteWelcomeMessageIdHex = controller.group.viaWelcomeMessageIdHex
    Box(
        Modifier
            .fillMaxWidth()
            .testTag(CONVERSATION_BOTTOM_BAR_TAG)
            .then(if (normalComposer) Modifier else Modifier.floatingDictationAnchor())
            .onSizeChanged { size -> onBottomChromeMeasured(size.height) },
    ) {
        when {
            selectionMode ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    batchDeleteRetryState?.let { retryState ->
                        BatchDeleteFailureNotice(
                            state = retryState,
                            retryInFlight = batchDeleteInFlight,
                            onRetry = onRetryBatchDelete,
                            onDismiss = onDismissBatchDeleteFailure,
                            onCopyReport = onCopyBatchDeleteReport,
                        )
                    }
                    MessageSelectionBottomBar(
                        onRouteOrigin = onSelectionRouteOrigin,
                        availability = selectionActionAvailability,
                        forwardBlockedReason = selectionForwardBlockedReason,
                        onCopy = onCopySelection,
                        onForward = onForwardSelection,
                        onSave = onSaveSelection,
                        onReply = onReplySelection,
                        onInfo = onInfoSelection,
                        onDelete = onDeleteSelection,
                    )
                }
            searchOpen ->
                ConversationSearchNavBar(
                    matchCount = searchMatchCount,
                    activeIndex = searchActiveIndex,
                    status = searchScanStatus,
                    onPrev = onPreviousSearchMatch,
                    onNext = onNextSearchMatch,
                    onRetryScan = onRetrySearchScan,
                )
            hasError -> Unit
            else ->
                when (composerGate) {
                    ComposerGate.PENDING ->
                        if (controller.inviteAcceptanceResolutionPending) {
                            InviteAcceptanceResolutionStatus(
                                state = controller.inviteAcceptanceResolutionState,
                                onRetry = {
                                    appState.launchMutation { controller.retryInviteAcceptanceAuthority() }
                                },
                            )
                        } else if (controller.showsBlockedLeave) {
                            BlockedLeaveComposerNotice(controller, appState)
                        } else {
                            Spacer(
                                Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .imePadding()
                                    .height(64.dp),
                            )
                        }
                    ComposerGate.NOTICE ->
                        RemovedMemberComposerNotice(
                            deviceRemoved = controller.group.isDeviceRemovedCopy(),
                        )
                    ComposerGate.BLOCKED ->
                        BlockedDmComposerNotice(
                            unblockInFlight = blockedDmUnblockInFlight,
                            onUnblock = onUnblockBlockedDm,
                        )
                    ComposerGate.FROZEN -> FrozenGroupComposerNotice()
                    ComposerGate.DISBANDED ->
                        DisbandedGroupComposerNotice(disbanded = controller.group.disbanded)
                    ComposerGate.INVITE ->
                        InviteDeclineGate(appState, controller, onDeclined = onBack) { onDecline ->
                            InvitationActions(
                                inviterName = controller.inviteAccount?.let { appState.chatMemberTitle(it) },
                                receivingAccount = inviteReceivingAccount(appState, controller),
                                mutationInFlight = controller.mutationInFlight,
                                onAccept = {
                                    appState.launchMutation {
                                        controller.acceptInvite(
                                            renderedGroupIdHex = renderedInviteGroupIdHex,
                                            renderedWelcomeMessageIdHex = renderedInviteWelcomeMessageIdHex,
                                        )
                                    }
                                },
                                onDecline = onDecline,
                            )
                        }
                    ComposerGate.COMPOSER -> {
                        val editingRecord =
                            controller.editingMessageId?.let { id ->
                                controller.timeline.firstOrNull { it.record.messageIdHex == id }?.record
                            }
                        val workingAgents = rememberWorkingAgentTurns(controller, appState)
                        Column(modifier = Modifier.fillMaxWidth()) {
                            AgentRunningBar(
                                waiting = rememberAgentWaitingItems(controller, appState),
                                working = workingAgents,
                                controller = controller,
                                agentActivity = agentActivity,
                                onReview = onReviewAgentItem,
                            )
                            ExplainAboveComposer {
                                ComposerBar(
                                    conversationEmoji =
                                        dev.ipf.whitenoise.android.ui
                                            .rememberConversationEmojiPicker(controller),
                                    replyingToEmoji =
                                        rememberReplyReceivedEmoji(
                                            controller.replyingTo?.messageIdHex,
                                            controller,
                                            appState,
                                        ),
                                    replyingTo = controller.replyingTo,
                                    ownerAccountIdHex = controller.boundAccountIdHex,
                                    replyingToMedia =
                                        controller.replyingTo
                                            ?.let(controller::mediaReferencesFor)
                                            .orEmpty(),
                                    replyingToDisplay =
                                        controller.replyingTo
                                            ?.let { controller.replyTargetPreview(it, messageTextCopy) },
                                    messageTextCopy = messageTextCopy,
                                    onCancelReply = { controller.replyingTo = null },
                                    onSend = { text, onAccepted ->
                                        appState.sendComposerText(controller, agentActivity, text, onAccepted)
                                    },
                                    onSendWithPresentation = { text, onAccepted ->
                                        appState.launchMutation {
                                            var acceptedId: String? = null
                                            appState.sendConversationText(
                                                controller = controller,
                                                text = agentActivity.addressed(controller, text),
                                                onPresentationAccepted = { acceptedId = it },
                                                onAccepted = { onAccepted(acceptedId) },
                                            )
                                        }
                                    },
                                    initialDraft = initialDraft,
                                    onDraftChange = onDraftChange,
                                    draftKey =
                                        composerDraftOwnerKey(
                                            controller.boundAccountRef,
                                            controller.group.groupIdHex,
                                        ),
                                    draftAccountRef = controller.boundAccountRef,
                                    draftGroupIdHex = controller.group.groupIdHex,
                                    textState = composerTextState,
                                    attachmentSheetState = composerAttachmentSheet,
                                    attachmentContent = attachmentContent,
                                    hasPendingAttachments = hasPendingAttachments,
                                    agentStop = rememberComposerStopAction(workingAgents, controller, appState),
                                    agentSelector = rememberAgentComposerSelector(appState, controller, agentActivity),
                                    attachmentsPreparing = attachmentsPreparing,
                                    onSendAttachments = onSendAttachments,
                                    editingMessageId = controller.editingMessageId,
                                    editingInitialText = editingRecord?.let { controller.displayedText(it) },
                                    onCancelEdit = controller::cancelMessageEdit,
                                    onAfterSend = onAfterSend,
                                    onPickFromGallery = onPickFromGallery,
                                    onCaptureFromCamera = onCaptureFromCamera,
                                    onPickDocument = onPickDocument,
                                    onShareLocation = onShareLocation,
                                    onAttachmentRouteOrigin = onAttachmentRouteOrigin,
                                    onShareUser = onShareUser,
                                    onShareContact = onShareContact,
                                    onCreatePoll = onCreatePoll,
                                    onOpenStickers = onOpenStickers,
                                    onSearchGifs = onSearchGifs,
                                    onBrowseEmojiSets = onBrowseEmojiSets,
                                    onOpenEmojiSettings = onOpenEmojiSettings,
                                    onPasteImageUris = onPasteImageUris,
                                    voiceRecordingController = voiceRecordingController,
                                    voiceReview = voiceReview,
                                    dictationController = appState.conversationDictation,
                                    dictationAccountRef = controller.boundAccountRef,
                                    dictationGroupIdHex = controller.group.groupIdHex,
                                    dictationControlsVisible = dictationControlsVisible,
                                    dictationOriginVisible = dictationOriginVisible,
                                    appState = appState,
                                    onCustomizeToolbar = onCustomizeComposer,
                                    mentionCandidates = mentionCandidates,
                                    mentionPickerEnabled = mentionPickerEnabled,
                                    agentCommands = rememberAgentCommandSets(controller),
                                    autoFocusOnEnter = autoFocusOnEnter,
                                    autoFocusOnDraftRestore = autoFocusOnDraftRestore,
                                    autoFocusConsumedState = autoFocusConsumedState,
                                    enterKeyBehavior = appState.enterKeyBehavior,
                                    composerFocus = composerFocus,
                                    onComposerFocusChanged = onComposerFocusChanged,
                                    onComposerPreImeBack = onComposerPreImeBack,
                                    composerDismissInProgress = composerDismissInProgress,
                                    preserveComposerEditingLayout = preserveComposerEditingLayout,
                                    onBottomInputChanged = onBottomInputChanged,
                                    onTimelineComposerMeasured = onTimelineComposerMeasured,
                                    onKeyboardRestoreFromCustomInput = onKeyboardRestoreFromCustomInput,
                                    onKeyboardRestoreFromCustomInputFailed = onKeyboardRestoreFromCustomInputFailed,
                                    recentEmojis = recentEmojis,
                                    onEmojiUsed = onEmojiUsed,
                                    topInteractionClearance =
                                        if (compactHeight) {
                                            compactTopClearanceFor(LocalDensity.current.fontScale)
                                        } else {
                                            ConversationTopInteractionClearance
                                        },
                                )
                            }
                        }
                    }
                }
        }
    }
}

/** Sends typed composer text, with the mention of the agent picked in the composer's agent menu when one applies. */
private fun WhiteNoiseAppState.sendComposerText(
    controller: ConversationController,
    agentActivity: ConversationAgentActivity?,
    text: String,
    onAccepted: () -> Unit,
) {
    val addressed = agentActivity.addressed(controller, text)
    launchMutation { sendConversationText(controller, addressed, onAccepted = onAccepted) }
}
