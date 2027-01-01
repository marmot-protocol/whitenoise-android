package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppliedAccountPermission
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.NativeTransferOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.appliedState
import dev.ipf.whitenoise.android.state.appliedStateFlow
import dev.ipf.whitenoise.android.state.hasCachedAttachmentInMemory
import dev.ipf.whitenoise.android.state.nativeRefusalDemandRevision
import kotlinx.coroutines.flow.flowOf

/** True when [this] policy-block reason should surface a distinct manual-download label instead of bare idle. */
internal fun PolicyBlockReasonFfi?.isActionablePolicyBlock(): Boolean =
    this == PolicyBlockReasonFfi.UNTRUSTED_SENDER ||
        this == PolicyBlockReasonFfi.UNTRUSTED_HOST ||
        this == PolicyBlockReasonFfi.SIZE_LIMIT

/** Returns the actionable policy-block reason when MDK blocked or paused automatic download for it. */
internal fun NativeAttachmentProgress?.actionablePolicyBlockReason(): PolicyBlockReasonFfi? =
    this
        ?.takeIf { phase == AttachmentTransferStateFfi.POLICY_BLOCKED || phase == AttachmentTransferStateFfi.PAUSED }
        ?.policyBlockReason
        ?.takeIf { it.isActionablePolicyBlock() }

/** True when a live native snapshot explicitly reports a non-actionable hold that supersedes older retained reasons. */
internal fun NativeAttachmentProgress?.isNonActionablePolicyHold(): Boolean =
    this != null &&
        (
            (
                phase == AttachmentTransferStateFfi.POLICY_BLOCKED &&
                    policyBlockReason != null &&
                    !policyBlockReason.isActionablePolicyBlock()
            ) ||
                (phase == AttachmentTransferStateFfi.PAUSED && !policyBlockReason.isActionablePolicyBlock())
        )

/**
 * Drops a stale pre-demand `POLICY_BLOCKED` snapshot while an automatic or interactive download attempt is actively
 * in flight, and drops stale policy-`PAUSED` snapshots during an interactive tap, so starting or re-admitting a
 * download switches immediately to active progress instead of flickering back to the previous block.
 */
internal fun NativeAttachmentProgress?.suppressStalePolicyBlock(
    interactive: Boolean,
    activeAttempt: Boolean = false,
): NativeAttachmentProgress? {
    val stalePolicyBlock =
        this != null &&
            (
                (phase == AttachmentTransferStateFfi.POLICY_BLOCKED && (interactive || activeAttempt)) ||
                    (phase == AttachmentTransferStateFfi.PAUSED && policyBlockReason != null && interactive)
            )
    return takeUnless { stalePolicyBlock }
}

/** Full accessible description explaining why automatic download was blocked by [reason] and how to download. */
@Composable
internal fun policyBlockDescription(reason: PolicyBlockReasonFfi): String =
    when (reason) {
        PolicyBlockReasonFfi.UNTRUSTED_SENDER -> stringResource(R.string.media_download_untrusted_sender)
        PolicyBlockReasonFfi.UNTRUSTED_HOST -> stringResource(R.string.media_download_untrusted_host)
        PolicyBlockReasonFfi.SIZE_LIMIT -> stringResource(R.string.media_download_size_limit)
        PolicyBlockReasonFfi.NETWORK_OR_CATEGORY,
        PolicyBlockReasonFfi.DISABLED,
        -> stringResource(R.string.media_download_policy_blocked)
    }

/** Compact visible caption or file-card metadata for an actionable policy block, or null for generic holds. */
@Composable
internal fun compactPolicyBlockLabel(reason: PolicyBlockReasonFfi): String? =
    when (reason) {
        PolicyBlockReasonFfi.UNTRUSTED_SENDER -> stringResource(R.string.media_download_once)
        PolicyBlockReasonFfi.UNTRUSTED_HOST -> stringResource(R.string.media_download_external_server)
        PolicyBlockReasonFfi.SIZE_LIMIT -> stringResource(R.string.media_download_large_file)
        PolicyBlockReasonFfi.NETWORK_OR_CATEGORY,
        PolicyBlockReasonFfi.DISABLED,
        -> null
    }

/** Resolves the actionable automatic policy block for a remote file card from live progress, trust, or refusal. */
internal fun effectiveFilePolicyBlock(
    progress: NativeAttachmentProgress?,
    host: AttachmentTransferState,
    untrustedSenderBlocked: Boolean,
    policyBlockReason: PolicyBlockReasonFfi?,
): PolicyBlockReasonFfi? =
    when {
        host != AttachmentTransferState.Remote -> null
        progress.actionablePolicyBlockReason() != null -> progress.actionablePolicyBlockReason()
        progress.isNonActionablePolicyHold() -> null
        untrustedSenderBlocked -> PolicyBlockReasonFfi.UNTRUSTED_SENDER
        else -> policyBlockReason.takeIf { it.isActionablePolicyBlock() }
    }

/** Terminal failures an image tile shows on Retry when an idle probe finds them, for example after reopening. */
private val IDLE_FAILURE_PROBE_PHASES =
    setOf(AttachmentTransferStateFfi.FAILED, AttachmentTransferStateFfi.RETRY_EXHAUSTED)

/**
 * Projects a bounded one-shot idle status read into [NativeAttachmentProgress] for locally removed, cancelled,
 * failed ([showFailure] only), or policy-held attachments so idle tiles never silently regress to a bare download
 * arrow and non-actionable holds supersede stale retained reasons without turning idle tiles into active transfers.
 * [showStorageBlock] keeps a storage-parked gallery clip on its explicit Retry path.
 */
internal fun probedTileProgress(
    outcome: NativeTransferOutcome?,
    showFailure: Boolean = false,
    showStorageBlock: Boolean = false,
): NativeAttachmentProgress? =
    when {
        outcome == null -> null
        outcome.state in LOCALLY_REMOVED_PHASES -> locallyRemovedProgress(outcome.state)
        outcome.state == AttachmentTransferStateFfi.CANCELLED ->
            NativeAttachmentProgress(AttachmentTransferStateFfi.CANCELLED, 0uL, 0uL, null, null, null)
        // An explicit download past MDK's hard size ceiling keeps its Retry on reopen. Video and voice tiles run their
        // own resolver on a tap, which reports the failure itself, so only callers that ask see it here.
        showFailure && outcome.state in IDLE_FAILURE_PROBE_PHASES ->
            NativeAttachmentProgress(outcome.state, 0uL, 0uL, null, null, null)
        showStorageBlock && outcome.state == AttachmentTransferStateFfi.STORAGE_BLOCKED ->
            NativeAttachmentProgress(outcome.state, 0uL, 0uL, null, null, null)
        outcome.state == AttachmentTransferStateFfi.POLICY_BLOCKED && outcome.policyBlockReason != null ->
            NativeAttachmentProgress(
                AttachmentTransferStateFfi.POLICY_BLOCKED,
                0uL,
                0uL,
                null,
                null,
                null,
                outcome.policyBlockReason,
            )
        outcome.state == AttachmentTransferStateFfi.PAUSED ->
            NativeAttachmentProgress(
                AttachmentTransferStateFfi.POLICY_BLOCKED,
                0uL,
                0uL,
                null,
                null,
                null,
                outcome.policyBlockReason ?: PolicyBlockReasonFfi.DISABLED,
            )
        else -> null
    }

/**
 * Records that an automatic attachment attempt was refused by policy alongside the nullable native permission
 * revision it ran under, so a refusal before the first approval (`appliedRevision == null`) still re-admits when
 * revision 1 lands.
 */
internal data class AutomaticRefusalMarker(
    val appliedRevision: Long?,
) {
    /** True when an idle, non-failed attachment should re-admit under a newer allowing native permission revision. */
    fun shouldReAdmit(
        intent: AttachmentMaterializationIntent,
        policyAllows: Boolean,
        failed: Boolean,
        allowingRevision: Long?,
    ): Boolean =
        intent == AttachmentMaterializationIntent.Idle &&
            policyAllows &&
            !failed &&
            allowingRevision != null &&
            allowingRevision != appliedRevision
}

/** Builds an [AutomaticRefusalMarker] preserving a `null` demand revision when refused before first approval. */
internal fun Throwable.automaticRefusalMarker(fallbackRevision: Long?): AutomaticRefusalMarker {
    val demand = nativeRefusalDemandRevision()
    return AutomaticRefusalMarker(if (demand != null) demand.appliedRevision else fallbackRevision)
}

/** Observes the latest applied native permission revision allowing automatic downloads of [type]. */
@Composable
internal fun rememberAppliedAllowingRevision(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    type: MediaAutoDownloadType,
): Long? {
    val permissions = appState.attachmentPermissionRefresh.permissions
    val appliedPermission by remember(appState, accountRef) {
        accountRef?.let(permissions::appliedStateFlow)
            ?: flowOf(AppliedAccountPermission(revision = 0L, permission = null))
    }.collectAsStateWithLifecycle(
        initialValue =
            accountRef?.let(permissions::appliedState)
                ?: AppliedAccountPermission(revision = 0L, permission = null),
    )
    return appliedPermission.takeIf { it.allows(type) }?.revision
}

/** Observes a controller-owned host [AttachmentTransferState] for one tile slot, released on abandon and dispose. */
@Composable
internal fun rememberTileHostTransferState(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
): AttachmentTransferState {
    val key = "$messageIdHex#$attachmentIndex"
    val initiallyAvailable =
        remember(controller, key) { controller.hasCachedAttachmentInMemory(messageIdHex, attachmentIndex) }
    val hostFlow =
        rememberAttachmentTransferStateFlow(
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            initiallyAvailable = initiallyAvailable,
        )
    return hostFlow.collectAsStateWithLifecycle().value
}
