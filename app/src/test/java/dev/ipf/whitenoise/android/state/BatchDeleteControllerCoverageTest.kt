package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the screen's batch-delete admission and owner wiring alongside the controller behavior tests. */
class BatchDeleteControllerCoverageTest {
    private val source = AppStateSendLockCoverageTest()

    /** Batch delete publishes its immediate presentation before starting the process-owned mutation. */
    @Test
    fun confirmationAndSelectionCloseBeforeBackgroundExecution() {
        val batchDelete = batchDeleteSource()
        val admission = batchDelete.substringBefore("appState.launchMutation")
        val screen =
            source
                .conversationScreenSource()
                .readText()
                .replace(Regex("\\s+"), " ")
                .substringAfter("fun startBatchDelete(")
                .substringBefore("val openDetailsDescription")
        assertTrue(
            "authorized ids, confirmation and selection must be updated before awaiting any deletion",
            "prepareBatchDelete(distinctAttempts) presentation.inFlight.value = true onAccepted()" in admission &&
                "controller.submitBatchDelete(attempts, priorRetryState) { showBatchDeleteConfirm = false" in screen &&
                "selectedMessages.clear()" in screen,
        )
        assertTrue(
            "the guard must close synchronous reentry until the operation settles",
            "if (!presentation.submissionGuard.tryStart()) return" in admission &&
                "presentation.submissionGuard.finish()" in batchDelete.substringAfter("finally"),
        )
    }

    /** Batch outcomes preserve item failures and restore only the associated optimistic presentation. */
    @Test
    fun batchDeleteRetainsPerItemResultsAndRollsBackItsPresentation() {
        val batchDelete = batchDeleteSource()
        assertTrue(
            "batch deletion must retain structured commit failures without emitting one snackbar per item",
            "commitPreparedBatchDelete(it, onDispatch, targets[it.messageIdHex])" in batchDelete &&
                "hideLocally = { commitPreparedBatchLocalHide(it, onDispatch) }" in batchDelete &&
                "BatchDeleteRetryState.from(result)" in batchDelete,
        )
        assertTrue(
            "each outcome must settle its pending id and only restore messages without a stored removal",
            "presentation.finishPendingRemoval( target," in batchDelete &&
                "mayRestore = !outcome.succeeded && canRestoreMessageAfterRemoval(target)" in batchDelete,
        )
    }

    /** A replacement controller observes the same account/group state and a dead runtime cannot publish a notice. */
    @Test
    fun batchDeleteRetryStateUsesTheOwnedConversation() {
        val conversation = source.conversationScreenSource().readText().replace(Regex("\\s+"), " ")
        val controller =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationController.kt")
                .replace(Regex("\\s+"), " ")
        val batchDelete = batchDeleteSource()
        val cancellation =
            batchDelete.substringAfter("onCancellation = {").substringBefore("executeBatchDelete(")
        val ownerRetry =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerBatchDeleteOwner.kt")
                .replace(Regex("\\s+"), " ")
                .substringAfter("fun ConversationController.publishInterruptedBatchDeleteRetry(")
                .substringBefore("private fun ConversationController.interruptedBatchDeleteRetry(")
        val retainedOwner =
            "retainedConversationStates.batchDeletePresentation( " +
                "conversationAccountRef, initialGroup.groupIdHex,"
        assertTrue(
            "presentation must follow the conversation rather than the live active account",
            "ConversationBatchDeleteStates(controller.batchDeletePresentation)" in conversation &&
                retainedOwner in controller,
        )
        assertTrue(
            "cancellation must reconcile completed failures without publishing an error for a retired owner",
            "publishInterruptedBatchDeleteRetry(" in cancellation &&
                "ownsPreparedBatchDelete() -> reconcileCancelledBatchDelete(" in ownerRetry &&
                "conversationMarmot === appState.marmotOrNull() && ownsBatchDeleteAccount() ->" in ownerRetry &&
                "else -> return } batchDeletePresentation.retryState.value = retry" in ownerRetry &&
                "if (!ownsPreparedBatchDelete()) return@launchMutation" in batchDelete,
        )
    }

    /** The process-owned submitter, isolated from the per-item implementation. */
    private fun batchDeleteSource() =
        appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationControllerBatchDelete.kt")
            .replace(Regex("\\s+"), " ")
            .substringAfter("fun ConversationController.submitBatchDelete(")
            .substringBefore("fun ConversationController.prepareBatchDelete(")
}
