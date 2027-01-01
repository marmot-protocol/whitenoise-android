package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.attachmentInteractiveActive
import dev.ipf.whitenoise.android.state.attachmentNativeProgress
import dev.ipf.whitenoise.android.state.attachmentRetainedPolicyBlock
import dev.ipf.whitenoise.android.state.isUntrustedRemoteSender
import dev.ipf.whitenoise.android.state.refreshAttachmentTransferState
import kotlinx.coroutines.flow.emptyFlow

/**
 * Whether a file card needs a live native transfer subscription (#4902). Undelivered own sends have no native
 * target yet, cards waiting on their first-frame local cache probe defer subscription so already-downloaded files
 * never open one, and cards already [AttachmentTransferState.Available] close their feed until a later eviction
 * moves them back out of Available.
 */
internal fun fileCardObservesNativeProgress(
    firstFrameCacheResolved: Boolean,
    hostTransferState: AttachmentTransferState,
    awaitingDelivery: Boolean,
): Boolean = firstFrameCacheResolved && !awaitingDelivery && hostTransferState != AttachmentTransferState.Available

/** Keeps a refused Retry visible over the old body, while a newly claimed native body can report its own progress. */
internal fun NativeAttachmentProgress?.afterUserCancellation(
    host: AttachmentTransferState,
    beforeRetry: NativeAttachmentProgress?,
): NativeAttachmentProgress? {
    val observed = this ?: return null
    val superseded =
        beforeRetry != null && observed.reference == beforeRetry.reference && observed.attempt <= beforeRetry.attempt
    return observed.takeUnless {
        superseded && (host == AttachmentTransferState.Failed || host == AttachmentTransferState.StorageBlocked)
    }
}

/** Native progress for presentation and the action that records which native attempt a Retry replaces. */
internal data class FileCardNativePresentation(
    val progress: NativeAttachmentProgress?,
    val captureRetry: (AttachmentTransferState) -> Unit,
)

/** Observes the current attempt, fencing stale policy blocks and progress replaced by a Retry after Cancel. */
@Composable
internal fun rememberFileCardNativeProgress(
    target: FileCardTarget,
    observing: Boolean,
    hostTransferState: AttachmentTransferState,
    cancelledByUser: Boolean,
): FileCardNativePresentation {
    val (controller, messageIdHex, attachmentIndex) = target
    val reference = target.reference
    val pillKey = target.pillKey
    val observed by remember(controller, pillKey, reference.ciphertextSha256, reference.sourceEpoch, observing) {
        if (observing) controller.attachmentNativeProgress(messageIdHex, attachmentIndex) else emptyFlow()
    }.collectAsStateWithLifecycle(initialValue = null)
    val interactiveActive by remember(controller, pillKey) {
        controller.attachmentInteractiveActive(messageIdHex, attachmentIndex)
    }.collectAsStateWithLifecycle()
    val activeDownloading = hostTransferState == AttachmentTransferState.Downloading
    var beforeRetry by remember(
        controller,
        pillKey,
        reference.ciphertextSha256,
        reference.sourceEpoch,
        cancelledByUser,
    ) {
        mutableStateOf<NativeAttachmentProgress?>(null)
    }
    // A collected sample outlives its flow, so drop it as soon as observation stops.
    val native =
        observed.takeIf { observing }.suppressStalePolicyBlock(
            interactive = interactiveActive && activeDownloading,
            activeAttempt = activeDownloading,
        )
    return FileCardNativePresentation(native.afterUserCancellation(hostTransferState, beforeRetry)) { state ->
        if (cancelledByUser &&
            state != AttachmentTransferState.Available &&
            state != AttachmentTransferState.Downloading
        ) {
            beforeRetry = native
        }
    }
}

/** Stable attachment identity and sender ownership shared by file-card observation and auto-download helpers. */
internal data class FileCardTarget(
    val controller: ConversationController,
    val messageIdHex: String,
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi,
    val mine: Boolean,
    val senderKey: String,
) {
    /** Per-slot key matching the conversation controller's transfer table. */
    val pillKey: String get() = "$messageIdHex#$attachmentIndex"
}

/** Policy-block presentation and action state for one file card. */
internal data class FileCardPolicyState(
    val untrustedSenderBlocked: Boolean,
    val retainedPolicyBlockReason: PolicyBlockReasonFfi?,
)

/** Resolves sender trust and the retained automatic refusal reason for one file card. */
@Composable
internal fun rememberFileCardPolicyState(
    target: FileCardTarget,
    transferState: AttachmentTransferState,
): FileCardPolicyState {
    val untrustedSenderBlocked = target.controller.isUntrustedRemoteSender(target.mine, target.senderKey)
    val retainedReason =
        rememberFileCardPolicyBlockReason(
            target.controller,
            target.messageIdHex,
            target.attachmentIndex,
            target.reference,
            transferState,
        )
    return FileCardPolicyState(untrustedSenderBlocked, retainedReason)
}

/** Reconciles file-card availability whenever [cacheRevision] advances after first-frame resolution. */
@Composable
internal fun fileCardCacheReconciliationEffect(
    target: FileCardTarget,
    cacheRevision: Long,
    firstFrameCacheResolved: Boolean,
) {
    val reconciledCacheRevision = remember(target.controller, target.pillKey) { mutableStateOf(cacheRevision) }
    LaunchedEffect(target.pillKey, target.mine, cacheRevision, firstFrameCacheResolved) {
        if (!firstFrameCacheResolved || cacheRevision == reconciledCacheRevision.value) return@LaunchedEffect
        target.controller.refreshAttachmentTransferState(target.messageIdHex, target.attachmentIndex)
        reconciledCacheRevision.value = cacheRevision
    }
}

/** Observes any retained reference-scoped automatic policy-block reason for a remote file card. */
@Composable
internal fun rememberFileCardPolicyBlockReason(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    transferState: AttachmentTransferState,
): PolicyBlockReasonFfi? {
    val pillKey = "$messageIdHex#$attachmentIndex"
    val expectedRefKey = "${reference.sourceEpoch}:${reference.ciphertextSha256}"
    val retained by remember(controller, pillKey, reference.ciphertextSha256, reference.sourceEpoch) {
        controller.attachmentRetainedPolicyBlock(messageIdHex, attachmentIndex)
    }.collectAsStateWithLifecycle()
    return retained
        ?.takeIf { transferState == AttachmentTransferState.Remote && it.referenceKey == expectedRefKey }
        ?.reason
}

/**
 * Triggers automatic document download when allowed and re-admits once per newer allowing native permission revision
 * without looping on a repeated refusal under the same revision.
 */
@Composable
internal fun fileCardAutoDownloadEffect(
    target: FileCardTarget,
    autoDownloadAllowed: Boolean,
    transferState: AttachmentTransferState,
) {
    val controller = target.controller
    val appState = controller.appState
    val reference = target.reference
    val accountRef = controller.boundAccountRef ?: appState.activeAccountRef
    val allowingRevision = rememberAppliedAllowingRevision(appState, accountRef, MediaAutoDownloadType.Document)
    val pillKey = target.pillKey
    val attemptedRevision =
        remember(controller, appState.runtimeGeneration, pillKey, reference.sourceEpoch, reference.ciphertextSha256) {
            mutableStateOf<Pair<Boolean, Long?>?>(null)
        }
    LaunchedEffect(
        controller,
        pillKey,
        reference.sourceEpoch,
        reference.ciphertextSha256,
        autoDownloadAllowed,
        transferState,
        allowingRevision,
    ) {
        if (!autoDownloadAllowed) {
            attemptedRevision.value = null
            return@LaunchedEffect
        }
        val canStart = shouldStartAttachmentDownload(transferState, true, reference.sourceEpoch, target.mine)
        if (!canStart) {
            return@LaunchedEffect
        }
        val attemptKey = target.mine to allowingRevision
        if (attemptedRevision.value == attemptKey) return@LaunchedEffect
        attemptedRevision.value = attemptKey
        controller.requestAttachmentTransfer(
            target.messageIdHex,
            target.attachmentIndex,
            reference,
            priority = AttachmentDownloadPriority.Automatic,
        )
    }
}

/**
 * Builds an intent identity scoped to [controller], [runtimeGeneration], [pillKey], and [ciphertextSha256] while
 * omitting `sourceEpoch` so same-content epoch upgrades preserve user consent whereas replacement ciphertext cannot
 * inherit an earlier tap.
 */
internal fun attachmentIntentIdentity(
    controller: ConversationController,
    runtimeGeneration: Int,
    pillKey: String,
    ciphertextSha256: String,
): String = "${System.identityHashCode(controller)}#$runtimeGeneration#$pillKey#$ciphertextSha256"
