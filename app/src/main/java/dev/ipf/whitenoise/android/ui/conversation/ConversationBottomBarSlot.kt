package dev.ipf.whitenoise.android.ui.conversation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentsFor
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement
import dev.ipf.whitenoise.android.ui.conversation.composer.conversationDictationDraftWriter
import dev.ipf.whitenoise.android.ui.conversation.media.LocalPickMediaDomains
import dev.ipf.whitenoise.android.ui.conversation.media.aggregateMessageAttachmentSaveSummaries
import dev.ipf.whitenoise.android.ui.conversation.media.newPendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.presentAttachmentSaveOutcome
import dev.ipf.whitenoise.android.ui.conversation.media.saveMessageMediaAttachments

/**
 * The conversation scaffold's bottom bar: the composer, or the selection or search bar in its place, inside the
 * frame that holds the keyboard inset. [ConversationScreen] owns every state this reads and writes.
 */
@Composable
@Suppress("CyclomaticComplexMethod", "FunctionNaming", "LongMethod", "LongParameterList")
internal fun ConversationBottomBarSlot(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    context: Context,
    batch: ConversationBatchSelection,
    search: ConversationBarSearch,
    chrome: ConversationBarChrome,
    focus: ConversationComposerFocus,
    input: ConversationComposerInput,
    attachments: ConversationComposerAttachments,
    routes: ConversationComposerRoutes,
    actions: ConversationBarActions,
) {
    ConversationBottomBarFrame(
        chrome.routeMorph,
        chrome.density.heldImeBottomDp(chrome.presentedImeBottom),
        chrome.translator,
    ) {
        ConversationBottomBar(
            onReviewAgentItem = actions::reviewAgentItem,
            onOpenAgentThread = input.agentActivity::showThread,
            onCustomizeComposer = {
                chrome.settingsMotion.launchFromComposer(
                    captureMenuImeBackdrop(chrome.displayedMenuImeBottom, chrome.imeInsets.getBottom(chrome.density)),
                )
                chrome.keyboardController?.hide()
                chrome.showComposerSettings = true
            },
            compactHeight = chrome.compactHeight,
            dictationControlsVisible = chrome.dictationControlsVisible,
            dictationOriginVisible = chrome.dictationOriginVisible,
            selectionMode = batch.selectionMode,
            selectionActionAvailability =
                batch.ui.actionAvailability.let { availability ->
                    if (batch.deleteInFlight) {
                        BatchSelectionActionAvailability.None
                    } else {
                        availability.copy(
                            canSave = availability.canSave && !batch.attachmentSaveInFlight,
                            canDelete = availability.canDelete && batch.deleteRetryState == null,
                        )
                    }
                },
            selectionForwardBlockedReason = batch.ui.forwardBlockedReason,
            onCopySelection = {
                if (batch.ui.copyText.isNotBlank()) {
                    if (batch.clipboard.copy(batch.ui.copyText)) batch.selectedMessages.clear()
                }
            },
            onSelectionRouteOrigin = { action, origin ->
                when (action) {
                    MessageSelectionBarAction.Forward -> batch.forwardOrigin = origin
                    MessageSelectionBarAction.Info -> batch.infoOrigin = origin
                    else -> Unit
                }
            },
            onForwardSelection = {
                if (batch.ui.forwardPayloads.isNotEmpty()) {
                    batch.forwardSnapshot = batch.ui.forwardPayloads
                }
            },
            onSaveSelection = {
                if (batch.ui.actionAvailability.canSave && !batch.attachmentSaveInFlight) {
                    batch.attachmentSaveInFlight = true
                    val selections = orderedBatchSelections(batch.selectedMessages.values)
                    batch.selectedMessages.clear()
                    appState.launchMutation {
                        try {
                            val summary =
                                aggregateMessageAttachmentSaveSummaries(
                                    selections.map { selection ->
                                        val record = selection.record
                                        saveMessageMediaAttachments(
                                            context = context,
                                            controller = controller,
                                            messageIdHex = record.messageIdHex,
                                            attachments = controller.attachmentsFor(record),
                                            mine = controller.isMessageMine(record),
                                            documentSaveFallback = batch.documentSaveFallback,
                                        )
                                    },
                                )
                            appState.presentAttachmentSaveOutcome(
                                context = context,
                                summary = summary,
                                conversation =
                                    controller.boundAccountRef?.let { accountRef ->
                                        ConversationNoticeDestination(
                                            accountRef,
                                            controller.group.groupIdHex,
                                        )
                                    },
                            )
                        } finally {
                            batch.attachmentSaveInFlight = false
                        }
                    }
                }
            },
            onReplySelection = {
                batch.ui.selections.singleOrNull()?.let { selection ->
                    controller.replyingTo = selection.record
                    batch.selectedMessages.clear()
                }
            },
            onInfoSelection = {
                batch.infoSelection = batch.ui.selections.singleOrNull()
            },
            onDeleteSelection = { batch.showDeleteConfirm = true },
            batchDeleteRetryState = batch.deleteRetryState,
            batchDeleteInFlight = batch.deleteInFlight,
            onRetryBatchDelete = {
                batch.deleteRetryState?.let { retryState ->
                    actions.deleteBatch(retryState.failedAttempts, retryState)
                }
            },
            onDismissBatchDeleteFailure = {
                if (!batch.deleteInFlight) {
                    batch.deleteRetryState = null
                    batch.selectedMessages.clear()
                }
            },
            onCopyBatchDeleteReport = {
                batch.deleteRetryState?.let { retryState ->
                    batch.clipboard.copy(batchDeleteDiagnosticReport(retryState))
                }
            },
            searchOpen = search.navigationState.searchOpen,
            searchMatchCount = search.matches.matchIds.size,
            searchActiveIndex = search.matches.activeIndex,
            searchScanStatus = search.matches.scanStatus,
            onPreviousSearchMatch = { actions.stepSearchMatch(false) },
            onNextSearchMatch = { actions.stepSearchMatch(true) },
            onRetrySearchScan = { search.navigationState.historySearchRetryGeneration += 1 },
            hasError =
                search.loadFailurePlacement == LoadFailurePlacement.FullScreen ||
                    search.navigationState.initialTimelineBackfillNoProgress ||
                    search.transcriptPresentationNeedsRetry,
            composerGate = input.presentation.gate,
            blockedDmUnblockInFlight = input.presentation.unblockInFlight.value,
            onUnblockBlockedDm = input.presentation.unblock,
            controller = controller,
            appState = appState,
            agentActivity = input.agentActivity,
            messageTextCopy = input.messageTextCopy,
            onBack = input.exitConversation,
            initialDraft = input.restoredDraftSnapshot?.textFieldValue ?: TextFieldValue(""),
            onDraftChange =
                conversationDictationDraftWriter(
                    dictation = appState.conversationDictation,
                    accountRef = input.draftAccountRef,
                    groupIdHex = controller.group.groupIdHex,
                    presentationRevision = input.dictationRevision,
                    write = { value, textChanged ->
                        // A local edit is not a newly restored navigation-entry draft.
                        input.autoFocusConsumed.value = true
                        appState.setDraft(input.draftAccountRef, controller.group.groupIdHex, value, textChanged)
                    },
                ),
            composerTextState = input.textState,
            composerAttachmentSheet = attachments.sheet,
            hasPendingAttachments =
                attachments.mediaSlots.isNotEmpty() ||
                    attachments.documentUris.isNotEmpty() ||
                    attachments.imageDropImporting,
            attachmentsPreparing = attachments.draftState.isPreparing || attachments.imageDropImporting,
            attachmentContent =
                if (attachments.mediaSlots.size + attachments.documentUris.size > 0 ||
                    attachments.collectionPanels != null
                ) {
                    {
                        attachments.collectionPanels?.invoke()
                        if (attachments.mediaSlots.size + attachments.documentUris.size > 0) {
                            CompositionLocalProvider(
                                LocalPickMediaDomains provides
                                    controller::outgoingMediaTrustDomain,
                            ) {
                                dev.ipf.whitenoise.android.ui.conversation.media.ComposerAttachmentShelf(
                                    mediaSlots = attachments.mediaSlots,
                                    documentUris = attachments.documentUris,
                                    enabled = !attachments.sendClaim.isHeld,
                                    prepared = attachments.draftState.preparedPreviews(),
                                    preparing = attachments.draftState.isPreparing,
                                    preparedDocuments = attachments.draftState.preparedDocuments,
                                    pdfChoices = attachments.sender.pdfChoices,
                                    onOpenDocument = { uri ->
                                        if (!attachments.sendClaim.isHeld && !attachments.draftState.isPreparing) {
                                            attachments.draftState.preparedDocuments[uri]?.let { prepared ->
                                                attachments.stagedDocument =
                                                    dev.ipf.whitenoise.android.ui.conversation.media
                                                        .ComposerDocumentSelection(uri, prepared)
                                            }
                                        }
                                    },
                                    onPreview = { if (!attachments.sendClaim.isHeld) attachments.previewIndex = it },
                                    onRemoveMedia = { slot ->
                                        if (!attachments.sendClaim.isHeld) {
                                            attachments.draftState.releasePreparedPhoto(slot.id)
                                            attachments.mediaSlots =
                                                attachments.mediaSlots.filterNot { it.id == slot.id }
                                        }
                                    },
                                    onRemoveDocument = { index ->
                                        if (!attachments.sendClaim.isHeld) {
                                            attachments.documentUris =
                                                removeStagedDocumentAt(
                                                    attachments.documentUris,
                                                    index,
                                                    attachments.draftState::releasePreparedDocument,
                                                )
                                            if (attachments.stagedDocument?.uri !in attachments.documentUris) {
                                                attachments.stagedDocument = null
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                } else {
                    null
                },
            onSendAttachments = { caption, onResult ->
                actions.confirmAndSend(
                    caption,
                    onResult,
                    input.textState.captureCaptionSettlement(),
                )
            },
            onAfterSend = {
                input.acceptedSendRevealedTranscript = true
                actions.revealSent()
            },
            onPickFromGallery = {
                routes.imagePicker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                )
            },
            onCaptureFromCamera = {
                val granted =
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                if (granted) {
                    routes.launchCamera()
                } else {
                    routes.cameraPermission.launch(Manifest.permission.CAMERA)
                }
            },
            onPickDocument = {
                routes.documentPicker.launch(arrayOf("*/*"))
            },
            onAttachmentRouteOrigin = { _, origin -> routes.origin = origin },
            onShareLocation = {
                if (actions.hasLocationPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    actions.hasLocationPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                ) {
                    routes.locationPickerOpen = true
                } else {
                    routes.locationPermission.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        ),
                    )
                }
            },
            onShareUser = { routes.shareUserPickerOpen = true },
            onShareContact = {
                routes.contactPicker.launch(Unit)
            },
            onCreatePoll = controller.createPollAction { routes.pollCreateOpen = true },
            onOpenStickers = controller.stickerSheetAction { routes.stickerSheetOpen = true },
            // Installed sets belong to the active account, which also owns the picker's library.
            onBrowseEmojiSets =
                if (input.draftAccountRef != null && input.draftAccountRef == appState.activeAccountRef) {
                    { routes.emojiLibraryPages = listOf(ConversationEmojiLibraryPage.Sets) }
                } else {
                    null
                },
            onSearchGifs =
                rememberConversationGiphyPicker(
                    controller,
                    attachments.origin,
                    composerGate = input.presentation.gate,
                    presentationAvailable = !input.transcriptRoutedAway && !input.freezeRoutePresentation,
                    onAccepted = actions::revealSent,
                ),
            onOpenEmojiSettings =
                if (input.draftAccountRef != null && input.draftAccountRef == appState.activeAccountRef) {
                    { routes.emojiLibraryPages = listOf(ConversationEmojiLibraryPage.Settings) }
                } else {
                    null
                },
            onPasteImageUris = { uris ->
                attachments.imageDropImport.import(
                    uris = uris,
                    maxItems = MEDIA_PICKER_MAX_ITEMS,
                    stagedCount = { attachments.mediaSlots.size + attachments.documentUris.size },
                    isCurrent = {
                        attachments.ownerCurrent() && !appState.signOutInProgress && !appState.wipeInProgress
                    },
                ) { (admission, localUris, unreadableCount) ->
                    val unreadable = unreadableCount > 0
                    // One notice carries both outcomes, since a second notice would replace the first.
                    if (admission.droppedCount > 0) {
                        val detail =
                            AppText.Resource(R.string.toast_couldnt_decode_image).takeIf { unreadable }
                        appState.presentAdmission(context, admission, detail, unreadableCount)
                    } else if (unreadable) {
                        appState.present(R.string.toast_couldnt_decode_image, copyable = true)
                    }
                    if (localUris.isNotEmpty()) {
                        attachments.mediaSlots = attachments.mediaSlots + localUris.map(::newPendingMediaSlot)
                    }
                }
            },
            voiceRecordingController = input.voiceCapture.recorder,
            voiceReview = input.voiceCapture.review,
            mentionCandidates = input.mentionPicker.candidates,
            mentionPickerEnabled = input.mentionPicker.enabled,
            autoFocusOnEnter = input.justCreated && !input.freezeRoutePresentation,
            autoFocusOnDraftRestore =
                shouldAutoFocusComposerOnDraftRestore(
                    snapshot = input.restoredDraftSnapshot,
                    dictationRevisionOnEntry = input.dictationRevisionOnEntry,
                    currentDictationRevision = input.dictationRevision,
                ) &&
                    !input.freezeRoutePresentation,
            autoFocusConsumedState = input.autoFocusConsumed,
            preserveComposerEditingLayout = focus.menuIme.preservesComposerEditingLayout,
            composerFocus = focus.requester,
            onComposerFocusChanged = { focused ->
                if (focused) focus.dismissInProgress = false
                if (focused && !focus.focused && !focus.imeIsOpen) {
                    focus.imeTransitionBookmark = focus.scrollCoordinator.bookmark(actions.scrollAnchor())
                } else if (!focused && !focus.imeIsOpen) {
                    focus.imeTransitionBookmark = null
                }
                focus.focused = focused
            },
            onComposerPreImeBack = {
                if (focus.dismissInProgress) {
                    input.exitConversation()
                } else {
                    focus.dismissInProgress = true
                    chrome.keyboardController?.hide()
                }
            },
            composerDismissInProgress = focus.dismissInProgress,
            onBottomInputChanged = { chrome.bottomInsetState.bottomInputRevision.longValue++ },
            onKeyboardRestoreFromCustomInput = { focus.suppressNextImeOpenReanchor.set(true) },
            onKeyboardRestoreFromCustomInputFailed = { focus.suppressNextImeOpenReanchor.set(false) },
            recentEmojis = input.recentEmojis.recents,
            onEmojiUsed = { input.recentEmojis.onEmojiUsed(it) },
            onTimelineComposerMeasured = chrome.timelineViewport::onComposerMeasured,
            onBottomChromeMeasured = { heightPx ->
                chrome.timelineViewport.onBottomChromeMeasured(heightPx)
                chrome.bottomChromeHeightObserver.onMeasured(heightPx)
            },
        )
    }
}
