package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.AttachmentTransferSubscription
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

internal val NATIVE_TRANSFER_TERMINAL_FAILURES =
    setOf(
        AttachmentTransferStateFfi.UNAVAILABLE,
        AttachmentTransferStateFfi.FAILED,
        AttachmentTransferStateFfi.CANCELLED,
        AttachmentTransferStateFfi.REMOVED,
        AttachmentTransferStateFfi.CLEANED_BY_SETTING,
        AttachmentTransferStateFfi.POLICY_BLOCKED,
        AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
        AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
        AttachmentTransferStateFfi.RETRY_EXHAUSTED,
        // MDK readmits a storage-parked body itself once space frees, so observation ends rather than waiting.
        AttachmentTransferStateFfi.STORAGE_BLOCKED,
    )

/**
 * How long durable automatic observation lets MDK keep a transfer paused before it frees its download slot. A
 * network change pauses automatic work and resumes it about 15 seconds later; a transfer whose type was turned
 * off stays paused until the type is allowed again.
 */
internal const val NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS = 60_000L

/** True only for explicit user demand with the complete native attachment identity. */
internal fun shouldUseNativeExplicitDemand(
    priority: AttachmentDownloadPriority,
    target: NativeAttachmentTarget?,
): Boolean = priority == AttachmentDownloadPriority.Interactive && target != null

/** Converts MarmotKit's detailed state into the existing presentation vocabulary. */
internal fun AttachmentTransferStatusFfi.toPresentationState(): AttachmentTransferState =
    when (state) {
        AttachmentTransferStateFfi.UNAVAILABLE,
        AttachmentTransferStateFfi.NOT_REQUESTED,
        AttachmentTransferStateFfi.POLICY_BLOCKED,
        -> AttachmentTransferState.Remote
        AttachmentTransferStateFfi.QUEUED,
        AttachmentTransferStateFfi.DOWNLOADING,
        AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT,
        AttachmentTransferStateFfi.DECRYPTING,
        AttachmentTransferStateFfi.VERIFYING_PLAINTEXT,
        AttachmentTransferStateFfi.RETRY_SCHEDULED,
        -> AttachmentTransferState.Downloading
        AttachmentTransferStateFfi.PAUSED ->
            if (policyBlockReason != null) AttachmentTransferState.Remote else AttachmentTransferState.Downloading
        AttachmentTransferStateFfi.READY -> AttachmentTransferState.Available
        AttachmentTransferStateFfi.FAILED,
        AttachmentTransferStateFfi.RETRY_EXHAUSTED,
        -> AttachmentTransferState.Failed
        AttachmentTransferStateFfi.REMOVED,
        AttachmentTransferStateFfi.CLEANED_BY_SETTING,
        AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
        AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
        -> AttachmentTransferState.NotRetained
        AttachmentTransferStateFfi.CANCELLED -> AttachmentTransferState.Cancelled
        AttachmentTransferStateFfi.STORAGE_BLOCKED -> AttachmentTransferState.StorageBlocked
    }

internal interface NativeTransferFeed : Closeable {
    suspend fun next(): AttachmentTransferSnapshotFfi?
}

private class MarmotNativeTransferFeed(
    private val subscription: AttachmentTransferSubscription,
) : NativeTransferFeed {
    /** Waits for a native replacement without granting or cancelling acquisition. */
    override suspend fun next(): AttachmentTransferSnapshotFfi? = subscription.next()

    /** Wakes pending observation and releases its native handle. */
    override fun close() {
        subscription.cancel()
        subscription.close()
    }
}

/** Opens a one-target subscription; its caller owns lexical disposal without cancelling acquisition. */
internal suspend fun WhiteNoiseAppState.openNativeAttachmentFeed(
    request: AttachmentTransferRequest,
    target: NativeAttachmentTarget,
): NativeTransferFeed =
    MarmotNativeTransferFeed(
        marmotIo { subscribeAttachmentTransfers(request.accountRef, request.groupIdHex, listOf(target.toFfi())) },
    )

/**
 * Observes native-owned acquisition. Interactive demand joins live work;
 * only the explicit Retry intent permits terminal recovery.
 * Closing an observer does not cancel durable native work.
 * [allowNativeDemand] guards a scoped request when it finally reaches the native demand lane.
 */
@Suppress("ReturnCount", "ThrowsCount", "LongParameterList") // Terminal states map to outcomes; escalation is live.
internal suspend fun WhiteNoiseAppState.acquireNativeAttachment(
    request: AttachmentTransferRequest,
    priority: AttachmentDownloadPriority,
    demandIntent: AttachmentDemandIntent = AttachmentDemandIntent.Join,
    diagnostics: AttachmentFetchDiagnostics? = null,
    ticket: Long,
    redownloadUnreadableNative: Boolean = false,
    allowNativeDemand: (() -> Boolean)? = null,
    escalated: () -> Boolean = { false },
): AttachmentTransferRequest {
    val target =
        request.nativeTarget() ?: findNativeAttachment(request)?.target
            ?: throw AttachmentReferenceNotReadyException()
    val resolved = request.copy(sourceMessageIdHex = target.sourceMessageIdHex)
    if (!redownloadUnreadableNative && hasNativeAttachment(resolved)) return resolved

    val ffiTarget = target.toFfi()
    diagnostics?.phase(
        phase = PerformancePhase.ATTACHMENT_NATIVE_SNAPSHOT,
        result = PerformanceResult.PENDING,
        layer = PerformanceLayer.FFI,
    )
    val initial =
        marmotIo {
            attachmentTransferSnapshot(request.accountRef, request.groupIdHex, listOf(ffiTarget))
        }
    val initialItem = initial.items.singleOrNull()
    initialItem?.let { diagnostics?.transferUpdate(it.state) }
    val readyLocally = initialItem?.state == AttachmentTransferStateFfi.READY && hasNativeAttachment(resolved)
    if (!redownloadUnreadableNative && readyLocally) return resolved

    var demandRevision: NativeDemandRevision? = null
    var demandPolicyBlockReason: PolicyBlockReasonFfi? = null
    awaitNativeAttachment(
        open = {
            MarmotNativeTransferFeed(
                marmotIo {
                    subscribeAttachmentTransfers(request.accountRef, request.groupIdHex, listOf(ffiTarget))
                },
            )
        },
        onDemand = {
            diagnostics?.phase(
                phase = PerformancePhase.ATTACHMENT_NATIVE_DEMAND,
                result = PerformanceResult.PENDING,
                layer = PerformanceLayer.FFI,
            )
        },
        onState = { state -> diagnostics?.transferUpdate(state) },
        pausedGraceMillis = automaticPauseGrace(priority, demandIntent),
        yieldOnBackoff = demandIntent == AttachmentDemandIntent.BatchJoin,
        escalated = escalated,
        demandRevision = { demandRevision },
        demandPolicyBlockReason = { demandPolicyBlockReason },
    ) {
        // Admission runs in the attachment's Cancel/Retry lane, so a Cancel waits for a request already reaching MDK.
        attachmentUserActions.admit(request.cacheKey(), ticket, currentCoroutineContext().job) {
            // A tap made while this owner queued for a slot escalates it: it asks MDK explicitly, as a tap would.
            val automatic = priority == AttachmentDownloadPriority.Automatic
            val askedAutomatic = automatic && !escalated()
            val intent = if (automatic) AttachmentDemandIntent.Join else demandIntent
            val rev = attachmentPermissionRefresh.permissions.appliedRevision(request.accountRef)
            demandRevision = NativeDemandRevision(rev, askedAutomatic)
            marmotIo {
                requestNativeDemand(request, ffiTarget, askedAutomatic, intent) {
                    ensureBatchAttachmentAdmission(allowNativeDemand, escalated)
                }
            }?.also { demandPolicyBlockReason = it.policyBlockReason }
                ?.state
        }
    }
    return resolved
}

/** Only durable work observes, and only it gives up on a lasting pause: a bubble keeps showing the pause. */
private fun automaticPauseGrace(
    priority: AttachmentDownloadPriority,
    demandIntent: AttachmentDemandIntent,
): Long? =
    NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS.takeIf {
        priority == AttachmentDownloadPriority.Automatic && demandIntent == AttachmentDemandIntent.Observe
    }

/**
 * Installs native subscription ownership before caller cancellation can resume, then always releases it. A
 * non-null [pausedGraceMillis] ends observation of a transfer that stays paused that long, unless [escalated] says a
 * tap has since made the download the user's own. [yieldOnBackoff] lets a batch advance past paused native work.
 */
@Suppress("LongParameterList") // Each callback is one observation hook a caller may set on its own.
internal suspend fun awaitNativeAttachment(
    open: suspend () -> NativeTransferFeed,
    onDemand: () -> Unit = {},
    onState: (AttachmentTransferStateFfi) -> Unit = {},
    pausedGraceMillis: Long? = null,
    yieldOnBackoff: Boolean = false,
    escalated: () -> Boolean = { false },
    demandRevision: () -> NativeDemandRevision? = { null },
    demandPolicyBlockReason: () -> PolicyBlockReasonFfi? = { null },
    demand: suspend () -> AttachmentTransferStateFfi?,
) {
    var owned: NativeTransferFeed? = null
    try {
        withContext(NonCancellable) { owned = open() }
        val pauseGrace = pausedGraceMillis?.let { PauseGrace(it, escalated) }
        val observer =
            NativeTransferObserver(
                onDemand,
                onState,
                pauseGrace,
                yieldOnBackoff,
                demandRevision,
                demandPolicyBlockReason,
            )
        observeNativeAttachment(checkNotNull(owned), observer, demand)
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { owned?.close() }
    }
}

/** Lexically owns observation even if demand fails or its caller stops waiting. */
internal suspend fun awaitNativeAttachment(
    feed: NativeTransferFeed,
    onDemand: () -> Unit = {},
    onState: (AttachmentTransferStateFfi) -> Unit = {},
    demand: suspend () -> AttachmentTransferStateFfi?,
) {
    val observer =
        NativeTransferObserver(
            onDemand,
            onState,
            pauseGrace = null,
            yieldOnBackoff = false,
            demandRevision = { null },
            demandPolicyBlockReason = { null },
        )
    feed.use { observeNativeAttachment(it, observer, demand) }
}

/** How long durable work lets a transfer stay paused, unless a tap has since escalated it. */
private class PauseGrace(
    val millis: Long,
    val escalated: () -> Boolean,
)

/** Per-observation hooks and shared demand metadata passed to [observeNativeAttachment]. */
private class NativeTransferObserver(
    val onDemand: () -> Unit,
    val onState: (AttachmentTransferStateFfi) -> Unit,
    val pauseGrace: PauseGrace?,
    val yieldOnBackoff: Boolean,
    val demandRevision: () -> NativeDemandRevision?,
    val demandPolicyBlockReason: () -> PolicyBlockReasonFfi?,
) {
    /** Ends batch observation of paused native work so the next video can use the slot. */
    fun releaseParkedBatch(state: AttachmentTransferStateFfi?) {
        if (yieldOnBackoff && state in NATIVE_TRANSFER_IDLE_STATES) {
            throw NativeBatchTransferDeferredException()
        }
    }
}

/** Waits for one demanded acquisition after ownership has already been made cancellation-safe. */
private suspend fun observeNativeAttachment(
    updates: NativeTransferFeed,
    observer: NativeTransferObserver,
    demand: suspend () -> AttachmentTransferStateFfi?,
) {
    // The subscription starts with a pre-demand snapshot; it must not be
    // mistaken for the terminal outcome of the acquisition we are starting.
    updates.nextOutcome().state.also(observer.onState)
    observer.onDemand()
    // MDK delivers a state change, READY included, as soon as it happens; only byte progress is spaced 250 ms apart.
    var outcome = demand()?.let { state -> NativeTransferOutcome(state, observer.demandPolicyBlockReason()) }
    outcome?.state?.also(observer.onState)
    // A demand MDK left unrequested was never admitted, so no update would ever follow it.
    if (outcome?.state == AttachmentTransferStateFfi.NOT_REQUESTED) {
        throw NativeAttachmentNotAdmittedException(observer.demandRevision())
    }
    while (outcome?.state != AttachmentTransferStateFfi.READY) {
        val state = outcome?.state
        observer.releaseParkedBatch(state)
        if (state in NATIVE_TRANSFER_TERMINAL_FAILURES) {
            throw NativeAttachmentTerminalException(
                requireNotNull(state),
                observer.demandRevision(),
                outcome.policyBlockReason,
            )
        }
        outcome =
            if (state in NATIVE_TRANSFER_IDLE_STATES) {
                // A paused transfer, or one waiting out its retry backoff, does no network work, so its download slot
                // serves others until it moves on. It queues for one again only if the transfer still has work to do.
                val idle = requireNotNull(outcome)
                withDownloadSlotReleased(requeueAfter = { stillTransferring(it.state) }) {
                    val grace = observer.pauseGrace.takeIf { idle.state == AttachmentTransferStateFfi.PAUSED }
                    updates.awaitIdleEnd(idle, observer.onState, grace)
                }
            } else {
                updates.nextOutcome().also { observer.onState(it.state) }
            }
    }
}

/** States in which MDK holds a transfer without network work: paused, or waiting out a retry backoff (#4901). */
private val NATIVE_TRANSFER_IDLE_STATES =
    setOf(AttachmentTransferStateFfi.PAUSED, AttachmentTransferStateFfi.RETRY_SCHEDULED)

/** True for a state that still needs network work, so it needs a download slot again. */
private fun stillTransferring(state: AttachmentTransferStateFfi): Boolean =
    state != AttachmentTransferStateFfi.READY && state !in NATIVE_TRANSFER_TERMINAL_FAILURES

/**
 * Returns the first outcome after [idle]. With a [grace], observation of a pause ends once it has lasted that long,
 * unless the download was escalated meanwhile; without one, as for a visible bubble or a retry backoff, it waits for
 * as long as MDK keeps the transfer idle.
 */
private suspend fun NativeTransferFeed.awaitIdleEnd(
    idle: NativeTransferOutcome,
    onState: (AttachmentTransferStateFfi) -> Unit,
    grace: PauseGrace?,
): NativeTransferOutcome {
    val latest = AtomicReference(idle)
    val idleEnd: suspend () -> NativeTransferOutcome = {
        while (latest.get().state == idle.state) {
            latest.set(nextOutcome().also { onState(it.state) })
        }
        latest.get()
    }
    if (grace == null || grace.escalated()) return idleEnd()
    // The read keeps running past the grace, so a state it is receiving is never lost to a cancelled read.
    return coroutineScope {
        val end = async { idleEnd() }
        withTimeoutOrNull(grace.millis) { end.await() }
            ?: if (grace.escalated()) {
                end.await()
            } else {
                end.cancel()
                throw NativeAttachmentPausedException(latest.get().policyBlockReason)
            }
    }
}

/** Reads one complete one-target snapshot preserving both state and any typed policy-block reason. */
internal suspend fun NativeTransferFeed.nextOutcome(): NativeTransferOutcome =
    // UniFFI wakes under a scheduler lock; dispatch before a resumed read polls it again.
    withContext(Dispatchers.IO) {
        next()?.items?.singleOrNull()?.let { NativeTransferOutcome(it.state, it.policyBlockReason) }
            ?: throw IOException("native attachment transfer closed")
    }

/** Native transfer state paired with any typed policy-block reason reported by MDK for that step. */
internal data class NativeTransferOutcome(
    val state: AttachmentTransferStateFfi,
    val policyBlockReason: PolicyBlockReasonFfi? = null,
)

/** The host permission revision and demand mode applied when a shared native acquisition issued its demand. */
internal data class NativeDemandRevision(
    val appliedRevision: Long?,
    val automaticDemand: Boolean = true,
)

/** A native demand MDK left not requested: nothing was admitted and no update will follow. */
internal class NativeAttachmentNotAdmittedException(
    val demandRevision: NativeDemandRevision? = null,
) : IOException("native attachment demand was not admitted")

/**
 * Durable automatic work MDK kept paused past [NATIVE_AUTOMATIC_PAUSE_GRACE_MILLIS]. Ending observation frees the
 * download slot it held; the worker then re-checks the live policy before asking again.
 */
internal class NativeAttachmentPausedException(
    val policyBlockReason: PolicyBlockReasonFfi? = null,
) : IOException("native attachment transfer stayed paused")

/** Releases the batch's observation of a parked transfer while MarmotKit keeps the admitted transfer. */
internal class NativeBatchTransferDeferredException : NativeBatchInterruptedException("native transfer parked")

/** Admission tied to a gallery stopped. Independent callers can still request the same clip. */
internal class NativeBatchAdmissionRevokedException : NativeBatchInterruptedException("batch admission revoked")

/** The gallery owner ended without sending a deliberate user Cancel to the shared slot. */
internal sealed class NativeBatchInterruptedException(
    message: String,
) : CancellationException(message)

/** A terminal native acquisition must not be turned into a host transport retry. */
internal class NativeAttachmentTerminalException(
    val state: AttachmentTransferStateFfi,
    val demandRevision: NativeDemandRevision? = null,
    val policyBlockReason: PolicyBlockReasonFfi? = null,
) : IllegalStateException("native attachment transfer ended as $state")
