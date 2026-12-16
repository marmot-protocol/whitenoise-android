package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded retries for revocation-window refusals and joined pause expiries in one foreground attempt. */
private const val MAX_FOREGROUND_AUTOMATIC_REFUSAL_RETRIES = 3

/** Bounded settle-timeout windows before deferring back to a clickable Idle surface. */
private const val MAX_FOREGROUND_SETTLE_TIMEOUTS = 2

/** Live source-authorization, reader-cancel, and revision callbacks for one foreground automatic attempt. */
internal class ForegroundAutomaticAdmissionGuards(
    val sourceHold: () -> AutomaticAttachmentHold?,
    val cancelled: () -> Boolean = { false },
    val onAdmittedRevision: (Long) -> Unit = {},
)

/**
 * Live [AutomaticAttachmentPolicy] for foreground UI surfaces bound to [accountRef].
 *
 * Uses the active account's in-memory [WhiteNoiseAppState.mediaAutoDownloadMatrix] directly so settings toggles
 * take effect immediately without hitting preferences on every recomposition, while preserving
 * [AutomaticAttachmentPolicy]'s validated-network, system-saver, pause, and account-state rules (#5428).
 */
internal fun WhiteNoiseAppState.foregroundAutomaticAttachmentPolicy(accountRef: String): AutomaticAttachmentPolicy =
    if (accountRef == activeAccountRef) {
        automaticAttachmentPolicy(accountRef, matrix = settings.mediaAutoDownloadMatrix)
    } else {
        automaticAttachmentPolicy(accountRef)
    }

/**
 * Runs a foreground automatic attachment fetch [download] (for a visible image bubble or album tile) through the
 * live [AutomaticAttachmentPolicy], the caller's source/cancel [guards], and applied
 * [NativeAttachmentPermissions] (#5428).
 *
 * Keeps the caller pending while waiting for native permission to apply or while retrying a temporary refusal
 * whose native approval moved on (revocation window) or a joined worker's pause timeout, defers cleanly without
 * failing into Retry when live policy, source checks, or bounded waits hold the fetch, stops immediately on
 * reader cancellation, and rethrows real transfer failures unchanged.
 */
@Suppress("ThrowsCount", "TooGenericExceptionCaught") // Boundary classifies policy refusals vs real failures.
internal suspend fun <T> WhiteNoiseAppState.runForegroundAutomaticAttachmentDownload(
    accountRef: String,
    type: MediaAutoDownloadType,
    guards: ForegroundAutomaticAdmissionGuards,
    settleTimeoutMillis: Long = NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS,
    download: suspend () -> T,
): T {
    var temporaryRefusals = 0
    while (true) {
        val revision = awaitForegroundAutomaticAdmission(accountRef, type, guards, settleTimeoutMillis)
        guards.onAdmittedRevision(revision)
        requireNotCancelledByReader(guards.cancelled)
        try {
            return download()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            requireNotCancelledByReader(guards.cancelled)
            if (!shouldRetryForegroundAutomaticRefusal(accountRef, type, revision, error, guards.sourceHold)) {
                throw error
            }
            temporaryRefusals += 1
            if (temporaryRefusals >= MAX_FOREGROUND_AUTOMATIC_REFUSAL_RETRIES) {
                throw AttachmentPermissionPendingException()
            }
        }
    }
}

/**
 * Waits up to [MAX_FOREGROUND_SETTLE_TIMEOUTS] settle windows for the live policy and [guards] to allow [type]
 * and for [NativeAttachmentPermissions] to hold an applied approval allowing [type], returning that approval's
 * host revision. Throws [AttachmentPermissionPendingException] if approval still has not landed so the surface
 * falls back to an explicit Download action instead of spinning forever.
 */
internal suspend fun WhiteNoiseAppState.awaitForegroundAutomaticAdmission(
    accountRef: String,
    type: MediaAutoDownloadType,
    guards: ForegroundAutomaticAdmissionGuards,
    settleTimeoutMillis: Long = NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS,
): Long {
    val permissions = attachmentPermissionRefresh.permissions
    repeat(MAX_FOREGROUND_SETTLE_TIMEOUTS) { attempt ->
        currentCoroutineContext().ensureActive()
        requireNotCancelledByReader(guards.cancelled)
        requireForegroundAutomaticPolicyAllowed(accountRef, type, guards.sourceHold)
        val current = permissions.appliedState(accountRef)
        if (current.allows(type)) return current.revision
        val settled =
            withTimeoutOrNull(settleTimeoutMillis) {
                awaitAppliedPermissionOrPolicyHold(accountRef, type, guards)
            }
        if (settled != null) return settled
        // Leave an in-flight refresh to land; otherwise request one refresh before the final settle window.
        if (attempt + 1 < MAX_FOREGROUND_SETTLE_TIMEOUTS) {
            attachmentPermissionRefresh.refreshAfterSettleTimeout()
        }
    }
    throw AttachmentPermissionPendingException()
}

/** The host permission revision applied when a refused shared native acquisition issued its demand, if known. */
internal fun Throwable.nativeRefusalDemandRevision(): NativeDemandRevision? =
    generateSequence(this) { it.cause }.firstNotNullOfOrNull { cause ->
        when (cause) {
            is NativeAttachmentTerminalException -> cause.demandRevision
            is NativeAttachmentNotAdmittedException -> cause.demandRevision
            else -> null
        }
    }

/** Classifies a foreground refusal: retries revocation-window refusals and joined pause timeouts, defers holds. */
private fun WhiteNoiseAppState.shouldRetryForegroundAutomaticRefusal(
    accountRef: String,
    type: MediaAutoDownloadType,
    admittedRevision: Long,
    error: Throwable,
    sourceHold: () -> AutomaticAttachmentHold?,
): Boolean {
    val isPolicyRefusal =
        error.nativeTerminalState() == AttachmentTransferStateFfi.POLICY_BLOCKED || error.isNativeNotAdmitted()
    val permissions = attachmentPermissionRefresh.permissions
    val currentRevision = permissions.appliedRevision(accountRef)
    val refusalRevision = error.nativeRefusalDemandRevision()
    val refusalFromOlderRevision = refusalRevision != null && currentRevision != refusalRevision.appliedRevision
    val approvalChanged =
        currentRevision != admittedRevision ||
            refusalFromOlderRevision ||
            !permissions.appliedState(accountRef).allows(type)
    return when {
        error.isNativePaused() -> true
        !isPolicyRefusal -> false
        approvalChanged -> true
        else -> {
            sourceHold()?.let { hold ->
                throw AttachmentAutomaticPolicyDeferredException(type = type, hold = hold)
            }
            false
        }
    }
}

/** Suspends until native permission allows [type], reader cancels, or any reactive policy input turns into a hold. */
private suspend fun WhiteNoiseAppState.awaitAppliedPermissionOrPolicyHold(
    accountRef: String,
    type: MediaAutoDownloadType,
    guards: ForegroundAutomaticAdmissionGuards,
): Long =
    merge(
        attachmentPermissionRefresh.permissions.appliedStateFlow(accountRef),
        network.connectivitySignals,
        network.publicJpegPreviewNetworkTypes,
        network.systemSaverRestrictedFlow,
    ).mapNotNull {
        requireNotCancelledByReader(guards.cancelled)
        requireForegroundAutomaticPolicyAllowed(accountRef, type, guards.sourceHold)
        val state = attachmentPermissionRefresh.permissions.appliedState(accountRef)
        if (state.allows(type)) state.revision else null
    }.first()

/** Throws [AttachmentTransferCancelledByUserException] when the reader cancelled this attachment. */
private fun requireNotCancelledByReader(cancelled: () -> Boolean) {
    if (cancelled()) throw AttachmentTransferCancelledByUserException()
}

/** Throws [AttachmentAutomaticPolicyDeferredException] when live policy or [sourceHold] refuses [type]. */
private fun WhiteNoiseAppState.requireForegroundAutomaticPolicyAllowed(
    accountRef: String,
    type: MediaAutoDownloadType,
    sourceHold: () -> AutomaticAttachmentHold?,
) {
    val policy = foregroundAutomaticAttachmentPolicy(accountRef)
    val hold = policy.hold(type) ?: sourceHold() ?: return
    throw AttachmentAutomaticPolicyDeferredException(
        type = type,
        hold = hold,
        networkType = policy.networkType(type),
    )
}
