package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A cached one-shot native transfer outcome scoped to the media cache revision and authoritative reference. */
internal data class NativeOutcomeRead(
    val revision: Long,
    val referenceKey: String,
    val outcome: NativeTransferOutcome,
)

/** Actionable automatic policy-block reason bound to the authoritative attachment reference that received it. */
internal data class RetainedPolicyBlock(
    val referenceKey: String,
    val reason: PolicyBlockReasonFfi,
)

/**
 * Per-slot retained policy-block reasons, active-interactive flags, and bounded idle native outcome reads owned by
 * [AttachmentTransferCoordinator] under its lock so settled automatic refusals remain bound to their reference and
 * clear immediately on a fresh request, explicit tap promotion, availability confirmation, cancel, or slot retirement.
 */
internal class AttachmentPolicyBlockStore {
    private val reasons = mutableMapOf<String, MutableStateFlow<RetainedPolicyBlock?>>()
    private val interactiveFlags = mutableMapOf<String, MutableStateFlow<Boolean>>()
    private val outcomeReads = mutableMapOf<String, NativeOutcomeRead>()
    private val outcomeReadRevisionState = MutableStateFlow(0L)

    /** Monotonic revision bumped whenever Retry or Cancel supersedes cached idle native outcome reads. */
    val outcomeReadRevision: StateFlow<Long> = outcomeReadRevisionState.asStateFlow()

    /** Returns the observable retained policy-block flow for [key], allocating on first access. */
    fun flow(key: String): StateFlow<RetainedPolicyBlock?> = mutableReasonFlow(key).asStateFlow()

    /** Returns whether an interactive (user-initiated) transfer is currently in flight for [key]. */
    fun interactiveFlow(key: String): StateFlow<Boolean> = mutableInteractiveFlow(key).asStateFlow()

    /** Marks whether an interactive transfer is currently running for [key]. */
    fun setInteractiveActive(
        key: String,
        active: Boolean,
    ) {
        if (active) {
            mutableInteractiveFlow(key).value = true
        } else {
            interactiveFlags[key]?.value = false
        }
    }

    /** Updates [key] to [reason] bound to [referenceKey] when [state] is [AttachmentTransferState.Remote]. */
    fun updateForTerminalState(
        key: String,
        state: AttachmentTransferState,
        reason: PolicyBlockReasonFfi?,
        referenceKey: String = "",
    ) {
        interactiveFlags[key]?.value = false
        val next =
            reason?.takeIf { state == AttachmentTransferState.Remote }?.let { RetainedPolicyBlock(referenceKey, it) }
        if (next != null) {
            mutableReasonFlow(key).value = next
        } else {
            reasons[key]?.value = null
        }
    }

    /** Clears any retained policy-block reason for [key] without allocating an unused flow. */
    fun clear(key: String) {
        reasons[key]?.value = null
    }

    /** Replaces [key]'s cached outcome read so in-flight reads before Retry, Cancel, or fresh demand are dropped. */
    fun supersedeOutcomeRead(key: String) {
        outcomeReads[key] =
            NativeOutcomeRead(
                revision = SUPERSEDED_STATE_READ,
                referenceKey = "",
                outcome = NativeTransferOutcome(AttachmentTransferStateFfi.NOT_REQUESTED),
            )
        outcomeReadRevisionState.value += 1L
    }

    /** Returns the currently cached idle native outcome read for [key], if any. */
    fun cachedOutcomeRead(key: String): NativeOutcomeRead? = outcomeReads[key]

    /** Stores [read] only when [expectedHeld] was not replaced by a concurrent Retry, Cancel, or fresh admission. */
    fun storeOutcomeReadIfCurrent(
        key: String,
        expectedHeld: NativeOutcomeRead?,
        read: NativeOutcomeRead,
    ): Boolean {
        if (outcomeReads[key] !== expectedHeld) return false
        outcomeReads[key] = read
        return true
    }

    /** Removes [key]'s flows when its coordinator slot is retired. */
    fun retire(key: String) {
        reasons.remove(key)
        interactiveFlags.remove(key)
        outcomeReads.remove(key)
    }

    /** Returns the retained-reason flow for [key], creating an empty one on first use. */
    private fun mutableReasonFlow(key: String) = reasons.getOrPut(key) { MutableStateFlow(null) }

    /** Returns the interactive-demand flag flow for [key], creating a cleared one on first use. */
    private fun mutableInteractiveFlow(key: String) = interactiveFlags.getOrPut(key) { MutableStateFlow(false) }
}

/** Exposes any retained reference-scoped automatic policy block for an observed coordinator transfer slot. */
internal fun ConversationController.attachmentRetainedPolicyBlock(
    messageIdHex: String,
    attachmentIndex: Int,
) = attachmentTransfers.retainedPolicyBlock(attachmentTransferKey(messageIdHex, attachmentIndex))

/** Exposes whether a user-initiated interactive download is actively running for an observed transfer slot. */
internal fun ConversationController.attachmentInteractiveActive(
    messageIdHex: String,
    attachmentIndex: Int,
) = attachmentTransfers.interactiveActive(attachmentTransferKey(messageIdHex, attachmentIndex))

/** Promotes any in-flight automatic native acquisition for this attachment to an explicit user request. */
internal fun ConversationController.promoteActiveAttachmentDownload(
    messageIdHex: String,
    attachmentIndex: Int,
) {
    val account = boundAccountRef ?: return
    val cacheKey = mediaCacheKey(account, group.groupIdHex, messageIdHex, attachmentIndex)
    if (!appState.hasActiveAttachmentAcquisition(cacheKey)) return
    val request =
        AttachmentTransferRequest(
            accountRef = account,
            groupIdHex = group.groupIdHex,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex),
        )
    val ticket = appState.attachmentUserActions.ticket()
    appState.launchMutation {
        appState.promoteActiveAttachmentAcquisition(
            cacheKey,
            request,
            AttachmentDownloadPriority.Interactive,
            AttachmentDemandIntent.Join,
            ticket,
        )
    }
}

/**
 * Reads this attachment's native transfer state and typed policy-block reason without requesting or watching it,
 * caching once per `(mediaCacheRevision, referenceKey)` and dropping reads overtaken by Retry, Cancel, or fresh demand.
 */
internal suspend fun ConversationController.attachmentNativeOutcome(
    messageIdHex: String,
    attachmentIndex: Int,
    referenceKey: String = "",
): NativeTransferOutcome? {
    val key = "$messageIdHex#$attachmentIndex"
    val revision = appState.mediaCacheRevision.value
    val held = attachmentTransfers.cachedOutcomeRead(key)
    val cached = held?.takeIf { it.revision == revision && it.referenceKey == referenceKey }?.outcome
    if (cached != null) return cached
    val request =
        attachmentTransferRequest(messageIdHex, attachmentIndex)
            ?.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex))
            ?.let { req ->
                if (req.nativeTarget() != null) {
                    req
                } else {
                    appState.resolveNativeAttachmentTarget(req)?.let { target ->
                        req.copy(sourceMessageIdHex = target.sourceMessageIdHex)
                    }
                }
            }
    return request
        ?.let { appState.nativeAttachmentOutcome(it) }
        ?.takeIf {
            attachmentTransfers.storeNativeOutcomeReadIfCurrent(
                key,
                held,
                NativeOutcomeRead(revision, referenceKey, it),
            )
        }
}

/**
 * A transfer MDK parked for lack of free space presents as such, even when a publication step wrapped the native
 * refusal; an automatic policy block or deferral stays calm ([AttachmentTransferState.Remote]); an explicit
 * `POLICY_BLOCKED` (such as exceeding MDK's hard explicit size ceiling) and every other failure is a failure.
 */
internal fun Throwable.failedTransferState(automatic: Boolean = true): AttachmentTransferState =
    when {
        isAutomaticPolicyDeferral() -> AttachmentTransferState.Remote
        nativeTerminalState() == AttachmentTransferStateFfi.STORAGE_BLOCKED -> AttachmentTransferState.StorageBlocked
        automatic && nativeTerminalState() == AttachmentTransferStateFfi.POLICY_BLOCKED ->
            AttachmentTransferState.Remote
        else -> AttachmentTransferState.Failed
    }

/** True when [this] or a wrapped cause is a host automatic-download policy, permission, or pause deferral. */
internal fun Throwable.isAutomaticPolicyDeferral(): Boolean =
    generateSequence(this) { it.cause }.any { cause ->
        cause is AttachmentAutomaticPolicyDeferredException ||
            cause is AttachmentPermissionPendingException ||
            cause is NativeAttachmentPausedException
    }

/** True when [this] or a wrapped cause is a native demand that MDK left unadmitted (`NOT_REQUESTED`). */
internal fun Throwable.isNativeNotAdmitted(): Boolean =
    generateSequence(this) { it.cause }.any { cause ->
        cause is NativeAttachmentNotAdmittedException
    }

/** True when [this] or a wrapped cause is a durable automatic transfer paused past its observation grace. */
internal fun Throwable.isNativePaused(): Boolean =
    generateSequence(this) { it.cause }.any { cause ->
        cause is NativeAttachmentPausedException
    }

/** The state a terminal native acquisition ended in, found even when another step wrapped the refusal. */
internal fun Throwable.nativeTerminalState(): AttachmentTransferStateFfi? =
    generateSequence(this) { it.cause }.firstNotNullOfOrNull { (it as? NativeAttachmentTerminalException)?.state }

/** A failure log suffix naming MDK's terminal state, a fixed enum name that carries no attachment identity. */
internal fun Throwable.terminalStateLogSuffix(): String = nativeTerminalState()?.let { " state=$it" }.orEmpty()

/** The typed policy-block reason carried by a `POLICY_BLOCKED` terminal refusal or paused-grace deferral. */
internal fun Throwable.nativePolicyBlockReason(): PolicyBlockReasonFfi? =
    generateSequence(this) { it.cause }.firstNotNullOfOrNull { cause ->
        when (cause) {
            is NativeAttachmentTerminalException ->
                cause.policyBlockReason.takeIf { cause.state == AttachmentTransferStateFfi.POLICY_BLOCKED }
            is NativeAttachmentPausedException -> cause.policyBlockReason
            else -> null
        }
    }
