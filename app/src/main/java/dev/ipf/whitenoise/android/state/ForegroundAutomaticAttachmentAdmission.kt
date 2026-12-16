package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull

/** Bounded retries for revocation-window refusals in a single foreground automatic fetch attempt. */
private const val MAX_FOREGROUND_AUTOMATIC_REFUSAL_RETRIES = 3

/**
 * Live [AutomaticAttachmentPolicy] for foreground UI surfaces bound to [accountRef].
 *
 * Uses the active account's in-memory [WhiteNoiseAppState.mediaAutoDownloadMatrix] so a settings toggle takes
 * effect on the very next frame instead of waiting for asynchronous preference persistence, while preserving
 * [AutomaticAttachmentPolicy]'s validated-network, system-saver, pause, and account-state rules (#5428).
 */
internal fun WhiteNoiseAppState.foregroundAutomaticAttachmentPolicy(accountRef: String): AutomaticAttachmentPolicy {
    val policy = automaticAttachmentPolicy(accountRef)
    return if (accountRef == activeAccountRef) {
        policy.copy(matrix = settings.mediaAutoDownloadMatrix)
    } else {
        policy
    }
}

/**
 * Runs a foreground automatic attachment fetch [download] (for a visible image bubble or album tile) through the
 * live [AutomaticAttachmentPolicy], the caller's [sourceHold] (accepted chat, unblocked sender, trusted people),
 * and applied [NativeAttachmentPermissions] (#5428).
 *
 * Keeps the caller pending while waiting for native permission to apply or while retrying a temporary refusal
 * whose native approval moved on (revocation window), defers cleanly without failing into Retry when live policy
 * or source checks hold the fetch, and rethrows real transfer failures unchanged.
 */
@Suppress("ThrowsCount", "TooGenericExceptionCaught") // Boundary classifies policy refusals vs real failures.
internal suspend fun <T> WhiteNoiseAppState.runForegroundAutomaticAttachmentDownload(
    accountRef: String,
    type: MediaAutoDownloadType,
    sourceHold: () -> AutomaticAttachmentHold?,
    settleTimeoutMillis: Long = NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS,
    download: suspend () -> T,
): T {
    var temporaryRefusals = 0
    while (true) {
        val revision = awaitForegroundAutomaticAdmission(accountRef, type, sourceHold, settleTimeoutMillis)
        try {
            return download()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!shouldRetryForegroundAutomaticRefusal(accountRef, type, revision, error, sourceHold)) {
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
 * Waits until the live policy and [sourceHold] allow [type] and [NativeAttachmentPermissions] holds an applied
 * approval allowing [type], returning that approval's host revision.
 */
internal suspend fun WhiteNoiseAppState.awaitForegroundAutomaticAdmission(
    accountRef: String,
    type: MediaAutoDownloadType,
    sourceHold: () -> AutomaticAttachmentHold?,
    settleTimeoutMillis: Long = NATIVE_ATTACHMENT_PERMISSION_SETTLE_MILLIS,
): Long {
    val permissions = attachmentPermissionRefresh.permissions
    while (true) {
        currentCoroutineContext().ensureActive()
        requireForegroundAutomaticPolicyAllowed(accountRef, type, sourceHold)
        val current = permissions.appliedState(accountRef)
        if (current.allows(type)) return current.revision
        val settled =
            withTimeoutOrNull(settleTimeoutMillis) {
                awaitAppliedPermissionOrPolicyHold(accountRef, type, sourceHold)
            }
        if (settled != null) return settled
        // Leave an in-flight refresh to land; otherwise request one and keep the open chat pending.
        attachmentPermissionRefresh.refreshAfterSettleTimeout()
    }
}

/** Classifies a foreground refusal: retries revocation-window refusals, defers source holds, rethrows the rest. */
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
    val approvalChanged =
        permissions.appliedRevision(accountRef) != admittedRevision ||
            !permissions.appliedState(accountRef).allows(type)
    return when {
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

/** Suspends until native permission allows [type] or any reactive policy input turns into a hold. */
private suspend fun WhiteNoiseAppState.awaitAppliedPermissionOrPolicyHold(
    accountRef: String,
    type: MediaAutoDownloadType,
    sourceHold: () -> AutomaticAttachmentHold?,
): Long =
    merge(
        attachmentPermissionRefresh.permissions.appliedStateFlow(accountRef),
        network.connectivitySignals,
        network.publicJpegPreviewNetworkTypes,
        network.systemSaverRestrictedFlow,
    ).mapNotNull {
        requireForegroundAutomaticPolicyAllowed(accountRef, type, sourceHold)
        val state = attachmentPermissionRefresh.permissions.appliedState(accountRef)
        if (state.allows(type)) state.revision else null
    }.first()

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
