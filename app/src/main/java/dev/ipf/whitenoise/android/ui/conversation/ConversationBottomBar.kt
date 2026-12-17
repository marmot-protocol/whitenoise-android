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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.MentionComposer
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ComposerAgentPrompt
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.acceptInvite
import dev.ipf.whitenoise.android.state.isDeviceRemovedCopy
import dev.ipf.whitenoise.android.state.mediaReferencesFor
import dev.ipf.whitenoise.android.state.sendConversationText
import dev.ipf.whitenoise.android.ui.chats.ConversationSearchNavBar
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAttachmentLimit
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerWithAgentFiles
import dev.ipf.whitenoise.android.ui.conversation.agent.ConversationAgentActivity
import dev.ipf.whitenoise.android.ui.conversation.agent.ProvideConversationAgentSessions
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberAgentCommandSets
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberComposerAgentChrome
import dev.ipf.whitenoise.android.ui.conversation.composer.BlockedDmComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentSend
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentSheetState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerSecretWarningHost
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.conversation.composer.FrozenGroupComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.RemovedMemberComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.TerminalGroupComposerNotice
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import dev.ipf.whitenoise.android.ui.conversation.composer.composerDraftOwnerKey
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerSecretGuard
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberReplyReceivedEmoji
import dev.ipf.whitenoise.android.ui.group.BlockedLeaveComposerNotice
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor
import dev.ipf.whitenoise.android.ui.rememberConversationEmojiPicker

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
    attachmentContent: (@Composable (List<AgentAttachmentLimit>) -> Unit)? = null,
    composerAttachments: ConversationComposerAttachments,
    attachmentsPreparing: Boolean = false,
    onSendAttachments: ComposerAttachmentSend? = null,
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
                    ComposerGate.PENDING -> ConversationPendingBottomSlot(controller, appState)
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
                        TerminalGroupComposerNotice(controller)
                    ComposerGate.INVITE ->
                        ConversationInviteActions(
                            appState = appState,
                            controller = controller,
                            onAccept = {
                                appState.launchMutation {
                                    controller.acceptInvite(
                                        renderedGroupIdHex = renderedInviteGroupIdHex,
                                        renderedWelcomeMessageIdHex = renderedInviteWelcomeMessageIdHex,
                                    )
                                }
                            },
                            onBack = onBack,
                        )
                    ComposerGate.COMPOSER ->
                        ProvideConversationAgentSessions(agentActivity) {
                            val editingRecord = bindEditEntry(controller, composerTextState, composerFocus)
                            val agentChrome =
                                rememberComposerAgentChrome(
                                    controller,
                                    agentActivity,
                                    composerTextState,
                                    composerAttachments,
                                    onReviewAgentItem,
                                )
                            val draftKey =
                                composerDraftOwnerKey(controller.boundAccountRef, controller.group.groupIdHex)
                            val secretGuard =
                                rememberComposerSecretGuard(
                                    ownerKey = draftKey,
                                    textState = composerTextState,
                                    isEditing = { controller.editingMessageId != null },
                                    onDraftChange = onDraftChange,
                                )
                            Column(modifier = Modifier.fillMaxWidth()) {
                                agentChrome.status()
                                ComposerSecretWarningHost(secretGuard, composerTextState)
                                ComposerWithAgentFiles(
                                    controller,
                                    agentActivity,
                                    composerAttachments.hasPending,
                                ) { slot, limits ->
                                    ComposerBar(
                                        conversationEmoji = rememberConversationEmojiPicker(controller),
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
                                        onSend =
                                            secretGuard.wrapSend { text, onAccepted ->
                                                appState.sendTypedText(controller, text, onAccepted)
                                            },
                                        onSendWithPresentation =
                                            secretGuard.wrapComposerSend { prompt, onAccepted ->
                                                appState.sendTypedTextWithPresentation(controller, prompt, onAccepted)
                                            },
                                        agentModelGate = agentChrome.modelGate,
                                        initialDraft = initialDraft,
                                        onDraftChange = onDraftChange,
                                        draftKey = draftKey,
                                        draftAccountRef = controller.boundAccountRef,
                                        draftGroupIdHex = controller.group.groupIdHex,
                                        textState = composerTextState,
                                        attachmentSheetState = composerAttachmentSheet,
                                        attachmentContent = attachmentContent?.let { { it(limits) } },
                                        hasPendingAttachments = composerAttachments.hasPending,
                                        agentStop = agentChrome.stop,
                                        agentSelector = slot,
                                        attachmentsPreparing = attachmentsPreparing,
                                        onSendAttachments = secretGuard.wrapSendAttachments(onSendAttachments),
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

/** Renders the pending-group bottom slot (invite resolution, blocked leave, or reserved clearance). */
@Composable
@Suppress("FunctionNaming")
private fun ConversationPendingBottomSlot(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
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
}

/** Finds the selected edit in the current timeline for the composer preview. */
private fun ConversationController.composerEditingRecord(): AppMessageRecordFfi? {
    val id = editingMessageId ?: return null
    return timeline.firstOrNull { it.record.messageIdHex == id }?.record
}

/** Sends typed composer text; group agent addressing is applied authoritatively inside [sendConversationText]. */
private fun WhiteNoiseAppState.sendTypedText(
    controller: ConversationController,
    text: String,
    onAccepted: () -> Unit,
) {
    launchMutation { sendConversationText(controller, text, allowAgentFollowUp = true, onAccepted = onAccepted) }
}

/** Sends typed composer text and reports the accepted presentation ID for send-flight motion. */
private fun WhiteNoiseAppState.sendTypedTextWithPresentation(
    controller: ConversationController,
    prompt: ComposerAgentPrompt,
    onAccepted: (String?) -> Unit,
) {
    launchMutation {
        var acceptedId: String? = null
        sendConversationText(
            controller = controller,
            text = prompt.text,
            composerPrompt = prompt,
            onPresentationAccepted = { acceptedId = it },
            allowAgentFollowUp = true,
            onAccepted = { onAccepted(acceptedId) },
        )
    }
}

/** Prefill on tap. Only a keyboard held by the menu needs an immediate restore request. */
@Composable
private fun bindEditEntry(
    controller: ConversationController,
    textState: ComposerTextState,
    focus: FocusRequester,
): AppMessageRecordFfi? {
    val motion = LocalComposerEditMotion.current ?: return controller.composerEditingRecord()
    val keyboard = LocalSoftwareKeyboardController.current
    val keyboardHeld = LocalConversationHeldImeBottom.current != null
    DisposableEffect(motion, controller, textState, focus, keyboard, keyboardHeld) {
        val enter: () -> Unit = {
            controller.composerEditingRecord()?.let { record ->
                textState.beginEdit(record.messageIdHex, controller.displayedText(record))
                // Without a hold, ComposerBar requests focus as soon as the prefill is applied.
                // Focusing here starts an input connection against the old draft, then restarts it.
                if (keyboardHeld && runCatching { focus.requestFocus() }.getOrDefault(false)) {
                    keyboard?.show()
                    textState.focusRequestedForEdit = true
                }
            }
        }
        motion.onEditStarted = enter
        onDispose {
            if (motion.onEditStarted === enter) motion.onEditStarted = null
        }
    }
    return controller.composerEditingRecord()
}
