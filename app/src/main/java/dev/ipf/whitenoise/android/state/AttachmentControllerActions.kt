package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi.NOT_REQUESTED
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

private val DELIBERATE_RECOVERY_STATES =
    setOf(
        AttachmentTransferState.Failed,
        AttachmentTransferState.StorageBlocked,
        AttachmentTransferState.Cancelled,
        AttachmentTransferState.NotRetained,
    )

/**
 * Admits a visible Retry/Download again gesture once, fencing delivery after navigation or cancellation. When the
 * engine has not projected the attachment's reference yet, [onReferenceNotReady] re-arms the download instead of
 * reporting a failure; by default that is the durable in-place download, which never opens the attachment. A caller
 * that only refreshes a surface it still owns sets [acceptWhileHidden], so leaving the app before the Retry is
 * admitted does not lose [onAccepted]. Cancel and a change of account or conversation still drop it.
 */
@Suppress("LongParameterList") // Carries attachment identity, acceptance/failure callbacks, and fencing scope.
internal fun ConversationController.retryAttachmentTransfer(
    messageIdHex: String,
    attachmentIndex: Int,
    onAccepted: () -> Unit,
    onReferenceNotReady: () -> Boolean = { requestAttachmentDownload(messageIdHex, attachmentIndex) },
    fenceAcrossAttachments: Boolean = false,
    acceptWhileHidden: Boolean = false,
    onFailure: (Throwable) -> Unit,
): Boolean {
    val request =
        attachmentTransferRequest(messageIdHex, attachmentIndex)
            ?.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex))
            ?: return false
    val destination = attachmentOpenRequest(messageIdHex, attachmentIndex)
    val ownsRetry = { acceptsConversationActionOwner(request.accountRef, request.groupIdHex) }
    if (!ownsRetry() || request.cacheKey() in appState.attachmentUserActions.pendingRetries.value) return false
    val isCurrent = appState.attachmentOpens.retryActionGuard(request.cacheKey(), fenceAcrossAttachments)
    val canDeliver = { hidden: Boolean ->
        isCurrent() && appState.attachmentOpens.canDeliverTo(destination, hidden, appState.activeAccountRef)
    }
    // A Retry changes the native phase, so the card reads it again; replaced rather than removed, see the read.
    nativeAttachmentStateReads["$messageIdHex#$attachmentIndex"] = SUPERSEDED_STATE_READ to NOT_REQUESTED
    attachmentTransfers.supersedeNativeOutcomeRead("$messageIdHex#$attachmentIndex")
    forgiveRetriedAttachment(messageIdHex, attachmentIndex)
    val transferKey = attachmentTransferKey(messageIdHex, attachmentIndex)
    return appState.retryAttachmentDownload(
        request,
        onAccepted = {
            if (ownsRetry()) {
                attachmentTransfers.clearPendingCancellation(transferKey)
                if (canDeliver(acceptWhileHidden)) onAccepted()
            }
        },
        onFailure = refusal@{ failure ->
            if (!ownsRetry()) return@refusal
            val deliver = canDeliver(false)
            if (!deliver && failure is AttachmentReferenceNotReadyException) return@refusal
            deliverAttachmentRetryFailure(
                failure,
                rearmDownload = { deliver && destination != null && onReferenceNotReady() },
                notify = {
                    // The native lane fences newer actions on this attachment. The gesture guard gates delivery.
                    val failureState = failure.failedTransferState(automatic = false)
                    attachmentTransfers.recordExplicitRetryFailure(transferKey, failureState)
                    if (deliver) {
                        appState.present(R.string.media_couldnt_load)
                        onFailure(failure)
                    }
                },
            )
        },
    )
}

/** Exposes pending user admission without giving composition ownership of the native command. */
internal fun ConversationController.attachmentRetryPending(
    messageIdHex: String,
    attachmentIndex: Int,
): Flow<Boolean> {
    val request = attachmentTransferRequest(messageIdHex, attachmentIndex) ?: return emptyFlow()
    return appState.attachmentUserActions.pendingRetries
        .map { request.cacheKey() in it }
        .distinctUntilChanged()
}

/** Native progress is observed only while the visible destination subscribes. */
internal fun ConversationController.attachmentNativeProgress(
    messageIdHex: String,
    attachmentIndex: Int,
): Flow<NativeAttachmentProgress?> {
    val request =
        attachmentTransferRequest(messageIdHex, attachmentIndex)
            ?.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex)) ?: return emptyFlow()
    return appState.nativeProgress(request).onEach { progress ->
        if (progress?.phase == dev.ipf.marmotkit.AttachmentTransferStateFfi.READY) {
            refreshAttachmentTransferState(messageIdHex, attachmentIndex)
        }
    }
}

/** A card's native transfer state read, with the media cache revision it was read under. */
internal typealias NativeAttachmentStateRead = Pair<Long, dev.ipf.marmotkit.AttachmentTransferStateFfi>

/** The revision of an entry Retry or Cancel left in place of a read, which no cache revision ever matches. */
internal const val SUPERSEDED_STATE_READ = -1L

/**
 * This attachment's native transfer state, read without requesting or watching it. A read stays valid until the media
 * cache changes (a download, an eviction, Manage Storage) or the user retries or cancels the attachment (#4902), and
 * a read either action overtakes returns nothing.
 */
internal suspend fun ConversationController.attachmentNativeState(
    messageIdHex: String,
    attachmentIndex: Int,
): dev.ipf.marmotkit.AttachmentTransferStateFfi? {
    val key = "$messageIdHex#$attachmentIndex"
    val request =
        attachmentTransferRequest(messageIdHex, attachmentIndex)
            ?.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex))
    val revision = appState.mediaCacheRevision.value
    val held = nativeAttachmentStateReads[key]
    val cached = held?.takeIf { (readAt, _) -> readAt == revision }?.second
    // Retry and Cancel replace the entry with a new one, so an answer MDK gives after either describes the phase before
    // it and is dropped rather than shown or kept (#4902).
    return cached ?: request
        ?.let { appState.nativeAttachmentState(it) }
        ?.takeIf { nativeAttachmentStateReads[key] === held }
        ?.also { read -> nativeAttachmentStateReads[key] = revision to read }
}

/** Records that the reader's own download of this attachment is parked for storage, so reopening can restore it. */
internal fun ConversationController.recordReaderParkedDownload(
    messageIdHex: String,
    attachmentIndex: Int,
) {
    attachmentTransferRequest(messageIdHex, attachmentIndex)?.let { appState.recordReaderParkedDownload(it) }
}

/** Whether the reader's own download of this attachment is still parked for storage; reads, never demands. */
internal suspend fun ConversationController.readerDownloadParkedForStorage(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean {
    val request =
        attachmentTransferRequest(messageIdHex, attachmentIndex)
            ?.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex)) ?: return false
    return appState.readerDownloadParkedForStorage(request)
}

/**
 * An actual Retry/Download again gesture may recover terminal work; ordinary Open/Save only joins. A reference the
 * engine has not projected yet re-runs [onAccepted], the caller's own download, rather than reporting a failure.
 */
internal fun ConversationController.performAttachmentUserAction(
    messageIdHex: String,
    attachmentIndex: Int,
    state: AttachmentTransferState,
    onAccepted: () -> Unit,
    onFailure: () -> Unit,
) {
    if (attachmentActionNeedsRetry(state, automaticAttachmentDownloadSuppressed(messageIdHex, attachmentIndex))) {
        retryAttachmentTransfer(
            messageIdHex,
            attachmentIndex,
            onAccepted = onAccepted,
            onReferenceNotReady = {
                onAccepted()
                true
            },
            fenceAcrossAttachments = true,
            onFailure = { onFailure() },
        )
    } else {
        onAccepted()
    }
}

/** Cancellation suppression blocks automatic restart without turning a verified local Open into Retry. */
internal fun attachmentActionNeedsRetry(
    state: AttachmentTransferState,
    automaticSuppressed: Boolean,
): Boolean = state != AttachmentTransferState.Available && (state in DELIBERATE_RECOVERY_STATES || automaticSuppressed)

/** Exposes acknowledgement separately from host detachment so a spinner cannot falsely imply a stopped socket. */
internal fun ConversationController.attachmentCancellationState(
    messageIdHex: String,
    attachmentIndex: Int,
) = attachmentTransfers.cancellationState(attachmentTransferKey(messageIdHex, attachmentIndex))

/** Native phases that say nothing newer than an explicit host failure. */
private val PHASES_HIDING_EXPLICIT_FAILURE =
    setOf(
        dev.ipf.marmotkit.AttachmentTransferStateFfi.CANCELLED,
        dev.ipf.marmotkit.AttachmentTransferStateFfi.POLICY_BLOCKED,
        dev.ipf.marmotkit.AttachmentTransferStateFfi.NOT_REQUESTED,
    )

/** Shows native progress and failures without letting passive observations re-arm trimmed plaintext. */
internal fun attachmentFilePresentationState(
    host: AttachmentTransferState,
    native: NativeAttachmentProgress?,
    cancellation: AttachmentCancellationState,
): AttachmentTransferState =
    when {
        host == AttachmentTransferState.Available ||
            host == AttachmentTransferState.Cancelled ||
            cancellation != AttachmentCancellationState.None -> host
        native == null -> host
        native.phase == dev.ipf.marmotkit.AttachmentTransferStateFfi.READY -> host
        else ->
            dev.ipf.marmotkit
                .AttachmentTransferStatusFfi(
                    null,
                    native.phase,
                    native.policyBlockReason,
                    native.attempt,
                    native.received,
                    native.total,
                    native.retryAt,
                ).toPresentationState()
                .let { projected ->
                    val preserveNotRetained =
                        host == AttachmentTransferState.NotRetained && projected == AttachmentTransferState.Remote
                    // A retry refused before native replaced the old Cancelled sample must still show as failed.
                    val preserveExplicitFailure =
                        (host == AttachmentTransferState.Failed || host == AttachmentTransferState.StorageBlocked) &&
                            native.phase in PHASES_HIDING_EXPLICIT_FAILURE
                    if (preserveNotRetained || preserveExplicitFailure) host else projected
                }
    }

/** An unresolved projection re-arms the in-place download; other failures remain visible to the user. */
internal fun deliverAttachmentRetryFailure(
    failure: Throwable,
    rearmDownload: () -> Boolean,
    notify: () -> Unit,
) {
    if (failure !is AttachmentReferenceNotReadyException || !rearmDownload()) notify()
}
