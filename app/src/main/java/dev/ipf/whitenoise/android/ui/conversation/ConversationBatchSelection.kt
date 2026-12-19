package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.forwardMediaNeedsLocalBytes
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.BatchMessageDeleteConfirmation
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet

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

/** Dismisses an open picker if nothing remains forwardable, keeping its original payloads otherwise. */
@Composable
@Suppress("FunctionNaming")
internal fun BatchForwardSnapshotEffect(batch: ConversationBatchSelection) {
    val payloads = batch.ui.forwardPayloads
    LaunchedEffect(payloads.isEmpty()) {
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
    val forwardOrigin = mutableStateOf<Rect?>(null)
    val forwardProbeInFlight = mutableStateOf(false)
    val lastForwardProbeRevision = mutableStateOf<Long?>(null)
    var lastForwardProbeOwner: Pair<String?, Int>? = null
    val lastForwardNativeByMessage = mutableMapOf<String, Set<Int>>()
    val infoOrigin = mutableStateOf<Rect?>(null)
    val attachmentSaveInFlight = mutableStateOf(false)
    val infoSelection = mutableStateOf<BatchMessageSelection?>(null)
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
    val payloads = actionStates.forwardSnapshot.value ?: return
    ForwardMessageSheet(
        origin = actionStates.forwardOrigin.value,
        appState = appState,
        payloads = payloads,
        sourceAccountRef = controller.boundAccountRef,
        originGroupIdHex = controller.group.groupIdHex,
        confirmEnabled = !actionStates.forwardProbeInFlight.value,
        canSubmit = { canSubmitBatchForward(payloads, controller, selectedMessages, actionStates) },
        onDismiss = onDismiss,
    )
}

/** Revalidates live owner, probe settlement and payload availability when confirming a batch forward. */
internal fun canSubmitBatchForward(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
    selectedMessages: Map<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
): Boolean {
    val account = controller.boundAccountRef
    val ownerReady =
        payloads.isNotEmpty() &&
            !actionStates.forwardProbeInFlight.value &&
            account != null &&
            controller.appState.activeAccountRef == account
    if (!ownerReady) return false
    val liveRevision = controller.appState.mediaCacheRevision.value
    val liveById = selectedMessages.mapValues { it.value.action.forwardPayload }
    return payloads.all { payload ->
        val matchesLive = liveById[payload.sourceMessageIdHex] == payload
        if (!matchesLive) {
            false
        } else if (payload !is ForwardMessagePayload.Media) {
            true
        } else {
            val needsLocal = payload.attachments.filter { forwardMediaNeedsLocalBytes(it.reference) }
            needsLocal.all { controller.hasCachedAttachment(payload.sourceMessageIdHex, it.attachmentIndex) } ||
                actionStates.lastForwardProbeRevision.value == liveRevision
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
