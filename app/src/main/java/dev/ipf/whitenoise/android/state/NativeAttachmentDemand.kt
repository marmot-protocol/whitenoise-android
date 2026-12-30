package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import kotlinx.coroutines.CancellationException
import java.io.IOException

private val DELIBERATE_RETRY_STATES =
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

/**
 * True when MDK requires `downloadAttachmentAgain` (deliberate user recovery) rather than `requestExplicitAttachment`:
 * terminal, cancelled, removed and storage-parked transfers. Since MarmotKit 0.25.0 an automatic
 * `POLICY_BLOCKED(SIZE_LIMIT)` row is promoted by an ordinary explicit request, and an explicit download past MDK's
 * hard size ceiling reports `FAILED`.
 */
internal fun isDeliberateRetryTransferState(state: AttachmentTransferStateFfi) = state in DELIBERATE_RETRY_STATES

/** Host action intent; observing or joining native work never authorizes a retry-budget reset. */
internal enum class AttachmentDemandIntent {
    Join,
    BatchJoin,
    Observe,
    Retry,
    ;

    /** Only an individual action can promote an automatic owner. */
    val isIndividualAction: Boolean get() = this == Join || this == Retry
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
        var outcome: NativeTransferOutcome? = null
        val state =
            requestNativeInteractiveAttachment(
                request.accountRef,
                request.groupIdHex,
                target.toFfi(),
                AttachmentDemandIntent.Retry,
            ) { outcome = it }
        if (state in NATIVE_TRANSFER_TERMINAL_FAILURES) {
            throw NativeAttachmentTerminalException(
                requireNotNull(state),
                policyBlockReason = outcome?.policyBlockReason,
            )
        }
    }
}

/** Asks MDK for [target]: as automatic work when [automatic], otherwise explicitly with [intent]. */
internal suspend fun MarmotInterface.requestNativeDemand(
    request: AttachmentTransferRequest,
    target: AttachmentLocalTargetFfi,
    automatic: Boolean,
    intent: AttachmentDemandIntent,
    beforeExplicitDemand: () -> Unit = {},
): NativeTransferOutcome? =
    if (automatic) {
        requestAutomaticAttachment(request.accountRef, request.groupIdHex, target).status.let {
            NativeTransferOutcome(it.state, it.policyBlockReason)
        }
    } else {
        requestNativeInteractiveAttachmentOutcome(
            request.accountRef,
            request.groupIdHex,
            target,
            intent,
            beforeExplicitDemand,
        )
    }

/** Rechecks a scoped owner at explicit native admission, unless a tap has taken over the work. */
internal fun ensureBatchAttachmentAdmission(
    allowNativeDemand: (() -> Boolean)?,
    escalated: () -> Boolean,
) {
    if (allowNativeDemand?.invoke() == false && !escalated()) {
        throw NativeBatchAdmissionRevokedException()
    }
}

/** Reads native admission outcome after idempotent demand and the final [beforeExplicitDemand] check. */
internal suspend fun MarmotInterface.requestNativeInteractiveAttachmentOutcome(
    accountRef: String,
    groupIdHex: String,
    target: AttachmentLocalTargetFfi,
    demandIntent: AttachmentDemandIntent,
    beforeExplicitDemand: () -> Unit = {},
): NativeTransferOutcome? {
    val snapshot = attachmentTransferSnapshot(accountRef, groupIdHex, listOf(target)).items.single()
    var admittedOutcome: NativeTransferOutcome? = null
    val state =
        requestInteractiveAttachmentDemand(
            current = snapshot.state,
            demandIntent = demandIntent,
            requestExplicit = {
                beforeExplicitDemand()
                requestExplicitAttachment(accountRef, groupIdHex, target)
                nativeDemandAdmissionOutcome(accountRef, groupIdHex, target)
                    .also { admittedOutcome = it }
                    .state
            },
            retryTerminal = {
                beforeExplicitDemand()
                downloadAttachmentAgain(accountRef, groupIdHex, target)
                    ?: throw IOException("native attachment demand was rejected")
                nativeDemandAdmissionOutcome(accountRef, groupIdHex, target)
                    .also { admittedOutcome = it }
                    .state
            },
        )
    return admittedOutcome ?: state?.let { NativeTransferOutcome(it, snapshot.policyBlockReason) }
}

/** Reads native admission state after idempotent demand so an already-ready transfer never waits for another update. */
internal suspend fun MarmotInterface.requestNativeInteractiveAttachment(
    accountRef: String,
    groupIdHex: String,
    target: AttachmentLocalTargetFfi,
    demandIntent: AttachmentDemandIntent,
    onOutcome: (NativeTransferOutcome) -> Unit = {},
): AttachmentTransferStateFfi? {
    val outcome = requestNativeInteractiveAttachmentOutcome(accountRef, groupIdHex, target, demandIntent)
    outcome?.let(onOutcome)
    return outcome?.state
}

/** Refused admission cannot create a host waiter with no future native update to await. */
private suspend fun MarmotInterface.nativeDemandAdmissionOutcome(
    accountRef: String,
    groupIdHex: String,
    target: AttachmentLocalTargetFfi,
): NativeTransferOutcome {
    val fresh = attachmentTransferSnapshot(accountRef, groupIdHex, listOf(target)).items.single()
    if (fresh.state == AttachmentTransferStateFfi.NOT_REQUESTED) {
        throw NativeAttachmentNotAdmittedException()
    }
    return NativeTransferOutcome(fresh.state, fresh.policyBlockReason)
}

/**
 * Separates joining current demand from a deliberate retry of terminal work.
 * The caller must supply retry permission from a deliberate user action, not
 * infer that permission from an Android worker's attempt count or native state.
 * Automatic policy blocks, `SIZE_LIMIT` included, are promoted through [requestExplicit] on a `Join` or `Retry` tap,
 * while background [AttachmentDemandIntent.Observe] leaves them untouched.
 */
internal suspend fun requestInteractiveAttachmentDemand(
    current: AttachmentTransferStateFfi,
    demandIntent: AttachmentDemandIntent,
    requestExplicit: suspend () -> AttachmentTransferStateFfi?,
    retryTerminal: suspend () -> AttachmentTransferStateFfi?,
): AttachmentTransferStateFfi? =
    when {
        demandIntent == AttachmentDemandIntent.Observe && current != AttachmentTransferStateFfi.NOT_REQUESTED -> current
        demandIntent != AttachmentDemandIntent.Retry && isDeliberateRetryTransferState(current) -> current
        isDeliberateRetryTransferState(current) -> retryTerminal()
        else -> requestExplicit()
    }

/**
 * Runs [acquire]. When MDK refused it by policy or never admitted it, and the user tapped the attachment, runs it once
 * more as the tap's own explicit request instead of taking the refusal (#4901).
 */
internal suspend fun <T> acquireOrRecoverByTap(
    tapped: () -> Boolean,
    demandIntent: AttachmentDemandIntent = AttachmentDemandIntent.Join,
    acquire: suspend (recovering: Boolean) -> T,
): T {
    suspend fun attempt(recovering: Boolean): T =
        try {
            acquire(recovering)
        } catch (interrupted: NativeBatchInterruptedException) {
            // A receipt or tile that joined the gallery can still acquire under its own policy.
            if (demandIntent == AttachmentDemandIntent.BatchJoin) throw interrupted
            acquire(recovering)
        }

    return try {
        attempt(false)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") refused: Exception,
    ) {
        val terminal = refused as? NativeAttachmentTerminalException
        val automaticPolicyBlocked =
            terminal != null &&
                terminal.state == AttachmentTransferStateFfi.POLICY_BLOCKED &&
                terminal.demandRevision?.automaticDemand != false
        val recoverable = refused is NativeAttachmentNotAdmittedException || automaticPolicyBlocked
        if (!recoverable || demandIntent == AttachmentDemandIntent.BatchJoin || !tapped()) throw refused
        attempt(true)
    }
}
