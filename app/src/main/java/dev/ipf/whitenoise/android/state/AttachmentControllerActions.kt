package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi.NOT_REQUESTED
import dev.ipf.marmotkit.PolicyBlockReasonFfi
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
 * reporting a failure; by default that is the durable in-place download, which never opens the attachment.
 */
internal fun ConversationController.retryAttachmentTransfer(
    messageIdHex: String,
    attachmentIndex: Int,
    onAccepted: () -> Unit,
    onReferenceNotReady: () -> Boolean = { requestAttachmentDownload(messageIdHex, attachmentIndex) },
    onFailure: (Throwable) -> Unit,
): Boolean {
    val request =
        attachmentTransferRequest(messageIdHex, attachmentIndex)
            ?.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex))
    val destination = attachmentOpenRequest(messageIdHex, attachmentIndex)
    val duplicate = request?.let { it.cacheKey() in appState.attachmentUserActions.pendingRetries.value } == true
    if (
        request == null ||
        !acceptsConversationActionOwner(request.accountRef, request.groupIdHex) ||
        duplicate
    ) {
        return false
    }
    val canDeliver = {
        acceptsConversationActionOwner(request.accountRef, request.groupIdHex) &&
            (destination == null || appState.attachmentOpens.isVisible(destination))
    }
    val token = appState.attachmentOpens.beginUserAction()
    // A Retry changes the native phase, so the card reads it again; replaced rather than removed, see the read.
    nativeAttachmentStateReads["$messageIdHex#$attachmentIndex"] = SUPERSEDED_STATE_READ to NOT_REQUESTED
    attachmentTransfers.supersedeNativeOutcomeRead("$messageIdHex#$attachmentIndex")
    forgiveRetriedAttachment(messageIdHex, attachmentIndex)
    return appState.retryAttachmentDownload(
        request,
        onAccepted = {
            val current = appState.attachmentOpens.isCurrentUserAction(token)
            if (current && canDeliver()) onAccepted()
        },
        onFailure = { failure ->
            val current = appState.attachmentOpens.isCurrentUserAction(token)
            if (current && canDeliver()) {
                deliverAttachmentRetryFailure(
                    failure,
                    rearmDownload = { destination != null && onReferenceNotReady() },
                    notify = {
                        appState.present(R.string.media_couldnt_load)
                        onFailure(failure)
                    },
                )
            }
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
@Suppress("LongParameterList") // Carries message identity, presentation state, policy-block reason, and callbacks.
internal fun ConversationController.performAttachmentUserAction(
    messageIdHex: String,
    attachmentIndex: Int,
    state: AttachmentTransferState,
    onAccepted: () -> Unit,
    onFailure: () -> Unit,
    policyBlockReason: PolicyBlockReasonFfi? = null,
) {
    if (
        attachmentActionNeedsRetry(
            state,
            automaticAttachmentDownloadSuppressed(messageIdHex, attachmentIndex),
            policyBlockReason,
        )
    ) {
        retryAttachmentTransfer(
            messageIdHex,
            attachmentIndex,
            onAccepted = onAccepted,
            onReferenceNotReady = {
                onAccepted()
                true
            },
        ) { failure ->
            attachmentTransfers.recordExplicitRetryFailure(
                attachmentTransferKey(messageIdHex, attachmentIndex),
                failure.failedTransferState(automatic = false),
            )
            onFailure()
        }
    } else {
        onAccepted()
    }
}

/** Cancellation suppression and automatic size blocks require deliberate recovery, never on verified local files. */
internal fun attachmentActionNeedsRetry(
    state: AttachmentTransferState,
    automaticSuppressed: Boolean,
    policyBlockReason: PolicyBlockReasonFfi? = null,
): Boolean =
    state != AttachmentTransferState.Available &&
        (
            state in DELIBERATE_RECOVERY_STATES ||
                automaticSuppressed ||
                policyBlockReason == PolicyBlockReasonFfi.SIZE_LIMIT
        )

/** Exposes acknowledgement separately from host detachment so a spinner cannot falsely imply a stopped socket. */
internal fun ConversationController.attachmentCancellationState(
    messageIdHex: String,
    attachmentIndex: Int,
) = attachmentTransfers.cancellationState(attachmentTransferKey(messageIdHex, attachmentIndex))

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
                    val preserveExplicitFailure =
                        host == AttachmentTransferState.Failed &&
                            projected == AttachmentTransferState.Remote &&
                            (
                                native.phase == dev.ipf.marmotkit.AttachmentTransferStateFfi.POLICY_BLOCKED ||
                                    native.phase == dev.ipf.marmotkit.AttachmentTransferStateFfi.NOT_REQUESTED
                            )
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
