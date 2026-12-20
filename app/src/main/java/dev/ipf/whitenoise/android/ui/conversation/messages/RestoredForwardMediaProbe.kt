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
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentSlotsWithStatus
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.state.validateOffWindowMediaForwardPayload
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
        ): RestoredProbeVerdict? {
            val alreadyAuthoritative =
                !forceRefresh &&
                    existing != null &&
                    existing.matches(account, generation, queriedRevision, missingSlots) &&
                    existing.authoritative
            if (alreadyAuthoritative) return existing
            val sameContext = {
                appState.activeAccountRef == account &&
                    appState.runtimeGeneration == generation &&
                    appState.mediaCacheRevision.value == queriedRevision
            }
            var outcome = controller.resolveLocalForwardAttachmentSlotsWithStatus(missingSlots)
            var attempt = 0
            while (
                !outcome.authoritative &&
                !outcome.available.containsAll(missingSlots) &&
                attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
            ) {
                delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
                if (!sameContext()) break
                outcome = controller.resolveLocalForwardAttachmentSlotsWithStatus(missingSlots)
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
                existing
            }
        }
    }
}

/** Off-window source validation outcomes for restored media payloads, bound to one account and runtime generation. */
internal data class RestoredSourceVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val outcomesByMessageId: Map<String, ForwardOffWindowSourceOutcome>,
    val verifiedViaMdk: Set<String> = emptySet(),
) {
    /** Aggregates off-window outcomes with live controller state (Invalid > Pending > Valid). */
    fun resolve(
        liveState: ForwardMediaSourceState,
        pendingPayloads: List<ForwardMessagePayload.Media>,
        account: String?,
        generation: Int,
    ): ForwardMediaSourceState =
        when {
            liveState != ForwardMediaSourceState.Pending -> liveState
            accountRef != account || runtimeGeneration != generation -> ForwardMediaSourceState.Pending
            pendingPayloads.any {
                outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Invalid
            } -> ForwardMediaSourceState.Invalid
            pendingPayloads.all { outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Valid } ->
                ForwardMediaSourceState.Valid
            else -> ForwardMediaSourceState.Pending
        }

    /** True when any pending payload settled transiently as indeterminate and should retry while mounted. */
    fun hasIndeterminate(pendingPayloads: List<ForwardMessagePayload.Media>): Boolean =
        pendingPayloads.any { payload ->
            outcomesByMessageId[payload.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Indeterminate
        }

    companion object {
        /** Validates one off-window payload with bounded retry, returning `(outcome, usedMdk)` or null if stale. */
        suspend fun validateSingle(
            controller: ConversationController,
            payload: ForwardMessagePayload.Media,
            isOwned: () -> Boolean,
        ): Pair<ForwardOffWindowSourceOutcome, Boolean>? {
            if (!isOwned()) return null
            val isOffWindow = {
                controller.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false) ==
                    ForwardMediaSourceState.Pending
            }
            var usedMdk = isOffWindow()
            var result = controller.validateOffWindowMediaForwardPayload(payload)
            var attempt = 0
            while (
                result == ForwardOffWindowSourceOutcome.Indeterminate &&
                attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
            ) {
                delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
                if (!isOwned()) break
                usedMdk = isOffWindow()
                result = controller.validateOffWindowMediaForwardPayload(payload)
                attempt++
            }
            return if (isOwned()) result to usedMdk else null
        }
    }
}

/** Validates off-window restored media sources and keeps retrying periodically while any verdict is indeterminate. */
@Suppress("LongParameterList")
private suspend fun observeRestoredSourceValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
    freshnessIntervalMs: Long,
    offWindowVerdictState: MutableState<RestoredSourceVerdict?>,
) {
    var verdict = validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads)
    if (verdict != null) offWindowVerdictState.value = verdict
    var keepRetrying = verdict != null && verdict.hasIndeterminate(pendingPayloads) && freshnessIntervalMs > 0L
    while (keepRetrying) {
        delay(freshnessIntervalMs)
        val sameOwner = appState.activeAccountRef == account && appState.runtimeGeneration == generation
        if (sameOwner) {
            verdict = validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads)
            if (verdict != null) offWindowVerdictState.value = verdict
            keepRetrying = verdict != null && verdict.hasIndeterminate(pendingPayloads)
        } else {
            keepRetrying = false
        }
    }
}

/** Validates off-window restored media sources independently through MDK with bounded retry on transient errors. */
internal suspend fun validatePendingRestoredSources(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    account: String?,
    generation: Int,
    pendingPayloads: List<ForwardMessagePayload.Media>,
): RestoredSourceVerdict? {
    val outcomes = linkedMapOf<String, ForwardOffWindowSourceOutcome>()
    val verifiedViaMdk = mutableSetOf<String>()
    val isOwned = { appState.activeAccountRef == account && appState.runtimeGeneration == generation }
    for (payload in pendingPayloads) {
        val settled = RestoredSourceVerdict.validateSingle(controller, payload, isOwned) ?: return null
        outcomes[payload.sourceMessageIdHex] = settled.first
        if (settled.second && settled.first == ForwardOffWindowSourceOutcome.Valid) {
            verifiedViaMdk += payload.sourceMessageIdHex
        }
    }
    return RestoredSourceVerdict(account, generation, outcomes, verifiedViaMdk)
}

/** Aggregates tri-state live validation across restored media payloads (Invalid > Pending > Valid). */
internal fun restoredMediaSourceState(
    controller: ConversationController,
    mediaPayloads: List<ForwardMessagePayload.Media>,
): ForwardMediaSourceState {
    var anyPending = false
    for (media in mediaPayloads) {
        when (controller.validateLiveMediaForwardPayload(media, allowOffWindowRetained = false)) {
            ForwardMediaSourceState.Invalid -> return ForwardMediaSourceState.Invalid
            ForwardMediaSourceState.Pending -> anyPending = true
            ForwardMediaSourceState.Valid -> Unit
        }
    }
    return if (anyPending) ForwardMediaSourceState.Pending else ForwardMediaSourceState.Valid
}

/** Returns only those restored media payloads whose live source state is still pending off-window validation. */
internal fun pendingRestoredMediaPayloads(
    controller: ConversationController,
    mediaPayloads: List<ForwardMessagePayload.Media>,
    liveSourceState: ForwardMediaSourceState,
): List<ForwardMessagePayload.Media> =
    if (liveSourceState == ForwardMediaSourceState.Pending) {
        mediaPayloads.filter {
            controller.validateLiveMediaForwardPayload(it, allowOffWindowRetained = false) ==
                ForwardMediaSourceState.Pending
        }
    } else {
        emptyList()
    }

/** Returns locator-less slots on [mediaPayloads] currently absent from Android's host caches. */
internal fun missingRestoredForwardSlots(
    controller: ConversationController,
    mediaPayloads: List<ForwardMessagePayload.Media>,
): List<ForwardLocalAttachmentSlot> =
    mediaPayloads
        .flatMap { it.localForwardSlots() }
        .distinct()
        .filterNot { controller.hasCachedAttachment(it.messageIdHex, it.attachmentIndex) }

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
    probeVerdictState: MutableState<RestoredProbeVerdict?>,
) {
    var current =
        RestoredProbeVerdict.probe(
            appState,
            controller,
            account,
            generation,
            queriedRevision,
            missingSlots,
            probeVerdictState.value,
        )
    probeVerdictState.value = current
    var keepRefreshing = current?.needsFreshnessRefresh() == true && freshnessIntervalMs > 0L
    while (keepRefreshing) {
        delay(freshnessIntervalMs)
        val sameContext =
            appState.activeAccountRef == account &&
                appState.runtimeGeneration == generation &&
                appState.mediaCacheRevision.value == queriedRevision
        if (sameContext) {
            current =
                RestoredProbeVerdict.probe(
                    appState,
                    controller,
                    account,
                    generation,
                    queriedRevision,
                    missingSlots,
                    current,
                    forceRefresh = true,
                )
            probeVerdictState.value = current
            keepRefreshing = current?.needsFreshnessRefresh() == true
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

    /** Runs off-window source validation with periodic recovery while any verdict is indeterminate. */
    suspend fun observeSource(
        account: String,
        generation: Int,
        pendingPayloads: List<ForwardMessagePayload.Media>,
        freshnessMs: Long,
    ) = observeRestoredSourceValidation(
        appState,
        controller,
        account,
        generation,
        pendingPayloads,
        freshnessMs,
        offWindowVerdict,
    )

    /** Runs native availability probing with bounded retry and periodic freshness/recovery ticks. */
    suspend fun observeProbe(
        account: String?,
        generation: Int,
        revision: Long,
        missingSlots: List<ForwardLocalAttachmentSlot>,
        freshnessMs: Long,
    ) = observeRestoredProbeLifecycle(
        appState,
        controller,
        account,
        generation,
        revision,
        missingSlots,
        freshnessMs,
        probeVerdict,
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
    val liveSourceState = restoredMediaSourceState(controller, mediaPayloads)
    if (liveSourceState == ForwardMediaSourceState.Invalid) return false
    val pendingPayloads = pendingRestoredMediaPayloads(controller, mediaPayloads, liveSourceState)
    if (pendingPayloads.isNotEmpty()) {
        if (account == null) return false
        val freshSource =
            validatePendingRestoredSources(appState, controller, account, generation, pendingPayloads)
                ?: return false
        trackers.offWindowVerdict.value = freshSource
        if (freshSource.hasIndeterminate(pendingPayloads)) {
            trackers.sourceRecoveryEpoch.intValue += 1
        }
        if (freshSource.resolve(liveSourceState, pendingPayloads, account, generation) !=
            ForwardMediaSourceState.Valid
        ) {
            return false
        }
    }
    val liveRevision = appState.mediaCacheRevision.value
    val liveMissing = missingRestoredForwardSlots(controller, mediaPayloads)
    if (liveMissing.isEmpty()) return true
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
        )
    trackers.probeVerdict.value = refreshed
    if (refreshed != null && !refreshed.authoritative) {
        trackers.probeRecoveryEpoch.intValue += 1
    }
    return refreshed != null &&
        refreshed.matches(account, generation, liveRevision, liveMissing) &&
        refreshed.satisfies(liveMissing)
}

/** Snapshot of restored media validation, confirmation gating and pre-submit verification. */
internal class RestoredForwardValidationState(
    val gate: RestoredForwardGateState,
    val canSubmit: () -> Boolean,
    val verifySubmit: (suspend () -> Boolean)?,
)

/** Runs off-window source validation, native probing and freshness tracking for [RestoredForwardMediaSheetHost]. */
@Composable
internal fun rememberRestoredForwardValidation(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    request: PendingForwardRequest,
): RestoredForwardValidationState {
    val mediaPayloads = remember(request) { request.payloads.filterIsInstance<ForwardMessagePayload.Media>() }
    val revision by appState.mediaCacheRevision.collectAsState()
    val freshnessMs = LocalForwardNativeFreshnessIntervalMs.current
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val liveSourceState = restoredMediaSourceState(controller, mediaPayloads)
    val pendingPayloads = pendingRestoredMediaPayloads(controller, mediaPayloads, liveSourceState)
    val trackers =
        remember(request.requestId, appState, controller) { RestoredForwardTrackers(appState, controller, request) }
    val sourceKey = listOf(request.requestId, account, generation, pendingPayloads, freshnessMs)
    LaunchedEffect(sourceKey, trackers.sourceRecoveryEpoch.intValue) {
        if (pendingPayloads.isNotEmpty() && account != null) {
            trackers.observeSource(account, generation, pendingPayloads, freshnessMs)
        }
    }
    val sourceState =
        trackers.offWindowVerdict.value?.resolve(liveSourceState, pendingPayloads, account, generation)
            ?: liveSourceState
    val missingSlots = missingRestoredForwardSlots(controller, mediaPayloads)
    val probeKey = listOf(request.requestId, account, generation, revision, missingSlots, sourceState, freshnessMs)
    LaunchedEffect(probeKey, trackers.probeRecoveryEpoch.intValue) {
        if (missingSlots.isNotEmpty() && sourceState == ForwardMediaSourceState.Valid) {
            trackers.observeProbe(account, generation, revision, missingSlots, freshnessMs)
        }
    }
    val gate =
        restoredForwardGateState(sourceState, missingSlots, trackers.probeVerdict.value, account, generation, revision)
    return RestoredForwardValidationState(
        gate = gate,
        canSubmit = { trackers.canSubmit(mediaPayloads) },
        verifySubmit = trackers.verifySubmit(mediaPayloads, pendingPayloads, account, generation),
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
    if (pendingPayloads.isNotEmpty() || payloadsNeedNativeSubmitVerification(payloads, controller)) {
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
        offWindowVerdict?.resolve(liveSourceState, pendingPayloads, account, generation) ?: liveSourceState
    return ownerMatches &&
        effectiveSourceState == ForwardMediaSourceState.Valid &&
        mediaPayloads.all { payload ->
            payload.localForwardSlots().all { slot ->
                controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex) ||
                    probeVerdict?.authorizes(account, generation, liveRevision, slot) == true
            }
        }
}
