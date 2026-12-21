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
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.restrictsLocalMessageActions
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

/** Dismisses an open picker if nothing remains forwardable, keeping its original payloads otherwise. */
@Composable
@Suppress("FunctionNaming")
internal fun BatchForwardSnapshotEffect(batch: ConversationBatchSelection) {
    val payloads = batch.ui.forwardPayloads
    LaunchedEffect(payloads.isEmpty()) {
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
    val payloads = batch.forwardSnapshot ?: return
    if (batch.ui.forwardPayloads.isNotEmpty()) {
        ForwardMessageSheet(
            origin = batch.forwardOrigin,
            appState = appState,
            payloads = payloads,
            sourceAccountRef = controller.boundAccountRef,
            originGroupIdHex = controller.group.groupIdHex,
            sourceActionsRestricted = { controller.restrictsLocalMessageActions },
            onDismiss = {
                batch.forwardSnapshot = null
                batch.selectedMessages.clear()
            },
        )
    }
}

/** Keeps failed deletes selected for retry only while message selection is still allowed. */
internal fun restoreBatchDeleteSelection(
    selectedMessages: MutableMap<String, BatchMessageSelection>,
    retryState: BatchDeleteRetryState,
    restrictLocalActions: Boolean,
) {
    selectedMessages.clear()
    if (restrictLocalActions) return
    retryState.failedAttempts.forEach { attempt ->
        val selection = attempt.selection
        selectedMessages[selection.action.messageId] = selection
    }
}

/** Keeps unresolved selections and reconciles completed deletes when the batch is cancelled. */
internal fun reconcileCancelledBatchDelete(
    selectedMessages: MutableMap<String, BatchMessageSelection>,
    completedOutcomes: List<BatchDeleteOperationOutcome>,
    priorRetryState: BatchDeleteRetryState?,
    restrictLocalActions: Boolean,
): BatchDeleteRetryState? {
    completedOutcomes.filter(BatchDeleteOperationOutcome::succeeded).forEach { outcome ->
        selectedMessages.remove(outcome.attempt.selection.action.messageId)
    }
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
    val infoOrigin = mutableStateOf<Rect?>(null)
    val attachmentSaveInFlight = mutableStateOf(false)
    val infoSelection = mutableStateOf<BatchMessageSelection?>(null)
}

/** Batch delete state, which also starts over when the conversation controller changes. */
@Stable
internal class ConversationBatchDeleteStates {
    val showConfirm = mutableStateOf(false)
    val inFlight = mutableStateOf(false)
    val submissionGuard = BatchDeleteSubmissionGuard()
    val retryState = mutableStateOf<BatchDeleteRetryState?>(null)
}
