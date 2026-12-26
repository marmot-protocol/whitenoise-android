@file:Suppress("FunctionNaming") // Jetpack Compose effect functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentTransferCancelledByUserException
import dev.ipf.whitenoise.android.state.ForegroundAutomaticAdmissionGuards
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.state.automaticAttachmentHoldForMessage
import dev.ipf.whitenoise.android.state.isAutomaticPolicyDeferral
import dev.ipf.whitenoise.android.state.isNativeNotAdmitted
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.nativeRefusalDemandRevision
import dev.ipf.whitenoise.android.state.nativeTerminalState
import dev.ipf.whitenoise.android.state.promoteActiveAttachmentDownload
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.runForegroundAutomaticAttachmentDownload
import dev.ipf.whitenoise.android.state.terminalStateLogSuffix

/** Per-attachment revision and policy-block tracking so re-admission never loops or leaks stale block reasons. */
internal class ForegroundImageAdmissionTracker {
    @Volatile var lastAdmittedRevision: Long? = null

    @Volatile var lastRefusedRevision: Long? = null

    /** Actionable policy-block reason retained from the latest refused automatic demand on this slot. */
    var policyBlockReason by mutableStateOf<PolicyBlockReasonFfi?>(null)

    /** Retains an actionable automatic policy-block reason and clears non-actionable or absent reasons. */
    fun recordPolicyBlock(reason: PolicyBlockReasonFfi?) {
        policyBlockReason = reason.takeIf { it.isActionablePolicyBlock() }
    }

    /** Clears any retained automatic policy-block reason once user action, recovery, or local bytes supersede it. */
    fun clearPolicyBlock() {
        policyBlockReason = null
    }
}

/** Policy result paired with the latest allowing native permission revision and per-attachment refusal tracker. */
internal data class ForegroundImageAdmissionPolicy(
    val policy: ImageMaterializationPolicy,
    val appliedAllowingRevision: Long?,
    val hasLocalBytes: Boolean,
    val tracker: ForegroundImageAdmissionTracker,
) {
    /** Reconciles [intent] with a fresh local-availability transition or reader cancellation without looping. */
    fun reconcileLocalOrCancelIntent(
        intent: AttachmentMaterializationIntent,
        failed: Boolean,
        becameLocal: Boolean,
    ): Pair<AttachmentMaterializationIntent, Boolean>? =
        when {
            becameLocal && intent == AttachmentMaterializationIntent.Idle && !failed ->
                intent.withPolicyAllowed(true) to true
            policy.cancelledByReader && !hasLocalBytes && intent == AttachmentMaterializationIntent.Automatic ->
                AttachmentMaterializationIntent.Idle to false
            else -> null
        }

    /** True when an idle, non-failed surface saw an allowing native permission revision newer than its last refusal. */
    fun shouldReAdmitForPermission(
        intent: AttachmentMaterializationIntent,
        failed: Boolean,
    ): Boolean =
        intent == AttachmentMaterializationIntent.Idle &&
            policy.policyAllowsMaterialization &&
            !failed &&
            appliedAllowingRevision != null &&
            appliedAllowingRevision != tracker.lastRefusedRevision
}

/**
 * Observes the reactive network, system-saver, and applied native permission streams for an open image bubble or
 * album tile so policy changes re-evaluate immediately without a tap (#5428).
 */
@Suppress("LongParameterList") // Carries the exact policy inputs plus the per-attachment intent identity.
@Composable
internal fun rememberForegroundImageAdmissionPolicy(
    identity: String,
    target: ImageLoadTarget,
    mine: Boolean,
    automaticDownloadsPaused: Boolean,
    cachedPlaintextOnEntry: Boolean,
    retainedPlaintextOnEntry: Boolean,
): ForegroundImageAdmissionPolicy {
    val accountRef = target.controller.boundAccountRef ?: target.appState.activeAccountRef
    val tracker =
        remember(
            target.controller,
            identity,
            target.reference.sourceEpoch,
            target.reference.ciphertextSha256,
            target.isSeededPreview,
            accountRef,
            target.appState.runtimeGeneration,
        ) {
            ForegroundImageAdmissionTracker()
        }
    val appliedAllowingRevision =
        rememberAppliedAllowingRevision(target.appState, accountRef, MediaAutoDownloadType.Image)
    val network = target.appState.network
    val connectivity by network.connectivitySignals.collectAsStateWithLifecycle()
    val networkTypes by network.publicJpegPreviewNetworkTypes.collectAsStateWithLifecycle()
    val systemSaverRestricted by network.systemSaverRestrictedFlow.collectAsStateWithLifecycle()
    observePolicySignalReads(connectivity.hasValidatedInternet, networkTypes, systemSaverRestricted)
    val policy =
        computeImageMaterializationPolicy(
            target = target,
            mine = mine,
            automaticDownloadsPaused = automaticDownloadsPaused,
            cachedPlaintextOnEntry = cachedPlaintextOnEntry,
            retainedPlaintextOnEntry = retainedPlaintextOnEntry,
        )
    return ForegroundImageAdmissionPolicy(
        policy = policy,
        appliedAllowingRevision = appliedAllowingRevision,
        hasLocalBytes = cachedPlaintextOnEntry || retainedPlaintextOnEntry,
        tracker = tracker,
    )
}

/** Keeps Compose snapshot subscriptions active for reactive connectivity, network-type, and saver states. */
@Suppress("UnusedParameter")
private fun observePolicySignalReads(
    hasValidatedInternet: Boolean,
    networkTypes: Set<MediaAutoDownloadNetwork>,
    systemSaverRestricted: Boolean,
) = Unit

/**
 * Synchronizes an open image surface with reader cancellations and allowing native permission revisions (#5428):
 * - A reader Cancel immediately stops an in-flight automatic permission wait on an uncached attachment.
 * - When an idle, non-failed surface sees an allowing permission revision newer than the one last refused (even
 *   if that revision landed while the previous refusal was still unwinding), it re-admits automatically and bumps
 *   the reload token so same-frame transitions never lose a wakeup.
 */
@Composable
internal fun ReAdmitOnNativePermissionChangeEffect(
    identity: String,
    admission: ForegroundImageAdmissionPolicy,
    intent: AttachmentMaterializationIntent,
    failed: Boolean,
    onIntentChange: (nextIntent: AttachmentMaterializationIntent, bumpReloadToken: Boolean) -> Unit,
) {
    val currentOnIntentChange by rememberUpdatedState(onIntentChange)
    val cancelledByReader = admission.policy.cancelledByReader
    val policyAllows = admission.policy.policyAllowsMaterialization
    val allowingRevision = admission.appliedAllowingRevision
    var wasLocal by remember(identity, admission.tracker) { mutableStateOf(admission.hasLocalBytes) }
    LaunchedEffect(identity, cancelledByReader, admission.hasLocalBytes, intent, failed) {
        val becameLocal = admission.hasLocalBytes && !wasLocal
        wasLocal = admission.hasLocalBytes
        if (cancelledByReader || admission.hasLocalBytes) {
            admission.tracker.clearPolicyBlock()
        }
        admission.reconcileLocalOrCancelIntent(intent, failed, becameLocal)?.let { (next, reload) ->
            currentOnIntentChange(next, reload)
        }
    }
    LaunchedEffect(identity, intent, allowingRevision, policyAllows, failed) {
        if (intent == AttachmentMaterializationIntent.Interactive || failed) {
            admission.tracker.clearPolicyBlock()
        }
        if (admission.shouldReAdmitForPermission(intent, failed)) {
            admission.tracker.clearPolicyBlock()
            currentOnIntentChange(intent.withPolicyAllowed(true), true)
        }
    }
}

/**
 * Resolves foreground image bytes while gating uncached automatic network fetches through the live
 * [dev.ipf.whitenoise.android.state.AutomaticAttachmentPolicy], source checks, reader-cancel fencing, and
 * applied [dev.ipf.whitenoise.android.state.NativeAttachmentPermissions] (#5428).
 *
 * Cached/retained images always read locally without consulting network or native permission; manual interactive
 * requests bypass automatic admission completely.
 */
@Suppress("LongParameterList") // Carries the image target, ownership, priority, network gate, and refusal tracker.
internal suspend fun foregroundImageAttachmentBytes(
    target: ImageLoadTarget,
    mine: Boolean,
    sender: String?,
    priority: AttachmentDownloadPriority,
    allowNetwork: Boolean,
    tracker: ForegroundImageAdmissionTracker = ForegroundImageAdmissionTracker(),
): ByteArray? =
    when {
        !allowNetwork ->
            localAttachmentBytes(
                target.controller,
                target.messageIdHex,
                target.attachmentIndex,
                mine,
                tolerateBodyReadFailure = true,
            )
        priority == AttachmentDownloadPriority.Interactive -> {
            tracker.clearPolicyBlock()
            attachmentBytes(
                target.controller,
                target.messageIdHex,
                target.attachmentIndex,
                target.reference,
                mine,
                priority,
            )
        }
        else -> downloadForegroundAutomaticImageBytes(target, mine, sender, priority, tracker)
    }

/** Runs a foreground automatic image load: checks cancel fence and local bytes first, then live admission. */
private suspend fun downloadForegroundAutomaticImageBytes(
    target: ImageLoadTarget,
    mine: Boolean,
    sender: String?,
    priority: AttachmentDownloadPriority,
    tracker: ForegroundImageAdmissionTracker,
): ByteArray {
    val accountRef = target.controller.boundAccountRef ?: target.appState.activeAccountRef
    val ticket = target.appState.attachmentUserActions.ticket()
    val cacheKey =
        accountRef?.let {
            mediaCacheKey(it, target.controller.group.groupIdHex, target.messageIdHex, target.attachmentIndex)
        }
    val cancelled = {
        target.controller.automaticAttachmentDownloadSuppressed(target.messageIdHex, target.attachmentIndex) ||
            (cacheKey != null && !target.appState.attachmentUserActions.admissible(cacheKey, ticket))
    }
    val local = localAttachmentBytesOrNull(target.controller, target.messageIdHex, target.attachmentIndex, mine)
    if (local != null) {
        tracker.clearPolicyBlock()
        return local
    }
    if (cancelled()) throw AttachmentTransferCancelledByUserException()
    val fetch: suspend () -> ByteArray = {
        attachmentBytes(
            target.controller,
            target.messageIdHex,
            target.attachmentIndex,
            target.reference,
            mine,
            priority,
        )
    }
    return if (accountRef == null) {
        fetch()
    } else {
        tracker.lastAdmittedRevision = null
        val sourceHold = { target.controller.automaticAttachmentHoldForMessage(target.messageIdHex, sender) }
        runCatchingCancellable {
            target.appState.runForegroundAutomaticAttachmentDownload(
                accountRef = accountRef,
                type = MediaAutoDownloadType.Image,
                guards =
                    ForegroundAutomaticAdmissionGuards(
                        sourceHold = sourceHold,
                        cancelled = cancelled,
                        onAdmittedRevision = { tracker.lastAdmittedRevision = it },
                    ),
                download = fetch,
            )
        }.onSuccess {
            tracker.clearPolicyBlock()
            tracker.lastRefusedRevision = null
        }.onFailure { error ->
            val isAutomaticDeferral =
                error.nativeTerminalState() == AttachmentTransferStateFfi.POLICY_BLOCKED ||
                    error.isNativeNotAdmitted() ||
                    error.isAutomaticPolicyDeferral()
            if (isAutomaticDeferral) {
                val refusalRevision = error.nativeRefusalDemandRevision()
                tracker.lastRefusedRevision =
                    if (refusalRevision != null) refusalRevision.appliedRevision else tracker.lastAdmittedRevision
            }
        }.getOrThrow()
    }
}

/** Outcome of preview decoding, keeping preview decode failures distinct from transfer failures (#5428). */
internal sealed interface ImagePreviewDecodeResult {
    data class Decoded(
        val presentation: DecodedAttachmentPresentation,
    ) : ImagePreviewDecodeResult

    data class Failed(
        val cause: Throwable?,
    ) : ImagePreviewDecodeResult
}

/**
 * Measures [decode] under [HostPerformanceOperationFfi.MEDIA_DECODE] and classifies null results or decode
 * exceptions separately from attachment transfer failures.
 */
internal suspend fun measureImagePreviewDecode(
    appState: WhiteNoiseAppState,
    decode: suspend () -> DecodedAttachmentPresentation?,
): ImagePreviewDecodeResult {
    val attempt = appState.beginHostPerformance(HostPerformanceOperationFfi.MEDIA_DECODE)
    var settled = false
    return try {
        val result = runCatchingCancellable { decode() }
        val error = result.exceptionOrNull()
        if (error is AttachmentTooLargeToPresentException) {
            settled = true
            attempt.failure()
            throw error
        }
        val presentation = result.getOrNull()
        settled = true
        if (presentation != null) {
            attempt.success()
            ImagePreviewDecodeResult.Decoded(presentation)
        } else {
            attempt.failure()
            ImagePreviewDecodeResult.Failed(cause = error)
        }
    } finally {
        if (!settled) attempt.cancel()
    }
}

/** Privacy-safe transfer failure line keeping transfer failures distinct from preview decode failures (#5428). */
internal fun imageTransferFailureLogMessage(
    message: String,
    cause: Throwable,
): String = "$message stage=transfer type=${cause.javaClass.simpleName}${cause.terminalStateLogSuffix()}"

/** Privacy-safe preview decode failure line distinguishable from transfer failure diagnostics (#5428). */
internal fun imagePreviewDecodeFailureLogMessage(cause: Throwable?): String =
    if (cause == null) {
        "image_preview_decode_failed stage=preview_decode reason=null_presentation"
    } else {
        "image_preview_decode_failed stage=preview_decode type=${cause.javaClass.simpleName}"
    }

/** Caches a decoded still in L1, with whether its file is animated, and notes its size in [decodeRequest]. */
internal fun recordDecodedStaticThumbnail(
    target: ImageLoadTarget,
    decoded: DecodedAttachmentPresentation,
    requestedMaxEdgePx: Int,
    decodeRequest: ThumbnailDecodeRequest,
    bodyToken: dev.ipf.whitenoise.android.media.AttachmentBodyFence.Token?,
) {
    if (decoded !is DecodedAttachmentPresentation.Static) return
    target.controller.cacheDecodedStill(
        target.messageIdHex,
        target.attachmentIndex,
        decoded,
        requestedMaxEdgePx,
        bodyToken,
    )
    decodeRequest.onDecodedSize(decoded.bitmap.width, decoded.bitmap.height)
}

/** Clears any retained policy block and promotes any active automatic acquisition on an interactive image tap. */
internal fun promoteImageInteractiveMaterialization(
    target: ImageLoadTarget,
    tracker: ForegroundImageAdmissionTracker,
    alreadyInteractive: Boolean = false,
) {
    tracker.clearPolicyBlock()
    if (!alreadyInteractive) {
        target.controller.promoteActiveAttachmentDownload(target.messageIdHex, target.attachmentIndex)
    }
}

/** Logs a preview decode failure with its own stage marker and marks the image surface failed. */
internal fun logAndFailImagePreviewDecode(
    tag: String,
    cause: Throwable?,
    markFailed: (Throwable?) -> Unit,
) {
    android.util.Log.w(tag, imagePreviewDecodeFailureLogMessage(cause))
    markFailed(cause)
}
