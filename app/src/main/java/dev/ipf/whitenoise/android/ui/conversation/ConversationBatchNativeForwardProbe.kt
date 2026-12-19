package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.SnapshotStateMap
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS
import dev.ipf.whitenoise.android.state.FORWARD_INDETERMINATE_RETRY_LIMIT
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.ForwardLocalSlotProbeOutcome
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardNativeSlotVerdict
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.localForwardSlots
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
) {
    val sameContext = {
        val liveRevision = controller.appState.mediaCacheRevision.value
        controller.appState.activeAccountRef == owner.first &&
            controller.appState.runtimeGeneration == owner.second &&
            (observedRevision == null || liveRevision == observedRevision)
    }
    probeState.forwardProbeInFlight.value = true
    var outcome =
        try {
            probeBatchSlotsWithRetry(controller, liveMissingSlots, sameContext)
        } finally {
            probeState.forwardProbeInFlight.value = false
        }
    if (!sameContext()) return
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
        outcome,
        probeState,
        freshnessIntervalMs,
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
    initialOutcome: ForwardLocalSlotProbeOutcome,
    probeState: ConversationBatchActionStates,
    freshnessIntervalMs: Long,
    sameContext: () -> Boolean,
) {
    var outcome = initialOutcome
    var fallbackProvisional =
        if (outcome.authoritative) {
            emptyMap()
        } else {
            mergeBatchNativeIndices(provisionalNative, batchIndicesByMessage(outcome.available))
        }
    var keepRefreshing = (outcome.available.isNotEmpty() || !outcome.authoritative) && freshnessIntervalMs > 0L
    while (keepRefreshing) {
        delay(freshnessIntervalMs)
        val currentMissing =
            if (sameContext()) {
                liveMissingSlots.filter { slot ->
                    slot.messageIdHex in selectedMessages &&
                        !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
                }
            } else {
                emptyList()
            }
        if (currentMissing.isEmpty()) {
            keepRefreshing = false
        } else {
            outcome = probeBatchSlotsWithRetry(controller, currentMissing, sameContext)
            if (sameContext()) {
                val settledRevision = observedRevision ?: controller.appState.mediaCacheRevision.value
                val liveConfirmed =
                    confirmedBatchNativeIndices(probeState, owner, settledRevision, fallbackProvisional)
                applyBatchProbeOutcome(
                    controller,
                    selectedMessages,
                    timeline,
                    pendingTimelineRemovedMessageIds,
                    eligibilityNowSeconds,
                    currentMissing,
                    observedRevision,
                    owner,
                    liveConfirmed,
                    outcome,
                    probeState,
                )
                if (outcome.authoritative) {
                    fallbackProvisional = emptyMap()
                }
                keepRefreshing = outcome.available.isNotEmpty() || !outcome.authoritative
            } else {
                keepRefreshing = false
            }
        }
    }
}

/** True when [this] settled authoritatively for the active [owner] and cache [revision]. */
private fun ForwardNativeSlotVerdict.isAuthoritativeFor(
    owner: Pair<String?, Int>,
    revision: Long,
): Boolean {
    val sameOwner = accountRef == owner.first && runtimeGeneration == owner.second
    return sameOwner && this.revision == revision && authoritative
}

/**
 * Derives currently confirmed native indices from [probeState]'s authoritative verdicts (including confirm-time
 * updates), falling back to [fallbackProvisional] only for messages with no authoritative verdict yet.
 */
private fun confirmedBatchNativeIndices(
    probeState: ConversationBatchActionStates,
    owner: Pair<String?, Int>,
    revision: Long,
    fallbackProvisional: Map<String, Set<Int>>,
): Map<String, Set<Int>> {
    val authoritativeMessages = mutableSetOf<String>()
    val confirmed = linkedMapOf<String, MutableSet<Int>>()
    probeState.settledNativeSlots.forEach { (slot, verdict) ->
        if (verdict.isAuthoritativeFor(owner, revision)) {
            authoritativeMessages += slot.messageIdHex
            if (verdict.available) {
                confirmed.getOrPut(slot.messageIdHex) { mutableSetOf() } += slot.attachmentIndex
            }
        }
    }
    fallbackProvisional.forEach { (messageId, indices) ->
        if (messageId !in authoritativeMessages) {
            confirmed.getOrPut(messageId) { mutableSetOf() } += indices
        }
    }
    return confirmed
}

/** Retries an indeterminate batch native probe with bounded backoff while owner and cache revision hold. */
internal suspend fun probeBatchSlotsWithRetry(
    controller: ConversationController,
    slots: List<ForwardLocalAttachmentSlot>,
    sameContext: () -> Boolean,
): ForwardLocalSlotProbeOutcome {
    var outcome = controller.resolveLocalForwardAttachmentSlotsWithStatus(slots)
    var attempt = 0
    while (
        !outcome.authoritative &&
        !outcome.available.containsAll(slots) &&
        attempt < FORWARD_INDETERMINATE_RETRY_LIMIT
    ) {
        delay(FORWARD_INDETERMINATE_RETRY_BASE_DELAY_MS * (attempt + 1))
        if (!sameContext()) break
        outcome = controller.resolveLocalForwardAttachmentSlotsWithStatus(slots)
        attempt++
    }
    return outcome
}

/** Groups available native slots by message id for batch selection projection. */
private fun batchIndicesByMessage(slots: Set<ForwardLocalAttachmentSlot>): Map<String, Set<Int>> =
    slots.groupBy({ it.messageIdHex }, { it.attachmentIndex }).mapValues { (_, indices) -> indices.toSet() }

/** Merges previously confirmed and newly resolved native indices per message id. */
private fun mergeBatchNativeIndices(
    base: Map<String, Set<Int>>,
    extra: Map<String, Set<Int>>,
): Map<String, Set<Int>> =
    buildMap {
        (base.keys + extra.keys).forEach { messageId ->
            put(messageId, base[messageId].orEmpty() + extra[messageId].orEmpty())
        }
    }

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
    queriedSlots.forEach { slot ->
        val existing = probeState.settledNativeSlots[slot]
        val existingAuthoritativeMiss =
            existing?.isAuthoritativeFor(owner, settledRevision) == true && !existing.available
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
    }
    val resolvedByMessage = batchIndicesByMessage(outcome.available)
    val nativeByMessage =
        if (outcome.authoritative) {
            resolvedByMessage
        } else {
            // Preserve previously confirmed indices so an indeterminate error keeps the open picker alive.
            mergeBatchNativeIndices(provisionalNative, resolvedByMessage)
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

/** Collects locator-less media slots missing from host caches across both visible and off-window selected rows. */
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
                controller.forwardLocalCandidateIndices(row).forEach { index ->
                    if (!controller.hasCachedAttachment(id, index)) {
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
                retainedMedia?.localForwardSlots()?.forEach { slot ->
                    if (!controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)) {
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
    val temporaryCacheMiss =
        refreshed.action.forwardBlockedReason == ForwardBlockedReason.UnavailableAttachment &&
            retained != null &&
            controller.validateLiveMediaForwardPayload(
                retained,
                allowOffWindowRetained = false,
                nowSeconds = eligibilityNowSeconds,
            ) == ForwardMediaSourceState.Valid
    if (!temporaryCacheMiss) {
        probeState.retainedOffWindowMediaByMessage.remove(id)
        probeState.settledNativeSlots.keys.removeAll { it.messageIdHex == id }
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
        probeState.retainedOffWindowMediaByMessage.remove(messageId)
        probeState.settledNativeSlots.keys.removeAll { it.messageIdHex == messageId }
    }
    val bytesReady =
        media.localForwardSlots().all { slot ->
            controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex) ||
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
