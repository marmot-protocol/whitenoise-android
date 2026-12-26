package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.editor.DraftBackedPhoto
import dev.ipf.whitenoise.android.media.editor.PhotoDraftStageResult
import dev.ipf.whitenoise.android.media.editor.hasInlineBody
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Cancels in-flight preparations for picks no longer retained on the shelf or when no account owns it. */
internal fun ConversationMediaDraftState.cancelUnretainedPreparations(accountRef: String?) {
    if (accountRef == null) {
        preparations.cancelAll()
    } else {
        val retained =
            currentSlots.mapTo(HashSet()) { it.id } +
                currentDocumentUris.map { documentAttachmentId(accountRef, it) }
        preparations.cancelExcept(retained)
    }
}

/** Launches per-item cancellable jobs for every missing slot and document without holding [preparationMutex]. */
internal fun ConversationMediaDraftState.launchMissingPreparations() {
    val owner = documentOwnerFence.current() ?: return
    val removalFence = documentRemovalFence
    val trackedSlotIds = backedPhotos.keys + preparedPhotos.keys + nonEditableDescriptions.keys
    currentSlots.forEach { slot ->
        if (slot.id !in trackedSlotIds && !preparations.isActiveOrFailed(slot.id)) {
            preparations.launch(slot.id, isDocument = false) { prep ->
                preparePhotoSlot(slot, prep)
            }
        }
    }
    // Saved document grants may still work; restore their native ownership before staging.
    if (!hasRestoredDraft) return
    val currentUris = currentDocumentUris.map(Uri::toString)
    currentDocumentUris.forEach { uri ->
        val documentId = documentAttachmentId(owner.accountRef, uri)
        if (
            uri !in preparedDocuments &&
            !preparations.isActiveOrFailed(documentId) &&
            removalFence.canPublish(uri.toString(), currentUris)
        ) {
            preparations.launch(documentId, isDocument = true) { prep ->
                prepareDocumentUri(uri, documentId, owner, removalFence, prep)
            }
        }
    }
}

/** Stages one shelf photo or video without holding [preparationMutex] across untrusted provider reads. */
@Suppress("ReturnCount") // Precondition, MIME timeout, and video paths are distinct short exits.
internal suspend fun ConversationMediaDraftState.preparePhotoSlot(
    slot: PendingMediaSlot,
    prep: DraftPreparationContext = DraftPreparationContext.Direct,
) {
    val slotId = slot.id
    if (slotId in nonEditableDescriptions) return
    if (preparedPhotos[slotId]?.attachment?.hasInlineBody() == false) return clearRequestedEditor(slotId)
    val accountRef = currentAccountRef ?: return
    if (!canPreparePhoto(slot, accountRef)) return
    backedPhotos[slotId]?.let { return openPhotoEditor(slot, accountRef, it) }
    val occurrence = legacyOccurrenceIndex(currentSlots, slot)
    val mimeRead =
        prep.withReadPermit {
            runBoundedProviderRead(providerReadTimeoutMs, authority = slot.uri.authority) {
                safeGetType(context.contentResolver, slot.uri)
            }
        }
    val mime =
        when (mimeRead) {
            ProviderReadResult.TimedOut,
            ProviderReadResult.Saturated,
            -> return failTimedOutVisual(slot, accountRef, isVideo = false)
            is ProviderReadResult.Completed -> mimeRead.value
        }
    if (!canPreparePhoto(slot, accountRef)) return
    if (mime.startsWith("video/", ignoreCase = true)) {
        stageVisualAttachmentSlot(slot, accountRef, isVideo = true, prep)
        clearRequestedEditor(slotId)
    } else {
        stagePhotoSlot(slot, accountRef, occurrence, prep)
    }
}

/** Stages a non-video photo through [PhotoDraftStager] and handles editor open, fallback, or timeout. */
private suspend fun ConversationMediaDraftState.stagePhotoSlot(
    slot: PendingMediaSlot,
    accountRef: String,
    occurrence: Int?,
    prep: DraftPreparationContext,
) {
    var openedPhoto: DraftBackedPhoto? = null
    var reservation: CommitByteReservation? = null
    val staged =
        try {
            stager.stage(
                slot.uri,
                slot.id,
                accountRef,
                groupIdHex,
                appState.mediaQuality,
                occurrence,
                canCommit = { canCommitVisualAttachment(slot, accountRef) },
                onLockedResult = { result -> openedPhoto = handleLockedStageResult(slot, accountRef, result) },
                beforeCommit = prep::awaitCommitTurn,
                readGate = prep.photoSourceGate { reservation = it },
            )
        } finally {
            // The source bytes stay counted until the photo committed or failed, never just until its read ended.
            reservation?.release()
        }
    when (staged) {
        is PhotoDraftStageResult.Success -> openedPhoto?.let { openPhotoEditor(slot, accountRef, it) }
        is PhotoDraftStageResult.NotEditable ->
            if (canPreparePhoto(slot, accountRef)) {
                stageVisualAttachmentSlot(slot, accountRef, isVideo = false, prep)
            }
        is PhotoDraftStageResult.PreparedOnly -> Unit
        PhotoDraftStageResult.SourceTimedOut -> failTimedOutVisual(slot, accountRef, isVideo = false)
        PhotoDraftStageResult.DraftUnavailable,
        PhotoDraftStageResult.SourceUnavailable,
        -> {
            if (canPreparePhoto(slot, accountRef)) {
                stageVisualAttachmentSlot(slot, accountRef, isVideo = false, prep)
                showUnavailableIfRequested(slot.id)
            }
        }
    }
}

/** Applies the in-lock portion of a photo staging result without performing provider I/O under the mutex. */
private suspend fun ConversationMediaDraftState.handleLockedStageResult(
    slot: PendingMediaSlot,
    accountRef: String,
    result: PhotoDraftStageResult,
): DraftBackedPhoto? =
    when (result) {
        is PhotoDraftStageResult.Success -> handleStagedPhoto(slot, accountRef, result.photo)
        is PhotoDraftStageResult.NotEditable -> {
            if (canPreparePhoto(slot, accountRef)) markNotEditable(slot.id, result)
            null
        }
        is PhotoDraftStageResult.PreparedOnly -> {
            publishPreparedVisual(slot, accountRef, result.photo, sourceUnavailable = true)
            null
        }
        PhotoDraftStageResult.SourceTimedOut,
        PhotoDraftStageResult.DraftUnavailable,
        PhotoDraftStageResult.SourceUnavailable,
        -> null
    }

/** Marks a timed-out photo or video failed and shows a conversation-scoped notice while still staged. */
private fun ConversationMediaDraftState.failTimedOutVisual(
    slot: PendingMediaSlot,
    accountRef: String,
    isVideo: Boolean,
) {
    preparations.markFailed(slot.id, timedOutUri = slot.uri)
    clearRequestedEditor(slot.id)
    if (canPreparePhoto(slot, accountRef)) {
        val notice = if (isVideo) R.string.toast_couldnt_process_video else R.string.toast_couldnt_prepare_image
        presentProviderTimeoutNotice(appState, accountRef, groupIdHex, isDisposed, notice)
    }
}

/** Reads video or non-editable image bytes outside [preparationMutex], then commits under [preparationMutex]. */
private suspend fun ConversationMediaDraftState.stageVisualAttachmentSlot(
    slot: PendingMediaSlot,
    accountRef: String,
    isVideo: Boolean,
    prep: DraftPreparationContext,
) {
    var reservation: CommitByteReservation? = null
    try {
        val read =
            prep.withBoundedRead { held ->
                reservation = held
                attachmentReader.readVisualDraftOutcome(slot.uri, slot.id, toFile = true)
            }
        when (read) {
            DraftProviderReadOutcome.TimedOut -> failTimedOutVisual(slot, accountRef, isVideo)
            DraftProviderReadOutcome.Unavailable -> preparations.markFailed(slot.id)
            is DraftProviderReadOutcome.Ready -> {
                val bytes =
                    read.attachment.plaintextBytes.size
                        .toLong()
                reservation?.update(bytes)
                commitVisualAttachment(slot, accountRef, read.attachment, prep::awaitCommitTurn)
            }
        }
    } finally {
        reservation?.release()
    }
}

/** Commits a read visual attachment under [preparationMutex], deleting its file if abandoned before handoff. */
private suspend fun ConversationMediaDraftState.commitVisualAttachment(
    slot: PendingMediaSlot,
    accountRef: String,
    pending: PendingAttachment,
    awaitCommitTurn: suspend () -> Unit,
) {
    var handedOff = false
    try {
        awaitCommitTurn()
        preparationMutex.withLock {
            if (!canCommitVisualAttachment(slot, accountRef)) return@withLock
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                handedOff = true
                val prepared =
                    stageVisualDraft(appState.messageDraftRepository, groupIdHex, accountRef, slot, pending) {
                        canCommitVisualAttachment(slot, accountRef)
                    } ?: return@withContext
                publishPreparedVisual(slot, accountRef, prepared)
            }
        }
    } finally {
        if (!handedOff) pending.closeSourceOffMain()
    }
}

/** Shares the account-teardown check between editor staging and the generic visual fallback. */
private fun ConversationMediaDraftState.canCommitVisualAttachment(
    slot: PendingMediaSlot,
    accountRef: String,
): Boolean = canPreparePhoto(slot, accountRef) && !appState.accountSession.teardownSuppression.isSuppressed(accountRef)

/** Reads one document outside [preparationMutex], then persists and publishes it under [preparationMutex]. */
internal suspend fun ConversationMediaDraftState.prepareDocumentUri(
    uri: Uri,
    attachmentId: String,
    owner: DraftDocumentOwner,
    removalFence: DraftDocumentRemovalFence,
    prep: DraftPreparationContext = DraftPreparationContext.Direct,
) {
    if (!documentOwnerFence.isCurrent(owner) || removalFence !== documentRemovalFence) return
    val accountRef = owner.accountRef
    var reservation: CommitByteReservation? = null
    try {
        val read =
            prep.withBoundedRead { held ->
                reservation = held
                attachmentReader.readDocumentDraftOutcome(uri, toFile = true)
            }
        when (read) {
            DraftProviderReadOutcome.TimedOut -> {
                preparations.markFailed(attachmentId, timedOutUri = uri)
                if (canPublishDocument(uri.toString(), currentDocumentUris.map(Uri::toString), owner, removalFence)) {
                    presentProviderTimeoutNotice(
                        appState,
                        accountRef,
                        groupIdHex,
                        isDisposed,
                        R.string.media_file_unreadable,
                    )
                }
            }
            DraftProviderReadOutcome.Unavailable -> preparations.markFailed(attachmentId)
            is DraftProviderReadOutcome.Ready -> {
                val bytes =
                    read.attachment.plaintextBytes.size
                        .toLong()
                reservation?.update(bytes)
                commitDocumentAttachment(uri, attachmentId, owner, removalFence, read.attachment, prep::awaitCommitTurn)
            }
        }
    } finally {
        reservation?.release()
    }
}

/** Commits a read document under [preparationMutex], deleting its file if abandoned before handoff. */
@Suppress("LongParameterList") // URI, native id, fences, pending bytes, and lane commit turn.
private suspend fun ConversationMediaDraftState.commitDocumentAttachment(
    uri: Uri,
    attachmentId: String,
    owner: DraftDocumentOwner,
    removalFence: DraftDocumentRemovalFence,
    pending: PendingAttachment,
    awaitCommitTurn: suspend () -> Unit,
) {
    val accountRef = owner.accountRef
    var handedOff = false
    try {
        awaitCommitTurn()
        preparationMutex.withLock {
            val stillSelected = documentAttachmentId(accountRef, uri) == attachmentId
            val currentUris = currentDocumentUris.map(Uri::toString)
            if (!stillSelected || !canPublishDocument(uri.toString(), currentUris, owner, removalFence)) {
                return@withLock
            }
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                handedOff = true
                val target = DraftAttachmentTarget(accountRef, groupIdHex, attachmentId)
                val prepared =
                    stageGenericAttachment(appState.messageDraftRepository, target, pending) ?: return@withContext
                val latestUris = currentDocumentUris.map(Uri::toString)
                if (
                    documentAttachmentId(accountRef, uri) == attachmentId &&
                    canPublishDocument(uri.toString(), latestUris, owner, removalFence)
                ) {
                    recordPreparedDocument(uri, prepared)
                } else if (!keepsNativeDraft(accountRef, prepared.attachment.id)) {
                    stager.removeAttachment(accountRef, groupIdHex, prepared.attachment.id, prepared.attachmentDigest)
                }
            }
        }
    } finally {
        if (!handedOff) pending.closeSourceOffMain()
    }
}
