package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import kotlinx.coroutines.CancellationException
import java.io.IOException

private val NATIVE_TRANSFER_DELIBERATE_RETRY_STATES =
    setOf(
        AttachmentTransferStateFfi.FAILED,
        AttachmentTransferStateFfi.CANCELLED,
        AttachmentTransferStateFfi.REMOVED,
        AttachmentTransferStateFfi.CLEANED_BY_SETTING,
        AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
        AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
        AttachmentTransferStateFfi.RETRY_EXHAUSTED,
        // Only download-again readmits a storage-parked body at once; an explicit request leaves it parked.
        AttachmentTransferStateFfi.STORAGE_BLOCKED,
    )

/** Host action intent; observing or joining native work never authorizes a retry-budget reset. */
internal enum class AttachmentDemandIntent {
    Join,
    Observe,
    Retry,
}

/**
 * An automatic request a visible bubble made, as opposed to durable background work, which only observes. It queues
 * ahead of background automatic work, so the images on screen are fetched first.
 */
internal fun isForegroundAutomatic(
    priority: AttachmentDownloadPriority,
    demandIntent: AttachmentDemandIntent,
): Boolean = priority == AttachmentDownloadPriority.Automatic && demandIntent != AttachmentDemandIntent.Observe

/**
 * Admits one deliberate retry before platform work or a viewer can observe the replacement acquisition. A row the
 * conversation never loaded is found in MDK's history, and its content's decode quarantine is lifted here, before
 * the Retry is accepted and the viewer reloads it (#4902).
 */
internal suspend fun WhiteNoiseAppState.requestAttachmentRetry(request: AttachmentTransferRequest) {
    val target =
        request.nativeTarget()
            ?: runCatchingCancellable { findNativeAttachment(request) }
                .getOrNull()
                ?.also { MediaRefusalLedger.forgive(it.reference.plaintextSha256) }
                ?.target
            ?: throw AttachmentReferenceNotReadyException()
    val resolved = request.copy(sourceMessageIdHex = target.sourceMessageIdHex)
    if (hasNativeAttachment(resolved)) return
    marmotIo {
        val state =
            requestNativeInteractiveAttachment(
                request.accountRef,
                request.groupIdHex,
                target.toFfi(),
                AttachmentDemandIntent.Retry,
            )
        if (state in NATIVE_TRANSFER_TERMINAL_FAILURES) {
            throw NativeAttachmentTerminalException(requireNotNull(state))
        }
    }
}

/** Asks MDK for [target]: as automatic work when [automatic], otherwise explicitly with [intent]. */
internal suspend fun MarmotInterface.requestNativeDemand(
    request: AttachmentTransferRequest,
    target: AttachmentLocalTargetFfi,
    automatic: Boolean,
    intent: AttachmentDemandIntent,
): AttachmentTransferStateFfi? =
    if (automatic) {
        requestAutomaticAttachment(request.accountRef, request.groupIdHex, target).status.state
    } else {
        requestNativeInteractiveAttachment(request.accountRef, request.groupIdHex, target, intent)
    }

/** Reads native admission state after idempotent demand so an already-ready transfer never waits for another update. */
internal suspend fun MarmotInterface.requestNativeInteractiveAttachment(
    accountRef: String,
    groupIdHex: String,
    target: AttachmentLocalTargetFfi,
    demandIntent: AttachmentDemandIntent,
): AttachmentTransferStateFfi? =
    requestInteractiveAttachmentDemand(
        current = attachmentTransferSnapshot(accountRef, groupIdHex, listOf(target)).items.single().state,
        demandIntent = demandIntent,
        requestExplicit = {
            requestExplicitAttachment(accountRef, groupIdHex, target)
            nativeDemandAdmissionState(accountRef, groupIdHex, target)
        },
        retryTerminal = {
            downloadAttachmentAgain(accountRef, groupIdHex, target)
                ?: throw IOException("native attachment demand was rejected")
            nativeDemandAdmissionState(accountRef, groupIdHex, target)
        },
    )

/** Refused admission cannot create a host waiter with no future native update to await. */
private suspend fun MarmotInterface.nativeDemandAdmissionState(
    accountRef: String,
    groupIdHex: String,
    target: AttachmentLocalTargetFfi,
): AttachmentTransferStateFfi {
    val fresh = attachmentTransferSnapshot(accountRef, groupIdHex, listOf(target)).items.single().state
    if (fresh == AttachmentTransferStateFfi.NOT_REQUESTED) {
        throw NativeAttachmentNotAdmittedException()
    }
    return fresh
}

/**
 * Separates joining current demand from a deliberate retry of terminal work.
 * The caller must supply retry permission from a deliberate user action, not
 * infer that permission from an Android worker's attempt count or native state.
 */
internal suspend fun requestInteractiveAttachmentDemand(
    current: AttachmentTransferStateFfi,
    demandIntent: AttachmentDemandIntent,
    requestExplicit: suspend () -> AttachmentTransferStateFfi?,
    retryTerminal: suspend () -> AttachmentTransferStateFfi?,
): AttachmentTransferStateFfi? =
    when {
        demandIntent == AttachmentDemandIntent.Observe && current != AttachmentTransferStateFfi.NOT_REQUESTED -> current
        demandIntent != AttachmentDemandIntent.Retry && current in NATIVE_TRANSFER_DELIBERATE_RETRY_STATES -> current
        current in NATIVE_TRANSFER_DELIBERATE_RETRY_STATES -> retryTerminal()
        else -> requestExplicit()
    }

/**
 * Runs [acquire]. When MDK refused it by policy or never admitted it, and the user tapped the attachment, runs it once
 * more as the tap's own explicit request instead of taking the refusal (#4901).
 */
internal suspend fun <T> acquireOrRecoverByTap(
    tapped: () -> Boolean,
    acquire: suspend (recovering: Boolean) -> T,
): T =
    try {
        acquire(false)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") refused: Exception,
    ) {
        val recoverable =
            refused is NativeAttachmentNotAdmittedException ||
                (refused as? NativeAttachmentTerminalException)?.state == AttachmentTransferStateFfi.POLICY_BLOCKED
        if (!recoverable || !tapped()) throw refused
        acquire(true)
    }
