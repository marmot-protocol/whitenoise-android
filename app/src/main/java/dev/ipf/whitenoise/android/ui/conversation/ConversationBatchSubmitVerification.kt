package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.SnapshotStateMap
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.ForwardLocalSlotProbeOutcome
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardNativeSlotVerdict
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.nativeOnlyForwardSlots
import dev.ipf.whitenoise.android.state.nativeSourceMessageIdsByMessage
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.ui.conversation.messages.validatePendingRestoredSources

private const val OFF_WINDOW_VERIFY_EXTRA_PASSES = 4

/**
 * Re-verifies off-window batch media sources against MDK and re-checks native-only slots off-main right before
 * forward submission, looping until every currently off-window row is verified and reconciling [selectedMessages]
 * on authoritative edits, deletions or eviction so rejected batches cannot be reopened.
 */
@Suppress("ReturnCount")
internal suspend fun verifyBatchForwardForSubmit(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
): Boolean {
    val account = controller.boundAccountRef ?: return false
    val generation = appState.runtimeGeneration
    val mediaPayloads = payloads.filterIsInstance<ForwardMessagePayload.Media>()
    val verifiedOffWindow = mutableSetOf<String>()
    val verifyOffWindow =
        suspend {
            verifyAllOffWindowBatchSources(
                mediaPayloads,
                verifiedOffWindow,
                controller,
                appState,
                account,
                generation,
                selectedMessages,
                actionStates,
            )
        }
    if (!verifyOffWindow()) return false
    val revision = appState.mediaCacheRevision.value
    val nativeOnlySlots = mediaPayloads.flatMapTo(mutableSetOf()) { it.nativeOnlyForwardSlots() }
    val missing =
        mediaPayloads
            .flatMap { it.localForwardSlots() }
            .distinct()
            .filter { slot ->
                slot in nativeOnlySlots || !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)
            }
    val sameContext = {
        appState.activeAccountRef == account &&
            appState.runtimeGeneration == generation &&
            appState.mediaCacheRevision.value == revision
    }
    val observerMissEpochBefore = actionStates.observerMissEpoch
    val slotsOk =
        verifyBatchNativeSlotsForSubmit(
            mediaPayloads,
            missing,
            nativeOnlySlots,
            controller,
            appState,
            account,
            generation,
            revision,
            sameContext,
            selectedMessages,
            actionStates,
        )
    if (!slotsOk) return false
    verifiedOffWindow.clear()
    if (missing.isEmpty()) return sameContext() && verifyOffWindow() && sameContext()
    return sameContext() &&
        verifyOffWindow() &&
        sameContext() &&
        !observerInvalidatedBatchSelection(mediaPayloads, selectedMessages, actionStates, observerMissEpochBefore)
}

/** Probes missing native-only batch slots off-main while fencing against newer observer authoritative misses. */
@Suppress("LongParameterList", "ReturnCount")
private suspend fun verifyBatchNativeSlotsForSubmit(
    mediaPayloads: List<ForwardMessagePayload.Media>,
    missing: List<ForwardLocalAttachmentSlot>,
    nativeOnlySlots: Set<ForwardLocalAttachmentSlot>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    account: String,
    generation: Int,
    revision: Long,
    sameContext: () -> Boolean,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
): Boolean {
    if (missing.isEmpty()) return true
    val observerMissEpochBefore = actionStates.observerMissEpoch
    val sourceMessageIdByMessage = mediaPayloads.nativeSourceMessageIdsByMessage()
    val outcome =
        probeBatchSlotsWithRetry(controller, missing, nativeOnlySlots, sourceMessageIdByMessage, sameContext)
    if (!sameContext()) return false
    if (observerInvalidatedBatchSelection(mediaPayloads, selectedMessages, actionStates, observerMissEpochBefore)) {
        return false
    }
    return applyBatchSubmitNativeOutcome(
        missing,
        outcome,
        account,
        generation,
        revision,
        appState,
        selectedMessages,
        actionStates,
    )
}

/** True when a newer mounted observer miss or selection dismissal invalidated the batch while Confirm probed. */
private fun observerInvalidatedBatchSelection(
    mediaPayloads: List<ForwardMessagePayload.Media>,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
    observerMissEpochBefore: Long,
): Boolean =
    actionStates.observerMissEpoch != observerMissEpochBefore ||
        actionStates.forwardSnapshot.value == null ||
        mediaPayloads.any { selectedMessages[it.sourceMessageIdHex]?.action?.forwardPayload == null }

/** Records confirm-time native slot outcomes and blocks/retires affected batch selections on authoritative misses. */
@Suppress("LongParameterList")
private fun applyBatchSubmitNativeOutcome(
    missing: List<ForwardLocalAttachmentSlot>,
    outcome: ForwardLocalSlotProbeOutcome,
    account: String,
    generation: Int,
    revision: Long,
    appState: WhiteNoiseAppState,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
): Boolean {
    val owner = account to generation
    actionStates.confirmProbeEpoch++
    missing.forEach { slot ->
        val existingAuthoritativeMiss = actionStates.isAuthoritativeMiss(slot, owner, revision)
        if (outcome.authoritative || !existingAuthoritativeMiss) {
            actionStates.settledNativeSlots[slot] =
                ForwardNativeSlotVerdict(
                    account,
                    generation,
                    revision,
                    slot in outcome.available,
                    outcome.authoritative,
                )
        }
        if (outcome.authoritative) {
            if (slot in outcome.available) {
                actionStates.lastKnownAvailableNativeSlots += slot
            } else {
                actionStates.lastKnownAvailableNativeSlots -= slot
            }
        }
    }
    val allAvailable = outcome.authoritative && outcome.available.containsAll(missing)
    if (!allAvailable && outcome.authoritative) {
        val evictedIds = missing.filterNot { it in outcome.available }.map { it.messageIdHex }.distinct()
        retireRejectedBatchMessages(evictedIds, appState, selectedMessages, actionStates, pruneRetained = false)
    }
    return allAvailable
}

/**
 * Authoritatively validates every currently off-window media payload not yet verified via MDK in [verifiedOffWindow],
 * invalidating prior verification whenever a row re-enters the live window or takes an in-memory shortcut.
 */
@Suppress("LongParameterList", "ReturnCount")
private suspend fun verifyAllOffWindowBatchSources(
    mediaPayloads: List<ForwardMessagePayload.Media>,
    verifiedOffWindow: MutableSet<String>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    account: String,
    generation: Int,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
): Boolean {
    val maxPasses = mediaPayloads.size + OFF_WINDOW_VERIFY_EXTRA_PASSES
    repeat(maxPasses) {
        val invalidLiveIds = mutableListOf<String>()
        val offWindowMedia = mutableListOf<ForwardMessagePayload.Media>()
        mediaPayloads.forEach { media ->
            when (controller.validateLiveMediaForwardPayload(media, allowOffWindowRetained = false)) {
                ForwardMediaSourceState.Invalid -> invalidLiveIds += media.sourceMessageIdHex
                ForwardMediaSourceState.Valid -> verifiedOffWindow.remove(media.sourceMessageIdHex)
                ForwardMediaSourceState.Pending ->
                    if (media.sourceMessageIdHex !in verifiedOffWindow) offWindowMedia += media
            }
        }
        if (invalidLiveIds.isNotEmpty()) {
            retireRejectedBatchMessages(invalidLiveIds, appState, selectedMessages, actionStates, pruneRetained = true)
            return false
        }
        if (offWindowMedia.isEmpty()) return true
        val timelineVersionBeforeLookup = controller.timelineVersioned.version
        val verdict =
            validatePendingRestoredSources(appState, controller, account, generation, offWindowMedia) ?: return false
        val invalidIds =
            offWindowMedia
                .map { it.sourceMessageIdHex }
                .filter { verdict.outcomesByMessageId[it] == ForwardOffWindowSourceOutcome.Invalid }
        if (invalidIds.isNotEmpty()) {
            retireRejectedBatchMessages(invalidIds, appState, selectedMessages, actionStates, pruneRetained = true)
            return false
        }
        val allValid =
            offWindowMedia.all {
                verdict.outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Valid
            }
        if (!allValid) return false
        if (controller.timelineVersioned.version == timelineVersionBeforeLookup) {
            verifiedOffWindow += verdict.verifiedViaMdk
        } else {
            verifiedOffWindow.clear()
        }
    }
    return false
}

/**
 * Clears cached forward payloads on rejected [messageIds] in [selectedMessages], optionally prunes retained off-window
 * metadata, discards the persisted request, and retires the open batch forward picker.
 */
private fun retireRejectedBatchMessages(
    messageIds: List<String>,
    appState: WhiteNoiseAppState,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
    pruneRetained: Boolean,
) {
    actionStates.confirmProbeEpoch++
    messageIds.forEach { id ->
        if (pruneRetained) actionStates.clearMessageNativeState(id)
        val current = selectedMessages[id]
        if (current != null && current.action.forwardPayload != null) {
            selectedMessages[id] =
                current.copy(
                    action =
                        current.action.copy(
                            forwardPayload = null,
                            forwardBlockedReason = ForwardBlockedReason.UnavailableAttachment,
                        ),
                )
        }
    }
    actionStates.forwardRequestId.value?.let(appState.forwardRequestPersistence::discard)
    actionStates.forwardRequestId.value = null
    actionStates.forwardSnapshot.value = null
}
