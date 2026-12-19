package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForwardLocalAttachmentSlot
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardNativeSlotVerdict
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.matchesForwardMediaPayload
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.BatchMessageDeleteConfirmation
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.payloadsNeedNativeSubmitVerification
import dev.ipf.whitenoise.android.ui.conversation.messages.validatePendingRestoredSources
import java.util.UUID

internal data class ConversationBatchSelectionUiState(
    val selections: List<BatchMessageSelection>,
    val actionItems: List<BatchMessageActionItem>,
    val copyText: String,
    val forwardPayloads: List<ForwardMessagePayload>,
    val forwardBlockedReason: ForwardBlockedReason?,
    val deleteBreakdown: BatchDeleteBreakdown,
    val actionAvailability: BatchSelectionActionAvailability,
)

/** Derives stable batch actions from the current account-scoped message selection. */
@Composable
@Suppress("LongParameterList")
internal fun rememberConversationBatchSelectionUiState(
    selectedMessages: Map<String, BatchMessageSelection>,
    chatId: String,
    activeAccountRef: String?,
    runtimeGeneration: Int,
    composerGate: ComposerGate,
    appState: WhiteNoiseAppState,
): State<ConversationBatchSelectionUiState> {
    val orderedSelections =
        remember(chatId, activeAccountRef, runtimeGeneration, selectedMessages) {
            derivedStateOf(structuralEqualityPolicy()) { orderedBatchSelections(selectedMessages.values) }
        }
    return remember(orderedSelections, appState, appState.profileRevisionForCompose, composerGate) {
        derivedStateOf(structuralEqualityPolicy()) {
            val selections = orderedSelections.value
            val actionItems =
                selections.map { selection ->
                    selection.action.copy(senderDisplayName = appState.displayName(selection.action.senderId))
                }
            val forwardPayloads = batchForwardPayloads(actionItems)
            ConversationBatchSelectionUiState(
                selections = selections,
                actionItems = actionItems,
                copyText = batchCopyText(actionItems),
                forwardPayloads = forwardPayloads,
                forwardBlockedReason =
                    if (forwardPayloads.isEmpty()) {
                        actionItems.firstNotNullOfOrNull(BatchMessageActionItem::forwardBlockedReason)
                    } else {
                        null
                    },
                deleteBreakdown = batchDeleteBreakdown(actionItems),
                actionAvailability = batchSelectionActionAvailability(actionItems, composerGate),
            )
        }
    }
}

/** Keeps each row's selection highlight independent of changes to its selected action payload. */
@Composable
internal fun rememberBatchMessageSelected(
    selectedMessages: Map<String, BatchMessageSelection>,
    messageId: String,
): Boolean =
    remember(selectedMessages, messageId) {
        derivedStateOf(structuralEqualityPolicy()) { messageId in selectedMessages }
    }.value

/** Dismisses an open picker if nothing remains forwardable or a media entry changed, keeping text snapshots intact. */
@Composable
@Suppress("FunctionNaming")
internal fun BatchForwardSnapshotEffect(batch: ConversationBatchSelection) {
    val payloads = batch.ui.forwardPayloads
    LaunchedEffect(payloads) {
        batch.forwardSnapshot = batchForwardSnapshotFor(batch.forwardSnapshot, payloads)
    }
}

/** Reads the current selection in the confirmation's scope while the dialog is open. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationBatchDeleteConfirmation(
    uiState: State<ConversationBatchSelectionUiState>,
    deleteInFlight: Boolean,
    onDelete: (List<BatchMessageSelection>, BatchDeleteScope) -> Unit,
    onDismiss: () -> Unit,
) {
    val ui = uiState.value
    BatchMessageDeleteConfirmation(
        selectedCount = ui.actionItems.size,
        breakdown = ui.deleteBreakdown,
        deleteInFlight = deleteInFlight,
        onDelete = { scope -> onDelete(ui.selections, scope) },
        onDismiss = onDismiss,
    )
}

/**
 * The conversation's message selection as the header and the selection bar see it: the derived [ui] state, the
 * selected snapshots, and the screen-owned state each batch action writes. The screen keeps every state's lifetime;
 * the properties below read and write that state where they are used.
 */
@Stable
internal data class ConversationBatchSelection(
    val selectionMode: Boolean,
    private val uiState: State<ConversationBatchSelectionUiState>,
    val selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    private val actionStates: ConversationBatchActionStates,
    private val deleteStates: ConversationBatchDeleteStates,
    val clipboard: ClipboardCopier,
    val documentSaveFallback: DocumentSaveFallback,
) {
    val ui: ConversationBatchSelectionUiState get() = uiState.value

    var forwardSnapshot by actionStates.forwardSnapshot
    var forwardOrigin by actionStates.forwardOrigin
    var infoOrigin by actionStates.infoOrigin
    var infoSelection by actionStates.infoSelection
    var attachmentSaveInFlight by actionStates.attachmentSaveInFlight
    var showDeleteConfirm by deleteStates.showConfirm
    var deleteInFlight by deleteStates.inFlight
    var deleteRetryState by deleteStates.retryState
}

/** Batch action state the screen keeps for one chat, account and runtime generation. */
@Stable
internal class ConversationBatchActionStates {
    // Non-null while the batch picker is open: the payloads captured when it opened.
    val forwardSnapshot = mutableStateOf<List<ForwardMessagePayload>?>(null)
    val forwardRequestId = mutableStateOf<String?>(null)
    val forwardOrigin = mutableStateOf<Rect?>(null)
    val forwardProbeInFlight = mutableStateOf(false)
    val settledNativeSlots = mutableStateMapOf<ForwardLocalAttachmentSlot, ForwardNativeSlotVerdict>()
    val retainedOffWindowMediaByMessage = mutableMapOf<String, ForwardMessagePayload.Media>()
    var lastForwardProbeOwner: Pair<String?, Int>? = null
    val infoOrigin = mutableStateOf<Rect?>(null)
    val attachmentSaveInFlight = mutableStateOf(false)
    val infoSelection = mutableStateOf<BatchMessageSelection?>(null)

    /** True when [slot] has an authoritative native hit under the exact active owner and cache revision. */
    fun hasSettledNativeSlot(
        slot: ForwardLocalAttachmentSlot,
        accountRef: String?,
        runtimeGeneration: Int,
        revision: Long,
    ): Boolean {
        val verdict = settledNativeSlots[slot] ?: return false
        return verdict.accountRef == accountRef &&
            verdict.runtimeGeneration == runtimeGeneration &&
            verdict.revision == revision &&
            verdict.available &&
            verdict.authoritative
    }

    /** True when any host-missing locator-less slot in [payloads] has an unsettled or indeterminate native verdict. */
    fun hasUnsettledNativeSlot(
        payloads: List<ForwardMessagePayload>,
        controller: ConversationController,
        accountRef: String?,
        runtimeGeneration: Int,
        revision: Long,
    ): Boolean =
        payloads.any { payload ->
            (payload as? ForwardMessagePayload.Media)
                ?.localForwardSlots()
                ?.any { slot ->
                    !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex) &&
                        !hasSettledNativeSlot(slot, accountRef, runtimeGeneration, revision)
                } == true
        }

    /** Syncs probe owner and prunes deselected retained media and settled slot verdicts. */
    fun syncProbeOwner(
        selectedIds: Set<String>,
        selectedMessages: Map<String, BatchMessageSelection>,
        currentOwner: Pair<String?, Int>,
        controller: ConversationController,
    ): Boolean {
        val sameOwner =
            lastForwardProbeOwner == currentOwner ||
                (lastForwardProbeOwner == null && controller.boundAccountRef == currentOwner.first)
        if (lastForwardProbeOwner != currentOwner) {
            if (!sameOwner) {
                settledNativeSlots.clear()
                retainedOffWindowMediaByMessage.clear()
            }
            lastForwardProbeOwner = currentOwner
        }
        retainedOffWindowMediaByMessage.keys.retainAll(selectedIds)
        settledNativeSlots.keys.retainAll { it.messageIdHex in selectedIds }
        selectedIds.forEach { id ->
            val media = selectedMessages[id]?.action?.forwardPayload as? ForwardMessagePayload.Media
            if (media != null) retainedOffWindowMediaByMessage[id] = media
        }
        return sameOwner
    }

    /**
     * Carries forward previously confirmed local-bytes slots (from host cache before a trim or prior settled native
     * hits) only while a replacement probe is in flight for the same owner.
     */
    fun provisionalNativeIndices(
        sameOwner: Boolean,
        selectedIds: Set<String>,
        selectedMessages: Map<String, BatchMessageSelection>,
        owner: Pair<String?, Int>,
        missingSlots: List<ForwardLocalAttachmentSlot>,
    ): Map<String, Set<Int>> {
        if (!sameOwner) return emptyMap()
        val result = mutableMapOf<String, MutableSet<Int>>()
        settledNativeSlots.forEach { (slot, verdict) ->
            val ownedHit =
                verdict.accountRef == owner.first &&
                    verdict.runtimeGeneration == owner.second &&
                    verdict.available &&
                    verdict.authoritative
            if (slot.messageIdHex in selectedIds && ownedHit) {
                result.getOrPut(slot.messageIdHex) { mutableSetOf() }.add(slot.attachmentIndex)
            }
        }
        missingSlots.forEach { slot ->
            val priorMedia = selectedMessages[slot.messageIdHex]?.action?.forwardPayload as? ForwardMessagePayload.Media
            if (priorMedia?.attachments?.any { it.attachmentIndex == slot.attachmentIndex } == true) {
                result.getOrPut(slot.messageIdHex) { mutableSetOf() }.add(slot.attachmentIndex)
            }
        }
        return result
    }
}

/** Hosts the batch forward picker while gating confirmation on live probe settlement and payload validity. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun BatchForwardSheetHost(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
    onDismiss: () -> Unit,
) {
    val payloads = actionStates.forwardSnapshot.value
    val mediaStates =
        payloads
            ?.filterIsInstance<ForwardMessagePayload.Media>()
            ?.map { controller.validateLiveMediaForwardPayload(it, allowOffWindowRetained = true) }
            .orEmpty()
    val hasInvalidMedia = mediaStates.any { it == ForwardMediaSourceState.Invalid }
    val hasPendingMedia = mediaStates.any { it == ForwardMediaSourceState.Pending }
    val liveValid = payloads != null && !hasInvalidMedia
    LaunchedEffect(payloads, liveValid) {
        if (payloads == null || !liveValid) {
            actionStates.forwardRequestId.value?.let(appState.forwardRequestPersistence::discard)
            actionStates.forwardRequestId.value = null
            if (payloads != null) actionStates.forwardSnapshot.value = null
        }
    }
    if (payloads == null || !liveValid) return
    val mediaCacheRevision by appState.mediaCacheRevision.collectAsState()
    val requestId = remember(payloads) { UUID.randomUUID().toString() }
    LaunchedEffect(requestId) { actionStates.forwardRequestId.value = requestId }
    val awaitingNative =
        actionStates.hasUnsettledNativeSlot(
            payloads = payloads,
            controller = controller,
            accountRef = controller.boundAccountRef,
            runtimeGeneration = appState.runtimeGeneration,
            revision = mediaCacheRevision,
        )
    val hasOffWindowMedia =
        payloads.any { payload ->
            payload is ForwardMessagePayload.Media &&
                controller.timeline.none { it.record.messageIdHex == payload.sourceMessageIdHex }
        }
    val verifySubmit: (suspend () -> Boolean)? =
        if (hasOffWindowMedia || payloadsNeedNativeSubmitVerification(payloads, controller)) {
            { verifyBatchForwardForSubmit(payloads, controller, appState, actionStates) }
        } else {
            null
        }
    ForwardMessageSheet(
        origin = actionStates.forwardOrigin.value,
        appState = appState,
        payloads = payloads,
        sourceAccountRef = controller.boundAccountRef,
        originGroupIdHex = controller.group.groupIdHex,
        newRequestId = requestId,
        confirmEnabled = !actionStates.forwardProbeInFlight.value && !hasPendingMedia && !awaitingNative,
        canSubmit = { canSubmitBatchForward(payloads, controller, actionStates) },
        verifySubmit = verifySubmit,
        onDismiss = {
            actionStates.forwardRequestId.value = null
            onDismiss()
        },
    )
}

/**
 * Re-verifies off-window batch media sources against MDK and re-checks native-only slots off-main right before
 * forward submission, retiring the picker and pruning retained state on authoritative edits, deletions or eviction.
 */
@Suppress("ReturnCount")
private suspend fun verifyBatchForwardForSubmit(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    actionStates: ConversationBatchActionStates,
): Boolean {
    val account = controller.boundAccountRef ?: return false
    val generation = appState.runtimeGeneration
    val mediaPayloads = payloads.filterIsInstance<ForwardMessagePayload.Media>()
    if (!verifyOffWindowBatchSources(mediaPayloads, controller, appState, account, generation, actionStates)) {
        return false
    }
    val revision = appState.mediaCacheRevision.value
    val missing =
        mediaPayloads
            .flatMap { it.localForwardSlots() }
            .distinct()
            .filterNot { controller.hasCachedAttachment(it.messageIdHex, it.attachmentIndex) }
    val sameContext = {
        appState.activeAccountRef == account &&
            appState.runtimeGeneration == generation &&
            appState.mediaCacheRevision.value == revision
    }
    val outcome =
        if (missing.isEmpty()) null else probeBatchSlotsWithRetry(controller, missing, sameContext)
    return when {
        missing.isEmpty() -> sameContext()
        !sameContext() || outcome == null -> false
        else -> {
            missing.forEach { slot ->
                actionStates.settledNativeSlots[slot] =
                    ForwardNativeSlotVerdict(
                        account,
                        generation,
                        revision,
                        slot in outcome.available,
                        outcome.authoritative,
                    )
            }
            val allAvailable = outcome.authoritative && outcome.available.containsAll(missing)
            if (!allAvailable && outcome.authoritative) {
                retireBatchForwardSnapshot(appState, actionStates)
            }
            allAvailable
        }
    }
}

/** Authoritatively validates any off-window selected media payloads via MDK, retiring the batch if any is invalid. */
@Suppress("LongParameterList", "ReturnCount")
private suspend fun verifyOffWindowBatchSources(
    mediaPayloads: List<ForwardMessagePayload.Media>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    account: String,
    generation: Int,
    actionStates: ConversationBatchActionStates,
): Boolean {
    val offWindowMedia =
        mediaPayloads.filter { media ->
            controller.validateLiveMediaForwardPayload(media, allowOffWindowRetained = false) ==
                ForwardMediaSourceState.Pending
        }
    if (offWindowMedia.isEmpty()) return true
    val verdict =
        validatePendingRestoredSources(appState, controller, account, generation, offWindowMedia) ?: return false
    val invalidIds =
        offWindowMedia
            .map { it.sourceMessageIdHex }
            .filter { verdict.outcomesByMessageId[it] == ForwardOffWindowSourceOutcome.Invalid }
    if (invalidIds.isNotEmpty()) {
        invalidIds.forEach { id ->
            actionStates.retainedOffWindowMediaByMessage.remove(id)
            actionStates.settledNativeSlots.keys.removeAll { it.messageIdHex == id }
        }
        retireBatchForwardSnapshot(appState, actionStates)
        return false
    }
    return offWindowMedia.all {
        verdict.outcomesByMessageId[it.sourceMessageIdHex] == ForwardOffWindowSourceOutcome.Valid
    }
}

/** Discards the persisted request and clears the mounted batch forward snapshot after authoritative invalidation. */
private fun retireBatchForwardSnapshot(
    appState: WhiteNoiseAppState,
    actionStates: ConversationBatchActionStates,
) {
    actionStates.forwardRequestId.value?.let(appState.forwardRequestPersistence::discard)
    actionStates.forwardRequestId.value = null
    actionStates.forwardSnapshot.value = null
}

/** Revalidates live owner, per-slot probe settlement and non-cache media state when confirming a batch forward. */
internal fun canSubmitBatchForward(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
    actionStates: ConversationBatchActionStates,
): Boolean {
    val account = controller.boundAccountRef
    val ownerReady =
        payloads.isNotEmpty() &&
            !actionStates.forwardProbeInFlight.value &&
            account != null &&
            controller.appState.activeAccountRef == account
    if (!ownerReady) return false
    val generation = controller.appState.runtimeGeneration
    val liveRevision = controller.appState.mediaCacheRevision.value
    return payloads.all { payload ->
        if (payload !is ForwardMessagePayload.Media) {
            true
        } else {
            val visibleLive =
                controller.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false)
            val retainedOffWindow =
                visibleLive == ForwardMediaSourceState.Pending &&
                    actionStates.retainedOffWindowMediaByMessage[payload.sourceMessageIdHex]
                        ?.let { matchesForwardMediaPayload(it, payload) } == true &&
                    controller.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = true) ==
                    ForwardMediaSourceState.Valid
            val sourceValid = visibleLive == ForwardMediaSourceState.Valid || retainedOffWindow
            sourceValid &&
                payload.localForwardSlots().all { slot ->
                    controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex) ||
                        actionStates.hasSettledNativeSlot(slot, account, generation, liveRevision)
                }
        }
    }
}

/** Batch delete state, which also starts over when the conversation controller changes. */
@Stable
internal class ConversationBatchDeleteStates {
    val showConfirm = mutableStateOf(false)
    val inFlight = mutableStateOf(false)
    val submissionGuard = BatchDeleteSubmissionGuard()
    val retryState = mutableStateOf<BatchDeleteRetryState?>(null)
}
