package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitNextForwardFreshnessCheck
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.nativeOnlyForwardSlots
import dev.ipf.whitenoise.android.state.nativeSourceMessageIdsByMessage
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentSlotsWithStatus
import kotlinx.coroutines.delay

/** Settled native availability verdict for one restored forward request under an exact owner and revision. */
internal data class RestoredProbeVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val revision: Long,
    val queriedSlots: List<ForwardLocalAttachmentSlot>,
    val available: Set<ForwardLocalAttachmentSlot>,
    val authoritative: Boolean,
) {
    /** True when this verdict matches the active owner, cache revision and slot list. */
    fun matches(
        account: String?,
        generation: Int,
        currentRevision: Long,
        slots: List<ForwardLocalAttachmentSlot>,
    ): Boolean =
        accountRef == account &&
            runtimeGeneration == generation &&
            revision == currentRevision &&
            queriedSlots == slots

    /** True when every slot in [slots] settled authoritatively as available. */
    fun satisfies(slots: List<ForwardLocalAttachmentSlot>): Boolean = authoritative && available.containsAll(slots)

    /** True when [slot] settled authoritatively as available for the active owner and revision. */
    fun authorizes(
        account: String?,
        generation: Int,
        currentRevision: Long,
        slot: ForwardLocalAttachmentSlot,
    ): Boolean =
        accountRef == account &&
            runtimeGeneration == generation &&
            revision == currentRevision &&
            authoritative &&
            slot in available

    /** True when this verdict holds native-only hits needing freshness checks or failed transiently and must retry. */
    fun needsFreshnessRefresh(): Boolean = !authoritative || available.isNotEmpty()

    companion object {
        /** Runs a restored-request native probe with bounded retry on transient non-authoritative failures. */
        @Suppress("LongParameterList")
        suspend fun probe(
            appState: WhiteNoiseAppState,
            controller: ConversationController,
            account: String?,
            generation: Int,
            queriedRevision: Long,
            missingSlots: List<ForwardLocalAttachmentSlot>,
            existing: RestoredProbeVerdict?,
            forceRefresh: Boolean = false,
            nativeOnlySlots: Set<ForwardLocalAttachmentSlot> = emptySet(),
            sourceMessageIdByMessage: Map<String, String> = emptyMap(),
        ): RestoredProbeVerdict? {
            val sameContext = {
                appState.activeAccountRef == account &&
                    appState.runtimeGeneration == generation &&
                    appState.mediaCacheRevision.value == queriedRevision
            }
            val alreadyAuthoritative =
                !forceRefresh &&
                    sameContext() &&
                    existing != null &&
                    existing.matches(account, generation, queriedRevision, missingSlots) &&
                    existing.authoritative
            if (alreadyAuthoritative) return existing
            var outcome =
                controller.resolveLocalForwardAttachmentSlotsWithStatus(
                    missingSlots,
                    nativeOnlySlots,
                    sourceMessageIdByMessage,
                )
            var attempt = 0
            while (
                !outcome.authoritative &&
                !outcome.available.containsAll(missingSlots) &&
                attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
            ) {
                delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
                if (!sameContext()) break
                outcome =
                    controller.resolveLocalForwardAttachmentSlotsWithStatus(
                        missingSlots,
                        nativeOnlySlots,
                        sourceMessageIdByMessage,
                    )
                attempt++
            }
            return if (sameContext()) {
                RestoredProbeVerdict(
                    account,
                    generation,
                    queriedRevision,
                    missingSlots,
                    outcome.available,
                    outcome.authoritative,
                )
            } else {
                null
            }
        }
    }
}

/** Returns locator-less and rejected local-only slots on [mediaPayloads] requiring native verification. */
internal fun missingRestoredForwardSlots(
    controller: ConversationController,
    mediaPayloads: List<ForwardMessagePayload.Media>,
): List<ForwardLocalAttachmentSlot> {
    val nativeOnly = mediaPayloads.flatMapTo(mutableSetOf()) { it.nativeOnlyForwardSlots() }
    return mediaPayloads
        .flatMap { it.localForwardSlots() }
        .distinct()
        .filter { slot ->
            slot in nativeOnly || !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
        }
}

/** Runs restored native probing and refreshes positive native-only verdicts while mounted. */
@Suppress("LongParameterList")
internal suspend fun observeRestoredProbeLifecycle(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String?,
    generation: Int,
    queriedRevision: Long,
    missingSlots: List<ForwardLocalAttachmentSlot>,
    freshnessIntervalMs: Long,
    lifecycle: Lifecycle,
    trackers: RestoredForwardTrackers,
    nativeOnlySlots: Set<ForwardLocalAttachmentSlot> = emptySet(),
    sourceMessageIdByMessage: Map<String, String> = emptyMap(),
) {
    var invalidationEpochBefore = trackers.probeInvalidationEpoch
    var current =
        RestoredProbeVerdict.probe(
            appState,
            controller,
            account,
            generation,
            queriedRevision,
            missingSlots,
            trackers.probeVerdict.value,
            nativeOnlySlots = nativeOnlySlots,
            sourceMessageIdByMessage = sourceMessageIdByMessage,
        )
    if (!trackers.publishProbeVerdict(current, missingSlots, invalidationEpochBefore)) return
    var keepRefreshing = current?.needsFreshnessRefresh() == true && freshnessIntervalMs > 0L
    while (keepRefreshing) {
        awaitNextForwardFreshnessCheck(freshnessIntervalMs, lifecycle)
        val sameContext =
            appState.activeAccountRef == account &&
                appState.runtimeGeneration == generation &&
                appState.mediaCacheRevision.value == queriedRevision
        if (sameContext) {
            invalidationEpochBefore = trackers.probeInvalidationEpoch
            current =
                RestoredProbeVerdict.probe(
                    appState,
                    controller,
                    account,
                    generation,
                    queriedRevision,
                    missingSlots,
                    trackers.probeVerdict.value,
                    forceRefresh = true,
                    nativeOnlySlots = nativeOnlySlots,
                    sourceMessageIdByMessage = sourceMessageIdByMessage,
                )
            val published = trackers.publishProbeVerdict(current, missingSlots, invalidationEpochBefore)
            keepRefreshing = published && current?.needsFreshnessRefresh() == true
        } else {
            keepRefreshing = false
        }
    }
}

/** Mutable validation verdicts and recovery epochs owned by one mounted restored forward picker. */
internal class RestoredForwardTrackers(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
    val request: PendingForwardRequest,
) {
    val offWindowVerdict: MutableState<RestoredSourceVerdict?> = mutableStateOf(null)
    val probeVerdict: MutableState<RestoredProbeVerdict?> = mutableStateOf(null)
    val sourceRecoveryEpoch: MutableIntState = mutableIntStateOf(0)
    val probeRecoveryEpoch: MutableIntState = mutableIntStateOf(0)
    var sourceInvalidationEpoch: Long = 0L
    var probeInvalidationEpoch: Long = 0L

    /** Publishes [verdict] unless a newer authoritative invalidation landed after [invalidationEpochBefore]. */
    fun publishSourceVerdict(
        verdict: RestoredSourceVerdict,
        invalidationEpochBefore: Long,
    ): Boolean {
        if (sourceInvalidationEpoch != invalidationEpochBefore) return false
        offWindowVerdict.value = verdict
        if (verdict.outcomesByMessageId.values.any { it == ForwardOffWindowSourceOutcome.Invalid }) {
            sourceInvalidationEpoch += 1L
        }
        return true
    }

    /** Publishes [verdict] unless stale or superseded by a newer authoritative native miss. */
    fun publishProbeVerdict(
        verdict: RestoredProbeVerdict?,
        missingSlots: List<ForwardLocalAttachmentSlot>,
        invalidationEpochBefore: Long,
    ): Boolean {
        if (verdict == null || probeInvalidationEpoch != invalidationEpochBefore) return false
        probeVerdict.value = verdict
        if (verdict.authoritative && !verdict.satisfies(missingSlots)) {
            probeInvalidationEpoch += 1L
        }
        return true
    }

    /** Runs off-window source validation with periodic recovery while any verdict is indeterminate. */
    suspend fun observeSource(
        account: String,
        generation: Int,
        pendingPayloads: List<ForwardMessagePayload.Media>,
        freshnessMs: Long,
        lifecycle: Lifecycle,
    ) = observeRestoredSourceValidation(
        appState,
        controller,
        account,
        generation,
        pendingPayloads,
        freshnessMs,
        lifecycle,
        this,
    )

    /** Runs native availability probing with bounded retry and periodic freshness/recovery ticks. */
    @Suppress("LongParameterList")
    suspend fun observeProbe(
        account: String?,
        generation: Int,
        revision: Long,
        missingSlots: List<ForwardLocalAttachmentSlot>,
        freshnessMs: Long,
        lifecycle: Lifecycle,
        mediaPayloads: List<ForwardMessagePayload.Media>,
    ) = observeRestoredProbeLifecycle(
        appState,
        controller,
        account,
        generation,
        revision,
        missingSlots,
        freshnessMs,
        lifecycle,
        this,
        mediaPayloads.flatMapTo(mutableSetOf()) { it.nativeOnlyForwardSlots() },
        mediaPayloads.nativeSourceMessageIdsByMessage(),
    )

    /** Revalidates live owner, authoritative media state and settled local bytes on confirmation. */
    fun canSubmit(mediaPayloads: List<ForwardMessagePayload.Media>): Boolean =
        canSubmitRestoredForward(
            appState,
            controller,
            request,
            mediaPayloads,
            offWindowVerdict.value,
            probeVerdict.value,
        )

    /** Builds the pre-submit off-main verifier when off-window or native-only rows require fresh checks. */
    fun verifySubmit(
        mediaPayloads: List<ForwardMessagePayload.Media>,
        pendingPayloads: List<ForwardMessagePayload.Media>,
        account: String?,
        generation: Int,
    ): (suspend () -> Boolean)? =
        restoredVerifySubmit(
            appState,
            controller,
            request.payloads,
            mediaPayloads,
            pendingPayloads,
            account,
            generation,
            this,
        )
}

/**
 * Re-verifies off-window restored media sources and native-only slots off-main right before forward submission,
 * rejecting stale captions, edits, deletions or evicted bytes even for locator-backed or host-cached rows.
 */
@Suppress("LongParameterList", "ReturnCount")
internal suspend fun verifyRestoredForwardForSubmit(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String?,
    generation: Int,
    mediaPayloads: List<ForwardMessagePayload.Media>,
    trackers: RestoredForwardTrackers,
): Boolean {
    if (!RestoredSourceVerdict.verifyAllOffWindow(appState, controller, account, generation, mediaPayloads, trackers)) {
        return false
    }
    val liveRevision = appState.mediaCacheRevision.value
    val nativeOnlySlots = mediaPayloads.flatMapTo(mutableSetOf()) { it.nativeOnlyForwardSlots() }
    val sourceMessageIdByMessage = mediaPayloads.nativeSourceMessageIdsByMessage()
    val liveMissing = missingRestoredForwardSlots(controller, mediaPayloads)
    if (liveMissing.isEmpty()) {
        val pendingAfterFirstPass =
            pendingRestoredMediaPayloads(
                controller,
                mediaPayloads,
                restoredMediaSourceState(controller, mediaPayloads),
            )
        return pendingAfterFirstPass.size <= 1 ||
            RestoredSourceVerdict.verifyAllOffWindow(appState, controller, account, generation, mediaPayloads, trackers)
    }
    val probeInvalidationBefore = trackers.probeInvalidationEpoch
    val refreshed =
        RestoredProbeVerdict.probe(
            appState,
            controller,
            account,
            generation,
            liveRevision,
            liveMissing,
            trackers.probeVerdict.value,
            forceRefresh = true,
            nativeOnlySlots = nativeOnlySlots,
            sourceMessageIdByMessage = sourceMessageIdByMessage,
        )
    if (!trackers.publishProbeVerdict(refreshed, liveMissing, probeInvalidationBefore)) return false
    if (refreshed != null && !refreshed.authoritative) {
        trackers.probeRecoveryEpoch.intValue += 1
    }
    val slotsOk =
        refreshed != null &&
            refreshed.matches(account, generation, liveRevision, liveMissing) &&
            refreshed.satisfies(liveMissing)
    if (!slotsOk) return false
    val sourcesOk =
        RestoredSourceVerdict.verifyAllOffWindow(appState, controller, account, generation, mediaPayloads, trackers)
    val sameContext =
        appState.activeAccountRef == account &&
            appState.runtimeGeneration == generation &&
            appState.mediaCacheRevision.value == liveRevision
    return sourcesOk && sameContext && trackers.probeInvalidationEpoch == probeInvalidationBefore
}

/** Snapshot of restored validation, confirmation gating, pre-submit verification and the payloads to send. */
internal class RestoredForwardValidationState(
    val gate: RestoredForwardGateState,
    val payloads: List<ForwardMessagePayload>,
    val canSubmit: () -> Boolean,
    val verifySubmit: (suspend () -> Boolean)?,
)

/**
 * Runs off-window source validation, native probing and freshness tracking for [RestoredForwardMediaSheetHost], and
 * folds in [rememberRestoredTextForwardValidation] so a gone text source discards the restore like a gone media one.
 */
@Composable
internal fun rememberRestoredForwardValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
): RestoredForwardValidationState {
    val mediaPayloads = remember(request) { request.payloads.filterIsInstance<ForwardMessagePayload.Media>() }
    val revision by appState.mediaCacheRevision.collectAsState()
    val freshnessMs = LocalForwardNativeFreshnessIntervalMs.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val liveSourceState = restoredMediaSourceState(controller, mediaPayloads)
    val pendingPayloads = pendingRestoredMediaPayloads(controller, mediaPayloads, liveSourceState)
    val trackers =
        remember(request.requestId, appState, controller) { RestoredForwardTrackers(appState, controller, request) }
    val sourceKey = listOf(request.requestId, account, generation, pendingPayloads, freshnessMs, lifecycle)
    LaunchedEffect(sourceKey, trackers.sourceRecoveryEpoch.intValue) {
        val rejected = trackers.offWindowVerdict.value?.hasAuthoritativeInvalid(account, generation) == true
        if (pendingPayloads.isNotEmpty() && account != null && !rejected) {
            trackers.observeSource(account, generation, pendingPayloads, freshnessMs, lifecycle)
        } else if (pendingPayloads.isEmpty() && !rejected) {
            trackers.offWindowVerdict.value = null
        }
    }
    val sourceState =
        trackers.offWindowVerdict.value?.resolve(liveSourceState, pendingPayloads, account, generation)
            ?: liveSourceState
    val missingSlots = missingRestoredForwardSlots(controller, mediaPayloads)
    val settledForContext = trackers.probeVerdict.value?.matches(account, generation, revision, missingSlots) == true
    val probeActive =
        missingSlots.isNotEmpty() &&
            sourceState != ForwardMediaSourceState.Invalid &&
            (sourceState == ForwardMediaSourceState.Valid || settledForContext)
    val probeKey =
        listOf(request.requestId, account, generation, revision, missingSlots, probeActive, freshnessMs, lifecycle)
    LaunchedEffect(probeKey, trackers.probeRecoveryEpoch.intValue) {
        if (probeActive) {
            trackers.observeProbe(account, generation, revision, missingSlots, freshnessMs, lifecycle, mediaPayloads)
        }
    }
    val text = rememberRestoredTextForwardValidation(appState, controller, request)
    val gate =
        restoredForwardGateState(sourceState, missingSlots, trackers.probeVerdict.value, account, generation, revision)
    return RestoredForwardValidationState(
        gate = gate.withTextSource(text.sourceState),
        payloads = text.payloads,
        canSubmit = { trackers.canSubmit(mediaPayloads) && text.canSubmit() },
        // Text is checked last, so a text source deleted while the media probes run cannot pass on an older verdict.
        verifySubmit =
            combineRestoredSubmitChecks(
                trackers.verifySubmit(mediaPayloads, pendingPayloads, account, generation),
                text.verifySubmit,
            ),
    )
}

/** Combined confirm/discard gate derived from live/off-window source state and native probe settlement. */
internal data class RestoredForwardGateState(
    val confirmEnabled: Boolean,
    val shouldDiscard: Boolean,
)

/** Derives confirm and discard flags for [RestoredForwardMediaSheetHost]. */
@Suppress("LongParameterList")
internal fun restoredForwardGateState(
    sourceState: ForwardMediaSourceState,
    missingSlots: List<ForwardLocalAttachmentSlot>,
    probeVerdict: RestoredProbeVerdict?,
    account: String?,
    generation: Int,
    revision: Long,
): RestoredForwardGateState {
    val settled = probeVerdict?.takeIf { it.matches(account, generation, revision, missingSlots) }
    val settledMiss = settled != null && settled.authoritative && !settled.satisfies(missingSlots)
    val awaitingProbe = missingSlots.isNotEmpty() && settled?.satisfies(missingSlots) != true
    return RestoredForwardGateState(
        confirmEnabled = sourceState == ForwardMediaSourceState.Valid && !awaitingProbe,
        shouldDiscard = sourceState == ForwardMediaSourceState.Invalid || settledMiss,
    )
}

/** Builds an off-main pre-submit verifier when restored rows are off-window or rely on native-retained bytes. */
@Suppress("LongParameterList")
internal fun restoredVerifySubmit(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    payloads: List<ForwardMessagePayload>,
    mediaPayloads: List<ForwardMessagePayload.Media>,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    account: String?,
    generation: Int,
    trackers: RestoredForwardTrackers,
): (suspend () -> Boolean)? =
    if (mediaPayloads.isNotEmpty() ||
        pendingPayloads.isNotEmpty() ||
        payloadsNeedNativeSubmitVerification(payloads, controller)
    ) {
        {
            verifyRestoredForwardForSubmit(
                appState,
                controller,
                account,
                generation,
                mediaPayloads,
                trackers,
            )
        }
    } else {
        null
    }

/** Revalidates live owner, authoritative media state and settled local bytes when confirming a restored picker. */
@Suppress("LongParameterList")
internal fun canSubmitRestoredForward(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
    mediaPayloads: List<ForwardMessagePayload.Media>,
    offWindowVerdict: RestoredSourceVerdict?,
    probeVerdict: RestoredProbeVerdict?,
): Boolean {
    val account = appState.activeAccountRef
    val ownerMatches = account != null && account == request.sourceAccountRef
    val generation = appState.runtimeGeneration
    val liveRevision = appState.mediaCacheRevision.value
    val liveSourceState = restoredMediaSourceState(controller, mediaPayloads)
    val pendingPayloads = pendingRestoredMediaPayloads(controller, mediaPayloads, liveSourceState)
    val effectiveSourceState =
        offWindowVerdict?.resolve(liveSourceState, pendingPayloads, account, generation)
            ?: liveSourceState
    return ownerMatches &&
        effectiveSourceState == ForwardMediaSourceState.Valid &&
        mediaPayloads.all { payload ->
            val nativeOnly = payload.nativeOnlyForwardSlots()
            payload.localForwardSlots().all { slot ->
                (slot !in nativeOnly && controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)) ||
                    probeVerdict?.authorizes(account, generation, liveRevision, slot) == true
            }
        }
}
