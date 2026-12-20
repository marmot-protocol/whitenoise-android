package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the batch-delete wiring inside the conversation screen that no behavior test drives: per-item results, the
 * retry state's owner keys, the submission guard and the cancellation path.
 */
class BatchDeleteControllerCoverageTest {
    private val source = AppStateSendLockCoverageTest()

    /**
     * Batch delete keeps each item's structured result without a snackbar per item and builds its retry state from
     * the whole batch. The controller's delete itself is owned by `ConversationDeleteForEveryoneTest`, and the local
     * hide wiring by `ConversationPlaceholderDragDeleteTest`.
     */
    @Test
    fun batchDeleteKeepsStructuredResultsForItsRetryState() {
        val conversation = source.conversationScreenSource().readText()
        assertTrue(
            "batch deletion must retain structured commit failures without emitting one snackbar per item",
            "controller.deleteMessageResult(record, presentFailure = false)" in conversation &&
                "BatchDeleteRetryState.from(result)" in conversation,
        )
    }

    /**
     * Batch-delete state resets with its conversation owner, admits one attempt at a time and survives cancellation.
     */
    @Test
    fun batchDeleteRetryStateIsScopedToConversationOwnerAndGuardsRecomposition() {
        val conversation = source.conversationScreenSource().readText().replace(Regex("\\s+"), " ")
        // The owner account follows the conversation, not the live active ref,
        // so a notification-routed early open keeps one owner across the
        // account-switch flip while real owner changes still reset the state.
        val ownerKeys = "controller, chat.id, conversationAccountRef, appState.runtimeGeneration"
        val batchDelete =
            conversation.substringAfter("fun startBatchDelete(").substringBefore("val openDetailsDescription")
        val cancellationCleanup = batchDelete.substringAfter("onCancellation = {").substringBefore("},")
        assertTrue(
            "failed selections, retry state, and the submission guard must reset together when their owner changes",
            "val selectedMessages = presentationState.selectedMessages" in conversation &&
                "surfaceState ?: rememberConversationSurfaceState(" in conversation &&
                "controllerIdentity = controller" in conversation &&
                "val batchDeleteStates = remember($ownerKeys) { ConversationBatchDeleteStates() }" in conversation &&
                "val batchDeleteSubmissionGuard = batchDeleteStates.submissionGuard" in conversation &&
                "var batchDeleteRetryState by batchDeleteStates.retryState" in conversation,
        )
        assertTrue(
            "recomposition or repeated taps must not start a second delete while the scoped attempt is active",
            "if (attempts.isEmpty() || !batchDeleteSubmissionGuard.tryStart()) return" in conversation &&
                "batchDeleteSubmissionGuard.finish()" in conversation,
        )
        assertTrue(
            "cancellation must preserve first-attempt failures, reconcile completed work, " +
                "and propagate without publishing an error",
            "runCatchingCancellable(" in batchDelete &&
                "batchDeleteRetryState = reconcileCancelledBatchDelete(" in cancellationCleanup &&
                "completedOutcomes = completedOutcomes" in cancellationCleanup &&
                "priorRetryState = priorRetryState" in cancellationCleanup &&
                "restrictLocalActions = controller.restrictsLocalMessageActions" in cancellationCleanup &&
                "appState.present" !in cancellationCleanup &&
                "}.getOrThrow()" in batchDelete,
        )
    }
}
