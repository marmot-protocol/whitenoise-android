package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteFailureCategory
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationOutcome
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteRetryState
import dev.ipf.whitenoise.android.ui.conversation.reconcileCancelledBatchDelete
import kotlinx.coroutines.CancellationException

/** Admits native work on its captured runtime, then keeps cleanup scoped to the original account. */
internal suspend fun ConversationController.dispatchPreparedBatchDelete(
    deletion: MessageDeletion,
    account: String,
    messageId: String,
    onDispatch: () -> Unit,
) {
    val groupId = group.groupIdHex
    appState.marmotIo {
        requirePreparedBatchDeleteOwner()
        if (this !== conversationMarmot) throw CancellationException("Batch delete runtime replaced")
        onDispatch()
        deletion.commit { deleteMessage(account, groupId, messageId) }
    }
    // A generation fence elsewhere stops further dispatch, but the successful delete still owes cleanup.
    if (!ownsBatchDeleteAccount()) throw CancellationException("Batch delete account retired")
}

/** Retirement stops the batch without turning abandoned rows into retry items. */
internal fun ConversationController.requirePreparedBatchDeleteOwner() {
    if (!ownsPreparedBatchDelete()) throw CancellationException("Batch delete owner retired")
}

/** The captured runtime and account stay valid across Back and ordinary account switches. */
internal fun ConversationController.ownsPreparedBatchDelete(): Boolean {
    val currentRuntime =
        conversationRuntimeGeneration == appState.runtimeGeneration && conversationMarmot === appState.marmotOrNull()
    return currentRuntime && ownsBatchDeleteAccount()
}

/** A generation change elsewhere can stop new work without retiring this account's settled local state. */
internal fun ConversationController.ownsBatchDeleteAccount(): Boolean {
    val account = boundAccountRef ?: return false
    if (batchDeletePresentation.retired || isAccountTeardownRequested()) return false
    return appState.accounts.any { it.label == account && it.accountIdHex == boundAccountIdHex && !it.signedOut } &&
        !appState.accountSession.teardownSuppression.isSuppressed(account)
}

/** Makes a failed single delete eligible for profile lookup again if it was never stored. */
internal fun ConversationController.rollbackOptimisticDelete(messageId: String) {
    if (messageId !in optimisticDeleteTombstones) return
    optimisticDeleteTombstones = optimisticDeleteTombstones - messageId
    if (canRestoreMessageAfterRemoval(messageId)) batchDeletePresentation.noteRemovalRollback()
}

/** A disposed controller or terminal conversation open can no longer resolve a pending roster. */
internal fun ConversationController.isWaitingForBatchDeleteRoster(): Boolean =
    !controllerCleared && !terminalLoadFailure && !membersVerified && memberRosterState == GroupRosterLoadState.LOADING

/** Publishes retry state only while its original account can still present the batch. */
internal fun ConversationController.publishInterruptedBatchDeleteRetry(
    attempts: List<BatchDeleteAttempt>,
    dispatched: Boolean,
    completed: List<BatchDeleteOperationOutcome>,
    prior: BatchDeleteRetryState?,
) {
    val uncertain =
        attempts
            .getOrNull(completed.size)
            ?.takeIf { dispatched }
            ?.selection
            ?.action
            ?.messageId
    val safePrior =
        if (uncertain == null) {
            prior
        } else {
            prior?.copy(
                originalAttempts = prior.originalAttempts.filterNot { it.selection.action.messageId == uncertain },
                failures = prior.failures.filterNot { it.attempt.selection.action.messageId == uncertain },
            )
        }
    val retry =
        when {
            ownsPreparedBatchDelete() ->
                reconcileCancelledBatchDelete(completed, safePrior, restrictsLocalMessageActions)
            conversationMarmot === appState.marmotOrNull() && ownsBatchDeleteAccount() ->
                interruptedBatchDeleteRetry(attempts, dispatched, completed, safePrior)
            else -> return
        }
    batchDeletePresentation.retryState.value = retry
}

/** Retains known failures and untouched items, omitting any operation whose result was lost at the fence. */
private fun ConversationController.interruptedBatchDeleteRetry(
    attempts: List<BatchDeleteAttempt>,
    dispatched: Boolean,
    completed: List<BatchDeleteOperationOutcome>,
    prior: BatchDeleteRetryState?,
): BatchDeleteRetryState? {
    val settledOrDispatched = completed.size + if (dispatched) 1 else 0
    val untouched =
        attempts.drop(settledOrDispatched).map {
            BatchDeleteOperationOutcome(it, BatchDeleteFailureCategory.PlatformUnavailable)
        }
    return reconcileCancelledBatchDelete(completed + untouched, prior, restrictsLocalMessageActions)
}

/** Drops optimistic tombstones whose rows left the [retained] window; pending batch IDs keep their own lifetime. */
internal fun ConversationController.retainOptimisticDeleteTombstones(retained: Set<String>) {
    if (optimisticDeleteTombstones.any { it !in retained }) {
        optimisticDeleteTombstones = optimisticDeleteTombstones.filterTo(linkedSetOf()) { it in retained }
    }
}
