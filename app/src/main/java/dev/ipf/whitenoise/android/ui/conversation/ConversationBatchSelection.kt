package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.localForwardSlots
import dev.ipf.whitenoise.android.state.matchesForwardMediaPayload
import dev.ipf.whitenoise.android.state.nativeOnlyForwardSlots
import dev.ipf.whitenoise.android.state.restrictsLocalMessageActions
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.BatchMessageDeleteConfirmation
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.payloadsNeedNativeSubmitVerification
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
    restrictLocalActions: Boolean,
    appState: WhiteNoiseAppState,
): State<ConversationBatchSelectionUiState> {
    val orderedSelections =
        remember(chatId, activeAccountRef, runtimeGeneration, selectedMessages) {
            derivedStateOf(structuralEqualityPolicy()) { orderedBatchSelections(selectedMessages.values) }
        }
    return remember(
        orderedSelections,
        appState,
        composerGate,
        restrictLocalActions,
    ) {
        derivedStateOf(structuralEqualityPolicy()) {
            val rawSelections = orderedSelections.value
            val selections =
                if (composerGate == ComposerGate.COMPOSER) {
                    rawSelections
                } else {
                    rawSelections.map { selection ->
                        selection.copy(action = selection.action.copy(canDeleteForEveryone = false))
                    }
                }
            if (selections.isNotEmpty()) {
                // Subscribe to profile updates only while at least one message is selected.
                appState.profileRevisionForCompose
            }
            val actionItems =
                selections.map { selection ->
                    selection.action.copy(senderDisplayName = appState.displayName(selection.action.senderId))
                }
            val forwardPayloads =
                if (restrictLocalActions) emptyList() else batchForwardPayloads(actionItems)
            ConversationBatchSelectionUiState(
                selections = selections,
                actionItems = actionItems,
                copyText = batchCopyText(actionItems),
                forwardPayloads = forwardPayloads,
                forwardBlockedReason =
                    if (!restrictLocalActions && forwardPayloads.isEmpty()) {
                        actionItems.firstNotNullOfOrNull(BatchMessageActionItem::forwardBlockedReason)
                    } else {
                        null
                    },
                deleteBreakdown = batchDeleteBreakdown(actionItems),
                actionAvailability = batchSelectionActionAvailability(actionItems, composerGate, restrictLocalActions),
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

/** Hosts the captured batch payloads only while the source still allows forwarding. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationBatchForwardHost(
    batch: ConversationBatchSelection,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
    BatchForwardSheetHost(
        appState = appState,
        controller = controller,
        selectedMessages = batch.selectedMessages,
        actionStates = batch.actionStates,
        liveForwardPayloads = { batch.ui.forwardPayloads },
        onDismiss = {
            batch.forwardSnapshot = null
            batch.selectedMessages.clear()
        },
    )
}

/** Preserves completed failures on cancellation without treating unfinished deletes as failed. */
internal fun reconcileCancelledBatchDelete(
    completedOutcomes: List<BatchDeleteOperationOutcome>,
    priorRetryState: BatchDeleteRetryState?,
    restrictLocalActions: Boolean,
): BatchDeleteRetryState? {
    if (restrictLocalActions) return null
    val completedResult = BatchDeleteResult(completedOutcomes)
    val retryState = priorRetryState?.afterRetry(completedResult) ?: BatchDeleteRetryState.from(completedResult)
    return retryState.takeIf { it.failures.isNotEmpty() }
}

/** Reads the current selection in the confirmation's scope while the dialog is open. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationBatchDeleteConfirmation(
    uiState: State<ConversationBatchSelectionUiState>,
    onDelete: (List<BatchMessageSelection>, BatchDeleteScope) -> Unit,
    onDismiss: () -> Unit,
) {
    val ui = uiState.value
    BatchMessageDeleteConfirmation(
        selectedCount = ui.actionItems.size,
        breakdown = ui.deleteBreakdown,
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
    internal val actionStates: ConversationBatchActionStates,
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
    val lastKnownAvailableNativeSlots = mutableSetOf<ForwardLocalAttachmentSlot>()
    val retainedOffWindowMediaByMessage = mutableMapOf<String, ForwardMessagePayload.Media>()
    var confirmProbeEpoch: Long = 0L
    var observerMissEpoch: Long = 0L
    var lastForwardProbeOwner: Pair<String?, Int>? = null
    val infoOrigin = mutableStateOf<Rect?>(null)
    val attachmentSaveInFlight = mutableStateOf(false)
    val infoSelection = mutableStateOf<BatchMessageSelection?>(null)

    /** Clears transient batch-forward native probe bookkeeping when selection empties. */
    fun clearNativeProbeState() {
        forwardProbeInFlight.value = false
        retainedOffWindowMediaByMessage.clear()
        settledNativeSlots.clear()
        lastKnownAvailableNativeSlots.clear()
    }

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
            val media = payload as? ForwardMessagePayload.Media ?: return@any false
            val nativeOnly = media.nativeOnlyForwardSlots()
            media.localForwardSlots().any { slot ->
                (slot in nativeOnly || !controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)) &&
                    !hasSettledNativeSlot(slot, accountRef, runtimeGeneration, revision)
            }
        }

    /** Removes retained off-window metadata and cached native verdicts for [messageId]. */
    fun clearMessageNativeState(messageId: String) {
        retainedOffWindowMediaByMessage.remove(messageId)
        settledNativeSlots.keys.removeAll { it.messageIdHex == messageId }
        lastKnownAvailableNativeSlots.removeAll { it.messageIdHex == messageId }
    }

    /** True when [slot] has an authoritative native miss under [owner] (and [revision] when provided). */
    fun isAuthoritativeMiss(
        slot: ForwardLocalAttachmentSlot,
        owner: Pair<String?, Int>,
        revision: Long? = null,
    ): Boolean {
        val verdict = settledNativeSlots[slot] ?: return false
        return verdict.accountRef == owner.first &&
            verdict.runtimeGeneration == owner.second &&
            (revision == null || verdict.revision == revision) &&
            verdict.authoritative &&
            !verdict.available
    }

    /** True when [slots] still include a last-known native hit or an unsettled/indeterminate verdict. */
    fun needsNativeRefresh(
        slots: List<ForwardLocalAttachmentSlot>,
        owner: Pair<String?, Int>,
        revision: Long,
    ): Boolean =
        slots.any { slot ->
            val verdict = settledNativeSlots[slot]
            val settledAuthoritatively =
                verdict != null &&
                    verdict.accountRef == owner.first &&
                    verdict.runtimeGeneration == owner.second &&
                    verdict.revision == revision &&
                    verdict.authoritative
            slot in lastKnownAvailableNativeSlots || !settledAuthoritatively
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
                lastKnownAvailableNativeSlots.clear()
                retainedOffWindowMediaByMessage.clear()
            }
            lastForwardProbeOwner = currentOwner
        }
        retainedOffWindowMediaByMessage.keys.retainAll(selectedIds)
        settledNativeSlots.keys.retainAll { it.messageIdHex in selectedIds }
        lastKnownAvailableNativeSlots.retainAll { it.messageIdHex in selectedIds }
        selectedIds.forEach { id ->
            val media = selectedMessages[id]?.action?.forwardPayload as? ForwardMessagePayload.Media
            if (media != null) retainedOffWindowMediaByMessage[id] = media
        }
        return sameOwner
    }

    /**
     * Carries forward previously confirmed local-bytes slots (from host cache before a trim or prior settled native
     * hits) only while a replacement probe is in flight for the same owner, excluding authoritative misses.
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
        lastKnownAvailableNativeSlots.forEach { slot ->
            if (slot.messageIdHex in selectedIds && !isAuthoritativeMiss(slot, owner)) {
                result.getOrPut(slot.messageIdHex) { mutableSetOf() }.add(slot.attachmentIndex)
            }
        }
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
            if (isAuthoritativeMiss(slot, owner)) return@forEach
            val priorMedia = selectedMessages[slot.messageIdHex]?.action?.forwardPayload as? ForwardMessagePayload.Media
            if (priorMedia?.attachments?.any { it.attachmentIndex == slot.attachmentIndex } == true) {
                result.getOrPut(slot.messageIdHex) { mutableSetOf() }.add(slot.attachmentIndex)
            }
        }
        return result
    }

    /** True when [payloads] remain valid against the live selection provider (if supplied). */
    fun isSelectionValid(
        payloads: List<ForwardMessagePayload>?,
        liveForwardPayloads: (() -> List<ForwardMessagePayload>)?,
    ): Boolean =
        payloads != null &&
            (liveForwardPayloads == null || batchForwardSnapshotFor(payloads, liveForwardPayloads()) != null)
}

/** Hosts the batch forward picker while gating confirmation on live probe settlement and payload validity. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun BatchForwardSheetHost(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
    liveForwardPayloads: (() -> List<ForwardMessagePayload>)? = null,
    onDismiss: () -> Unit,
) {
    val payloads = actionStates.forwardSnapshot.value
    val selectionValid = actionStates.isSelectionValid(payloads, liveForwardPayloads)
    val mediaStates =
        payloads
            ?.filterIsInstance<ForwardMessagePayload.Media>()
            ?.map { controller.validateLiveMediaForwardPayload(it, allowOffWindowRetained = true) }
            .orEmpty()
    val hasInvalidMedia = mediaStates.any { it == ForwardMediaSourceState.Invalid }
    val hasPendingMedia = mediaStates.any { it == ForwardMediaSourceState.Pending }
    val liveValid = payloads != null && selectionValid && !hasInvalidMedia && !controller.restrictsLocalMessageActions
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
    val hasMedia = payloads.any { it is ForwardMessagePayload.Media }
    val verifySubmit: (suspend () -> Boolean)? =
        if (hasMedia || payloadsNeedNativeSubmitVerification(payloads, controller)) {
            { verifyBatchForwardForSubmit(payloads, controller, appState, selectedMessages, actionStates) }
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
        canSubmit = {
            actionStates.forwardSnapshot.value == payloads &&
                canSubmitBatchForward(payloads, controller, actionStates, liveForwardPayloads)
        },
        verifySubmit = verifySubmit,
        sourceActionsRestricted = { controller.restrictsLocalMessageActions },
        onDismiss = {
            actionStates.forwardRequestId.value = null
            onDismiss()
        },
    )
}

/** Revalidates live owner, per-slot probe settlement and non-cache media state when confirming a batch forward. */
internal fun canSubmitBatchForward(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
    actionStates: ConversationBatchActionStates,
    liveForwardPayloads: (() -> List<ForwardMessagePayload>)? = null,
): Boolean {
    val account = controller.boundAccountRef
    val ownerReady =
        payloads.isNotEmpty() &&
            actionStates.isSelectionValid(payloads, liveForwardPayloads) &&
            !controller.restrictsLocalMessageActions &&
            !actionStates.forwardProbeInFlight.value &&
            account != null &&
            controller.appState.activeAccountRef == account
    if (!ownerReady) return false
    val generation = controller.appState.runtimeGeneration
    val liveRevision = controller.appState.mediaCacheRevision.value
    return payloads.all { payload ->
        payload !is ForwardMessagePayload.Media ||
            isBatchMediaPayloadForwardable(
                payload = payload,
                controller = controller,
                actionStates = actionStates,
                account = account,
                generation = generation,
                liveRevision = liveRevision,
            )
    }
}

/** Verifies one batch media payload still matches live or retained off-window state and settled local slots. */
@Suppress("LongParameterList")
private fun isBatchMediaPayloadForwardable(
    payload: ForwardMessagePayload.Media,
    controller: ConversationController,
    actionStates: ConversationBatchActionStates,
    account: String,
    generation: Int,
    liveRevision: Long,
): Boolean {
    val visibleLive = controller.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false)
    val retainedOffWindow =
        visibleLive == ForwardMediaSourceState.Pending &&
            actionStates.retainedOffWindowMediaByMessage[payload.sourceMessageIdHex]
                ?.let { matchesForwardMediaPayload(it, payload) } == true &&
            controller.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = true) ==
            ForwardMediaSourceState.Valid
    val sourceValid = visibleLive == ForwardMediaSourceState.Valid || retainedOffWindow
    val nativeOnly = payload.nativeOnlyForwardSlots()
    return sourceValid &&
        payload.localForwardSlots().all { slot ->
            (slot !in nativeOnly && controller.hasCachedAttachment(slot.messageIdHex, slot.attachmentIndex)) ||
                actionStates.hasSettledNativeSlot(slot, account, generation, liveRevision)
        }
}

/** Batch delete state, which also starts over when the conversation controller changes. */
@Stable
internal class ConversationBatchDeleteStates(
    presentation: BatchDeletePresentation = BatchDeletePresentation(),
) {
    val showConfirm = mutableStateOf(false)
    val inFlight = presentation.inFlight
    val retryState = presentation.retryState
}

/** View-only batch state that survives replacing the owner conversation's screen. */
internal class BatchDeletePresentation {
    val inFlight = mutableStateOf(false)
    val submissionGuard = BatchDeleteSubmissionGuard()
    val retryState = mutableStateOf<BatchDeleteRetryState?>(null)
    val pendingIds = mutableStateOf<Set<String>>(emptySet())
    val pendingLocalHideIds = mutableStateOf<Set<String>>(emptySet())
    var removalRollbackRevision by mutableLongStateOf(0L)
        private set

    /** Settles an admitted delete or hide and lets profile reads detect failures even between frames. */
    fun finishPendingRemoval(
        messageId: String,
        mayRestore: Boolean,
    ) {
        val pending = pendingIds.value
        if (messageId !in pending) return
        pendingIds.value = pending - messageId
        pendingLocalHideIds.value -= messageId
        if (mayRestore) noteRemovalRollback()
    }

    /** Releases any deletes or hides that did not produce a result before the batch ended. */
    fun releasePendingRemovals(mayRestore: (String) -> Boolean) {
        val pending = pendingIds.value
        pendingIds.value = emptySet()
        pendingLocalHideIds.value = emptySet()
        if (!retired && pending.any(mayRestore)) noteRemovalRollback()
    }

    /** Signals a released removal even if admission and rollback share one snapshot. */
    fun noteRemovalRollback() {
        if (!retired) removalRollbackRevision++
    }

    /** Account cleanup retires this presentation even when the original route was already closed. */
    var retired by mutableStateOf(false)
        private set

    /** Releases the pending rows and captured retry records when their account is wiped. */
    fun clear() {
        retired = true
        inFlight.value = false
        pendingIds.value = emptySet()
        pendingLocalHideIds.value = emptySet()
        retryState.value = null
    }
}

/** Clears transient batch forward, info, and delete overlays when leaving selection mode. */
internal fun clearBatchSelectionOverlays(
    actionStates: ConversationBatchActionStates,
    deleteStates: ConversationBatchDeleteStates,
) {
    actionStates.forwardSnapshot.value = null
    deleteStates.showConfirm.value = false
    actionStates.infoSelection.value = null
}
