@file:Suppress("FunctionNaming") // Jetpack Compose effect functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.state.AppliedAccountPermission
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentTransferCancelledByUserException
import dev.ipf.whitenoise.android.state.ForegroundAutomaticAdmissionGuards
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.appliedState
import dev.ipf.whitenoise.android.state.appliedStateFlow
import dev.ipf.whitenoise.android.state.automaticAttachmentDownloadSuppressed
import dev.ipf.whitenoise.android.state.automaticAttachmentHoldForMessage
import dev.ipf.whitenoise.android.state.cacheThumbnail
import dev.ipf.whitenoise.android.state.isAutomaticPolicyDeferral
import dev.ipf.whitenoise.android.state.isNativeNotAdmitted
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.nativeRefusalDemandRevision
import dev.ipf.whitenoise.android.state.nativeTerminalState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.runForegroundAutomaticAttachmentDownload
import dev.ipf.whitenoise.android.state.terminalStateLogSuffix
import kotlinx.coroutines.flow.flowOf

/** Per-attachment revision tracking so re-admission never misses a replacement approval or loops on the same one. */
internal class ForegroundImageAdmissionTracker {
    @Volatile var lastAdmittedRevision: Long? = null

    @Volatile var lastRefusedRevision: Long? = null
}

/** Policy result paired with the latest allowing native permission revision and per-attachment refusal tracker. */
internal data class ForegroundImageAdmissionPolicy(
    val policy: ImageMaterializationPolicy,
    val appliedAllowingRevision: Long?,
    val hasLocalBytes: Boolean,
    val tracker: ForegroundImageAdmissionTracker,
)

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
    val tracker = remember(identity) { ForegroundImageAdmissionTracker() }
    val accountRef = target.controller.boundAccountRef ?: target.appState.activeAccountRef
    val permissions = target.appState.attachmentPermissionRefresh.permissions
    val appliedPermission by remember(target.appState, accountRef) {
        accountRef?.let(permissions::appliedStateFlow)
            ?: flowOf(AppliedAccountPermission(revision = 0L, permission = null))
    }.collectAsStateWithLifecycle(
        initialValue =
            accountRef?.let(permissions::appliedState)
                ?: AppliedAccountPermission(revision = 0L, permission = null),
    )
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
        appliedAllowingRevision =
            appliedPermission.takeIf { it.allows(MediaAutoDownloadType.Image) }?.revision,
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
    LaunchedEffect(identity, cancelledByReader, admission.hasLocalBytes) {
        if (cancelledByReader && !admission.hasLocalBytes && intent == AttachmentMaterializationIntent.Automatic) {
            currentOnIntentChange(AttachmentMaterializationIntent.Idle, false)
        }
    }
    LaunchedEffect(identity, intent, allowingRevision, policyAllows, failed) {
        val canReAdmit = intent == AttachmentMaterializationIntent.Idle && policyAllows && !failed
        val newerApproval = allowingRevision != null && allowingRevision != admission.tracker.lastRefusedRevision
        if (canReAdmit && newerApproval) {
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
        !allowNetwork -> localAttachmentBytes(target.controller, target.messageIdHex, target.attachmentIndex, mine)
        priority == AttachmentDownloadPriority.Interactive ->
            attachmentBytes(
                target.controller,
                target.messageIdHex,
                target.attachmentIndex,
                target.reference,
                mine,
                priority,
            )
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
    val local = localAttachmentBytes(target.controller, target.messageIdHex, target.attachmentIndex, mine)
    if (local != null) return local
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

/** Caches a static decoded presentation in L1 and updates [decodeRequest] with its physical dimensions. */
internal fun recordDecodedStaticThumbnail(
    target: ImageLoadTarget,
    decoded: DecodedAttachmentPresentation,
    requestedMaxEdgePx: Int,
    decodeRequest: ThumbnailDecodeRequest,
    bodyToken: dev.ipf.whitenoise.android.media.AttachmentBodyFence.Token?,
) {
    if (decoded !is DecodedAttachmentPresentation.Static) return
    if (!decoded.animationDeferred) {
        target.controller.cacheThumbnail(
            target.messageIdHex,
            target.attachmentIndex,
            decoded.bitmap,
            requestedMaxEdgePx,
            bodyToken,
        )
    }
    decodeRequest.onDecodedSize(decoded.bitmap.width, decoded.bitmap.height)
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
