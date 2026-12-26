package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.ForwardLocalSlotProbeOutcome
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardNativeSlotVerdict
import dev.ipf.whitenoise.android.state.awaitNextForwardFreshnessCheck
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.forwardNativeOnlyCandidateIndices
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.nativeOnlyForwardSlots
import dev.ipf.whitenoise.android.state.nativeSourceMessageIdsByMessage
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentSlotsWithStatus
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import kotlinx.coroutines.delay

/**
 * Runs off-main batch native probing with bounded retry on indeterminate errors (preserving open picker state
 * while confirmation stays disabled) and refreshes native-only hits periodically while mounted.
 */
@Suppress("LongParameterList")
internal suspend fun reconcileBatchNativeSlotsOffMain(
    controller: ConversationController,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    timeline: ConversationTimelineSelectionIndex,
    pendingTimelineRemovedMessageIds: Set<String>,
    eligibilityNowSeconds: ULong,
    liveMissingSlots: List<ForwardLocalAttachmentSlot>,
    observedRevision: Long?,
    owner: Pair<String?, Int>,
    provisionalNative: Map<String, Set<Int>>,
    probeState: ConversationBatchActionStates,
    freshnessIntervalMs: Long,
    lifecycle: Lifecycle?,
) {
    val sameContext = {
        val liveRevision = controller.appState.mediaCacheRevision.value
        controller.appState.activeAccountRef == owner.first &&
            controller.appState.runtimeGeneration == owner.second &&
            (observedRevision == null || liveRevision == observedRevision)
    }
    val epochBeforeProbe = probeState.confirmProbeEpoch
    val nativeOnlySlots =
        collectBatchNativeOnlySlots(selectedMessages.keys, selectedMessages, timeline, controller, probeState)
    val sourceIds = batchSourceMessageIds(selectedMessages, probeState)
    probeState.forwardProbeInFlight.value = true
    val outcome =
        try {
            probeBatchSlotsWithRetry(controller, liveMissingSlots, nativeOnlySlots, sourceIds, sameContext)
        } finally {
            probeState.forwardProbeInFlight.value = false
        }
    if (!sameContext()) return
    val staleAgainstConfirm = probeState.confirmProbeEpoch != epochBeforeProbe
    if (!staleAgainstConfirm) {
        applyBatchProbeOutcome(
            controller,
            selectedMessages,
            timeline,
            pendingTimelineRemovedMessageIds,
            eligibilityNowSeconds,
            liveMissingSlots,
            observedRevision,
            owner,
            provisionalNative,
            outcome,
            probeState,
        )
    }
    refreshMountedBatchNativeSlots(
        controller,
        selectedMessages,
        timeline,
        pendingTimelineRemovedMessageIds,
        eligibilityNowSeconds,
        liveMissingSlots,
        observedRevision,
        owner,
        provisionalNative,
        initialKeepRefreshing = freshnessIntervalMs > 0L,
        probeState,
        freshnessIntervalMs,
        lifecycle,
        sameContext,
    )
}

/** Periodically re-probes mounted native-only batch hits so hourly Keep media eviction revokes eligibility. */
@Suppress("LongParameterList")
private suspend fun refreshMountedBatchNativeSlots(
    controller: ConversationController,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    timeline: ConversationTimelineSelectionIndex,
    pendingTimelineRemovedMessageIds: Set<String>,
    eligibilityNowSeconds: ULong,
    liveMissingSlots: List<ForwardLocalAttachmentSlot>,
    observedRevision: Long?,
    owner: Pair<String?, Int>,
    provisionalNative: Map<String, Set<Int>>,
    initialKeepRefreshing: Boolean,
    probeState: ConversationBatchActionStates,
    freshnessIntervalMs: Long,
    lifecycle: Lifecycle?,
    sameContext: () -> Boolean,
) {
    var keepRefreshing = initialKeepRefreshing && freshnessIntervalMs > 0L
    while (keepRefreshing) {
        awaitNextForwardFreshnessCheck(freshnessIntervalMs, lifecycle)
        val nativeOnlySlots =
            if (sameContext()) {
                collectBatchNativeOnlySlots(selectedMessages.keys, selectedMessages, timeline, controller, probeState)
            } else {
                emptySet()
            }
        val currentMissing =
            if (sameContext()) {
                liveMissingSlots.filter { slot ->
                    slot.messageIdHex in selectedMessages &&
                        (
                            slot in nativeOnlySlots ||
                                !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
                        )
                }
            } else {
                emptyList()
            }
        if (currentMissing.isEmpty()) {
            keepRefreshing = false
        } else {
            val epochBeforeProbe = probeState.confirmProbeEpoch
            val sourceIds = batchSourceMessageIds(selectedMessages, probeState)
            val outcome = probeBatchSlotsWithRetry(controller, currentMissing, nativeOnlySlots, sourceIds, sameContext)
            if (sameContext()) {
                if (probeState.confirmProbeEpoch == epochBeforeProbe) {
                    applyBatchProbeOutcome(
                        controller,
                        selectedMessages,
                        timeline,
                        pendingTimelineRemovedMessageIds,
                        eligibilityNowSeconds,
                        currentMissing,
                        observedRevision,
                        owner,
                        provisionalNative,
                        outcome,
                        probeState,
                    )
                }
                keepRefreshing = freshnessIntervalMs > 0L
            } else {
                keepRefreshing = false
            }
        }
    }
}

/**
 * Derives preserved native availability for indeterminate outcomes from last-known hits and provisional indices,
 * strictly excluding any slot with an authoritative miss under [owner] and [revision].
 */
private fun preservedBatchNativeIndices(
    probeState: ConversationBatchActionStates,
    owner: Pair<String?, Int>,
    revision: Long,
    provisionalNative: Map<String, Set<Int>>,
    availableSlots: Set<ForwardLocalAttachmentSlot>,
): Map<String, Set<Int>> {
    val result = linkedMapOf<String, MutableSet<Int>>()
    val addIfNotAuthoritativeMiss = { slot: ForwardLocalAttachmentSlot ->
        if (!probeState.isAuthoritativeMiss(slot, owner, revision)) {
            result.getOrPut(slot.messageIdHex) { mutableSetOf() } += slot.attachmentIndex
        }
    }
    probeState.lastKnownAvailableNativeSlots.forEach(addIfNotAuthoritativeMiss)
    availableSlots.forEach(addIfNotAuthoritativeMiss)
    provisionalNative.forEach { (messageId, indices) ->
        indices.forEach { index ->
            addIfNotAuthoritativeMiss(ForwardLocalAttachmentSlot(messageId, index))
        }
    }
    return result
}

/** Retries an indeterminate batch native probe with bounded backoff while owner and cache revision hold. */
internal suspend fun probeBatchSlotsWithRetry(
    controller: ConversationController,
    slots: List<ForwardLocalAttachmentSlot>,
    nativeOnlySlots: Set<ForwardLocalAttachmentSlot> = emptySet(),
    sourceMessageIdByMessage: Map<String, String> = emptyMap(),
    sameContext: () -> Boolean,
): ForwardLocalSlotProbeOutcome {
    var outcome =
        controller.resolveLocalForwardAttachmentSlotsWithStatus(slots, nativeOnlySlots, sourceMessageIdByMessage)
    var attempt = 0
    while (
        !outcome.authoritative &&
        !outcome.available.containsAll(slots) &&
        attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
    ) {
        delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
        if (!sameContext()) break
        outcome =
            controller.resolveLocalForwardAttachmentSlotsWithStatus(slots, nativeOnlySlots, sourceMessageIdByMessage)
        attempt++
    }
    return outcome
}

/** Groups available native slots by message id for batch selection projection. */
private fun batchIndicesByMessage(slots: Set<ForwardLocalAttachmentSlot>): Map<String, Set<Int>> =
    slots.groupBy({ it.messageIdHex }, { it.attachmentIndex }).mapValues { (_, indices) -> indices.toSet() }

/** Maps selected and retained off-window batch media payloads to their carried native source message IDs. */
private fun batchSourceMessageIds(
    selectedMessages: Map<String, BatchMessageSelection>,
    probeState: ConversationBatchActionStates,
): Map<String, String> =
    (
        selectedMessages.values.mapNotNull { it.action.forwardPayload as? ForwardMessagePayload.Media } +
            probeState.retainedOffWindowMediaByMessage.values
    ).nativeSourceMessageIdsByMessage()

/** Records batch slot verdicts and reconciles selection without dropping open indeterminate pickers. */
@Suppress("LongParameterList")
private fun applyBatchProbeOutcome(
    controller: ConversationController,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    timeline: ConversationTimelineSelectionIndex,
    pendingTimelineRemovedMessageIds: Set<String>,
    eligibilityNowSeconds: ULong,
    queriedSlots: List<ForwardLocalAttachmentSlot>,
    observedRevision: Long?,
    owner: Pair<String?, Int>,
    provisionalNative: Map<String, Set<Int>>,
    outcome: ForwardLocalSlotProbeOutcome,
    probeState: ConversationBatchActionStates,
) {
    val settledRevision = observedRevision ?: controller.appState.mediaCacheRevision.value
    var recordedAuthoritativeMiss = false
    queriedSlots.forEach { slot ->
        val existingAuthoritativeMiss = probeState.isAuthoritativeMiss(slot, owner, settledRevision)
        if (outcome.authoritative || !existingAuthoritativeMiss) {
            probeState.settledNativeSlots[slot] =
                ForwardNativeSlotVerdict(
                    accountRef = owner.first,
                    runtimeGeneration = owner.second,
                    revision = settledRevision,
                    available = slot in outcome.available,
                    authoritative = outcome.authoritative,
                )
        }
        if (outcome.authoritative) {
            if (slot in outcome.available) {
                probeState.lastKnownAvailableNativeSlots += slot
            } else {
                probeState.lastKnownAvailableNativeSlots -= slot
                recordedAuthoritativeMiss = true
            }
        }
    }
    if (recordedAuthoritativeMiss) probeState.observerMissEpoch++
    val nativeByMessage =
        if (outcome.authoritative) {
            batchIndicesByMessage(outcome.available)
        } else {
            preservedBatchNativeIndices(probeState, owner, settledRevision, provisionalNative, outcome.available)
        }
    applyBatchSelectionReconciliation(
        controller,
        selectedMessages,
        timeline,
        pendingTimelineRemovedMessageIds,
        eligibilityNowSeconds,
        nativeByMessage,
        probeState,
    )
}

/** Collects slots across [selectedIds] that lack a parsed remote descriptor and require native retention. */
internal fun collectBatchNativeOnlySlots(
    selectedIds: Set<String>,
    selectedMessages: Map<String, BatchMessageSelection>,
    timeline: ConversationTimelineSelectionIndex,
    controller: ConversationController,
    probeState: ConversationBatchActionStates,
): Set<ForwardLocalAttachmentSlot> =
    buildSet {
        selectedIds.forEach { id ->
            val row = timeline.visibleRowsByMessageId[id]
            if (row != null) {
                controller.forwardNativeOnlyCandidateIndices(row).forEach { index ->
                    add(ForwardLocalAttachmentSlot(id, index))
                }
            } else {
                val retainedMedia =
                    (selectedMessages[id]?.action?.forwardPayload as? ForwardMessagePayload.Media)
                        ?: probeState.retainedOffWindowMediaByMessage[id]
                retainedMedia?.nativeOnlyForwardSlots()?.let(::addAll)
            }
        }
    }

/** Collects locator-less and rejected local-only media slots requiring native verification across selected rows. */
internal fun collectMissingBatchNativeForwardSlots(
    selectedIds: Set<String>,
    selectedMessages: Map<String, BatchMessageSelection>,
    timeline: ConversationTimelineSelectionIndex,
    controller: ConversationController,
    probeState: ConversationBatchActionStates,
): List<ForwardLocalAttachmentSlot> =
    buildList {
        selectedIds.forEach { id ->
            if (id in controller.deletedMessageIds) return@forEach
            val row = timeline.visibleRowsByMessageId[id]
            val visible = timeline.selectableMessages[id]
            if (row != null && visible != null) {
                if (!visible.action.forwardingUsesMediaCache) return@forEach
                val nativeOnly = controller.forwardNativeOnlyCandidateIndices(row)
                controller.forwardLocalCandidateIndices(row).forEach { index ->
                    if (index in nativeOnly || !controller.hasCachedAttachment(id, index)) {
                        add(ForwardLocalAttachmentSlot(id, index))
                    }
                }
            } else {
                val retainedMedia =
                    (
                        selectedMessages[id]
                            ?.takeIf { it.action.forwardingUsesMediaCache }
                            ?.action
                            ?.forwardPayload as? ForwardMessagePayload.Media
                    ) ?: probeState.retainedOffWindowMediaByMessage[id]
                val nativeOnly = retainedMedia?.nativeOnlyForwardSlots().orEmpty()
                retainedMedia?.localForwardSlots()?.forEach { slot ->
                    val needsNative =
                        slot in nativeOnly || !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
                    if (needsNative) {
                        add(slot)
                    }
                }
            }
        }
    }

/** Prunes retained media and slot verdicts when a visible row leaves forward eligibility for non-cache reasons. */
@Suppress("LongParameterList")
internal fun updateRetainedBatchMediaForVisibleRow(
    id: String,
    refreshed: BatchMessageSelection,
    controller: ConversationController,
    eligibilityNowSeconds: ULong,
    probeState: ConversationBatchActionStates,
) {
    val freshMedia = refreshed.action.forwardPayload as? ForwardMessagePayload.Media
    if (freshMedia != null) {
        probeState.retainedOffWindowMediaByMessage[id] = freshMedia
        return
    }
    val retained = probeState.retainedOffWindowMediaByMessage[id]
    val localCandidateBlocked =
        refreshed.action.forwardBlockedReason == ForwardBlockedReason.UnavailableAttachment ||
            (
                refreshed.action.forwardBlockedReason == ForwardBlockedReason.MalformedAttachment &&
                    (
                        retained?.nativeOnlyForwardSlots()?.isNotEmpty() == true ||
                            (retained == null && refreshed.action.hasForwardableLocalMediaCandidates)
                    )
            )
    val temporaryCacheMiss =
        localCandidateBlocked &&
            (
                retained == null ||
                    controller.validateLiveMediaForwardPayload(
                        retained,
                        allowOffWindowRetained = false,
                        nowSeconds = eligibilityNowSeconds,
                    ) == ForwardMediaSourceState.Valid
            )
    if (!temporaryCacheMiss) {
        probeState.clearMessageNativeState(id)
    }
}

/** Revalidates and recovers a retained off-window media selection against live edits, expiry and local bytes. */
@Suppress("LongParameterList")
internal fun reconcileOffWindowSelection(
    messageId: String,
    snapshot: BatchMessageSelection,
    controller: ConversationController,
    eligibilityNowSeconds: ULong,
    nativeIndices: Set<Int>,
    probeState: ConversationBatchActionStates,
): BatchMessageSelection? {
    val media =
        (snapshot.action.forwardPayload as? ForwardMessagePayload.Media)
            ?: probeState.retainedOffWindowMediaByMessage[messageId]
            ?: return null
    val sourceState =
        controller.validateLiveMediaForwardPayload(
            media,
            allowOffWindowRetained = true,
            nowSeconds = eligibilityNowSeconds,
        )
    if (sourceState == ForwardMediaSourceState.Invalid) {
        probeState.clearMessageNativeState(messageId)
    }
    val nativeOnly = media.nativeOnlyForwardSlots()
    val bytesReady =
        media.localForwardSlots().all { slot ->
            (slot !in nativeOnly && controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)) ||
                slot.attachmentIndex in nativeIndices
        }
    return if (sourceState == ForwardMediaSourceState.Valid && bytesReady) {
        snapshot
            .takeIf { it.action.forwardPayload != media }
            ?.copy(action = snapshot.action.copy(forwardPayload = media, forwardBlockedReason = null))
    } else {
        snapshot
            .takeIf { it.action.forwardPayload != null }
            ?.copy(
                action =
                    snapshot.action.copy(
                        forwardPayload = null,
                        forwardBlockedReason = ForwardBlockedReason.UnavailableAttachment,
                    ),
            )
    }
}
