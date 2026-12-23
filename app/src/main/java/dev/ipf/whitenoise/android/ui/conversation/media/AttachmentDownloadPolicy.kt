package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentTransferCancelledByUserException
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.AutomaticBacklogStoppedException
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.hasAutomaticTrustHoldFor
import dev.ipf.whitenoise.android.state.isAutomaticPolicyDeferral
import dev.ipf.whitenoise.android.state.isNativeNotAdmitted
import dev.ipf.whitenoise.android.state.isNativePaused
import dev.ipf.whitenoise.android.state.nativePolicyBlockReason
import dev.ipf.whitenoise.android.state.nativeTerminalState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.timelineMessageSender
import kotlinx.coroutines.CancellationException

/**
 * Whether automatic inline-media network fetches are currently paused for this conversation
 * (and optional [senderPubkeyHex] or [messageIdHex]): because the account paused automatic downloads, the invite
 * still awaits local acceptance (or is unresolved), the DM peer is blocked, or the message sender is blocked.
 */
internal fun ConversationController.automaticAttachmentDownloadsPaused(
    senderPubkeyHex: String? = null,
    messageIdHex: String? = null,
): Boolean =
    appState.automaticAttachmentDownloadsPaused() ||
        automaticMediaBlockedFor(senderPubkeyHex ?: messageIdHex?.let(::timelineMessageSender))

/**
 * Whether automatic encrypted message attachment downloads are paused for this conversation and sender,
 * combining [automaticAttachmentDownloadsPaused] with the account's trusted-people-only sender restriction and
 * temporary trust-policy holds (loading, unavailable, or mismatched mirror) so mounted bubbles re-evaluate and
 * start automatically once the policy read permits it. Remote GIFs, inline JPEG link previews, and custom emoji
 * keep their own settings via [automaticAttachmentDownloadsPaused].
 */
internal fun ConversationController.automaticEncryptedAttachmentDownloadsPaused(
    senderPubkeyHex: String? = null,
    messageIdHex: String? = null,
): Boolean {
    val resolvedSender = senderPubkeyHex ?: messageIdHex?.let(::timelineMessageSender)
    return automaticAttachmentDownloadsPaused(resolvedSender) ||
        (resolvedSender != null && hasAutomaticTrustHoldFor(resolvedSender))
}

/**
 * Local bytes may always be materialized. A cache-missing own attachment may
 * bypass the per-media matrix, but not an explicit account backlog pause.
 */
internal fun shouldMaterializeAttachmentAutomatically(
    mine: Boolean,
    mediaAutoDownloadAllowed: Boolean,
    automaticDownloadsPaused: Boolean,
    hasCachedAttachment: Boolean = false,
    hasMaterializedFile: Boolean = false,
    hasRetainedPlaintext: Boolean = false,
): Boolean =
    hasCachedAttachment ||
        hasMaterializedFile ||
        hasRetainedPlaintext ||
        (!automaticDownloadsPaused && (mediaAutoDownloadAllowed || mine))

/**
 * Whether an own file card that would offer Download is held instead because its send is committed but not yet
 * delivered. No native target exists until delivery, so a fetch, a cancel or a tap could only end in Retry. A held
 * card shows preparing and does nothing until delivery turns it back to downloadable, when its automatic fetch asks
 * once. Delivery, not the epoch, is the signal: a solo group's delivered send can still carry epoch 0.
 */
internal fun ownFileHeldUntilDelivered(
    transferState: AttachmentTransferState,
    awaitingDelivery: Boolean,
): Boolean = awaitingDelivery && transferState == AttachmentTransferState.Remote

/**
 * The one decision that lets a materialization reach the network (#2699).
 *
 * A request the reader made themselves always may. Automatic work is re-asked here, at the
 * transfer boundary, against the live policy — [automaticNetworkAllowed] is read when the transfer
 * starts, not when the row was composed — so a queued or retried automatic request cannot begin a
 * remote fetch once the connection has become metered. Every remote message-media renderer,
 * animated images included, routes its automatic bytes through this decision instead of inferring
 * safety from composition state.
 */
internal fun attachmentTransferAllowsNetwork(
    intent: AttachmentMaterializationIntent,
    automaticNetworkAllowed: Boolean,
): Boolean = intent == AttachmentMaterializationIntent.Interactive || automaticNetworkAllowed

/** One source of truth for policy-granted and user-granted materialization. */
internal enum class AttachmentMaterializationIntent {
    Idle,
    Automatic,
    Interactive,
    ;

    val shouldMaterialize: Boolean
        get() = this != Idle

    /** The reader asked for this download themselves, rather than automatic-download policy granting it. */
    val readerRequested: Boolean
        get() = this == Interactive

    val priority: AttachmentDownloadPriority
        get() =
            when (this) {
                Automatic -> AttachmentDownloadPriority.Automatic
                Interactive -> AttachmentDownloadPriority.Interactive
                Idle -> error("idle attachment intent has no download priority")
            }

    /** Policy can grant an idle intent, but tightening policy cannot revoke work already accepted. */
    fun withPolicyAllowed(allowed: Boolean): AttachmentMaterializationIntent =
        if (this == Idle && allowed) {
            Automatic
        } else {
            this
        }

    fun afterInteractiveRequest(): AttachmentMaterializationIntent = Interactive

    /**
     * MDK still holds the body parked from the reader's earlier download, so that download resumes as the reader's own.
     * Joining the park demands nothing new.
     */
    fun afterParkedDownloadFound(): AttachmentMaterializationIntent = Interactive

    /**
     * Only an explicit stop revokes accepted work: the gate's queued-automatic cancellation or the reader's own Cancel.
     * Any other cancellation is the composition leaving and keeps propagating.
     */
    fun afterProducerCancellation(cancellation: CancellationException): AttachmentMaterializationIntent {
        val stoppedExplicitly =
            generateSequence<Throwable>(cancellation) { it.cause }
                .any { it is AutomaticBacklogStoppedException || it is AttachmentTransferCancelledByUserException }
        if (!stoppedExplicitly) throw cancellation
        return Idle
    }

    /**
     * Handles an attachment materialization error for this initiating attempt: rethrows non-stop cancellations, ignores
     * a late failure whose [currentIntent] already superseded this attempt, reports any native policy-block reason to
     * [onPolicyBlocked] and returns [Idle] without marking the bubble failed when MDK refused an automatic transfer by
     * policy, and invokes [onFailure] for real transfer failures.
     */
    fun afterMaterializationFailure(
        cause: Throwable,
        onPolicyBlocked: (PolicyBlockReasonFfi?) -> Unit = {},
        currentIntent: AttachmentMaterializationIntent = this,
        onFailure: (Throwable) -> Unit,
    ): AttachmentMaterializationIntent =
        when {
            cause is CancellationException -> afterProducerCancellation(cause)
            currentIntent != this -> currentIntent
            !readerRequested &&
                (
                    cause.nativeTerminalState() == AttachmentTransferStateFfi.POLICY_BLOCKED ||
                        cause.isNativePaused()
                ) -> {
                onPolicyBlocked(cause.nativePolicyBlockReason())
                Idle
            }
            !readerRequested && (cause.isNativeNotAdmitted() || cause.isAutomaticPolicyDeferral()) -> {
                onPolicyBlocked(null)
                Idle
            }
            else -> {
                onPolicyBlocked(null)
                onFailure(cause)
                this
            }
        }
}

/** Logs one real image transfer failure with a privacy-safe stage marker and forwards [cause] to [markFailed]. */
internal fun logAndFailImageMaterialization(
    tag: String,
    message: String,
    cause: Throwable,
    markFailed: (Throwable) -> Unit,
) {
    android.util.Log.w(tag, imageTransferFailureLogMessage(message, cause))
    markFailed(cause)
}

/** Compact transfer control taking one `(retry: Boolean) -> Unit` dispatcher for retry vs one-off download. */
@Suppress("FunctionNaming")
@Composable
internal fun TileTransferControl(
    transfer: TileTransfer,
    onDownload: (retry: Boolean) -> Unit,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
    showCaption: Boolean = false,
) = TileTransferControl(
    transfer = transfer,
    onRetry = { onDownload(true) },
    modifier = modifier,
    showCaption = showCaption,
    onDownloadOnce = { onDownload(false) },
)

/** Compact tile transfer control routing deliberate retry and one-off download separately. */
@Suppress("FunctionNaming")
@Composable
internal fun GridTileTransfer(
    transfer: TileTransfer,
    onRetry: () -> Unit,
    onDownloadOnce: () -> Unit,
    showCaption: Boolean = false,
) = TileTransferControl(transfer, onRetry, showCaption = showCaption, onDownloadOnce = onDownloadOnce)

/**
 * Observes shared native transfer state for an image tile, including settled idle policy-blocked placeholders,
 * clearing any retained automatic policy-block reason once local bytes or pixels are available.
 */
@Suppress("LongParameterList")
@Composable
internal fun rememberImageTileTransfer(
    target: ImageLoadTarget,
    mine: Boolean,
    admission: ForegroundImageAdmissionPolicy,
    hasPresentation: Boolean,
    needsPixels: Boolean,
    downloadActionReady: Boolean,
    intent: AttachmentMaterializationIntent,
): TileTransfer {
    val startDownload = intent.shouldMaterialize
    val originalDownloadRequested =
        target.controller.hasAttachmentDownloadIntent(target.messageIdHex, target.attachmentIndex)
    val activeAttempt = startDownload || originalDownloadRequested
    val observeNative = !target.isSeededPreview && activeAttempt && (needsPixels || originalDownloadRequested)
    val hasLocal = admission.hasLocalBytes || hasPresentation
    val idleRemoteReady =
        isIdleRemoteAttachment(activeAttempt, !target.isSeededPreview && downloadActionReady, hasLocal)
    LaunchedEffect(admission.tracker, hasLocal, originalDownloadRequested) {
        if (hasLocal || originalDownloadRequested) admission.tracker.clearPolicyBlock()
    }
    return rememberTileTransfer(
        controller = target.controller,
        messageIdHex = target.messageIdHex,
        attachmentIndex = target.attachmentIndex,
        reference = target.reference,
        mine = mine,
        suppressed = admission.policy.cancelledByReader,
        observeNative = observeNative,
        idleRemoteReady = idleRemoteReady,
        policyBlockReason = admission.tracker.policyBlockReason.takeUnless { originalDownloadRequested },
        interactiveActive = intent.readerRequested || originalDownloadRequested,
        showIdleFailure = true,
    )
}

/**
 * Result of [rememberLocalAttachmentAvailability]: delegates to [available] as a [State] and exposes [resolved] once
 * MDK's off-main hydration probe has answered, so tiles never flash a Download affordance while MDK retention is still
 * being checked.
 */
internal class LocalAttachmentAvailability(
    val available: State<Boolean>,
    val resolved: State<Boolean>,
) : State<Boolean> by available

/**
 * Whether this device already holds an attachment's bytes, for the video and voice bubbles' "local bytes" input. It
 * starts from the Android-side caches, read synchronously, and then asks off the main thread whether MDK retains the
 * bytes, as a background automatic download leaves them (#3308). A bubble that finds them that way materializes from
 * local data even when its automatic network policy is off, so it plays offline instead of showing Download, as the
 * image and file bubbles already do. [key] restarts the check when the bubble's identity or source epoch changes.
 */
@Composable
internal fun rememberLocalAttachmentAvailability(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    key: Any?,
): LocalAttachmentAvailability {
    val local =
        remember(controller, messageIdHex, attachmentIndex, key) {
            mutableStateOf(controller.hasCachedAttachment(messageIdHex, attachmentIndex))
        }
    val resolved =
        remember(controller, messageIdHex, attachmentIndex, key) {
            mutableStateOf(local.value)
        }
    val cacheRevision by controller.appState.mediaCacheRevision.collectAsStateWithLifecycle()
    LaunchedEffect(controller, messageIdHex, attachmentIndex, key, cacheRevision) {
        if (!local.value) {
            local.value =
                runCatchingCancellable {
                    controller.hasCachedAttachmentAfterHydration(messageIdHex, attachmentIndex)
                }.getOrDefault(false)
        }
        resolved.value = true
    }
    return remember(local, resolved) { LocalAttachmentAvailability(local, resolved) }
}

/**
 * Keeps accepted visual-media work monotonic across policy recomposition.
 * Restarting policy grants previously idle work; pausing never cancels an
 * active UI waiter. The gate reports queued automatic cancellation explicitly.
 */
@Composable
internal fun rememberAttachmentMaterializationIntent(
    identity: String,
    policyAllowsMaterialization: Boolean,
    onPolicyApplied: (Boolean) -> Unit = {},
): MutableState<AttachmentMaterializationIntent> {
    val intent =
        remember(identity) {
            mutableStateOf(
                AttachmentMaterializationIntent.Idle.withPolicyAllowed(policyAllowsMaterialization),
            )
        }
    val applied by rememberUpdatedState(onPolicyApplied)
    LaunchedEffect(identity, policyAllowsMaterialization) {
        intent.value = intent.value.withPolicyAllowed(policyAllowsMaterialization)
        // Reported in the same pass as the grant, so a caller can tell the intent has caught up with the policy.
        applied(policyAllowsMaterialization)
    }
    return intent
}
