package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteFailureCategory
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationOutcome
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteRetryState
import dev.ipf.whitenoise.android.ui.conversation.reconcileCancelledBatchDelete
import kotlinx.coroutines.CancellationException

/** Checks again after crossing the IO dispatcher and before the commit helper fences derivatives. */
internal suspend fun ConversationController.dispatchPreparedBatchDelete(
    account: String,
    messageId: String,
) {
    val groupId = group.groupIdHex
    appState.marmotIo {
        requirePreparedBatchDeleteOwner()
        if (this !== conversationMarmot) throw CancellationException("Batch delete runtime replaced")
        deleteMessage(account, groupId, messageId)
    }
    requirePreparedBatchDeleteOwner()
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

/** Publishes retry state only while its original account can still present the batch. */
internal fun ConversationController.publishInterruptedBatchDeleteRetry(
    attempts: List<BatchDeleteAttempt>,
    started: Int,
    completed: List<BatchDeleteOperationOutcome>,
    prior: BatchDeleteRetryState?,
) {
    val retry =
        when {
            ownsPreparedBatchDelete() ->
                reconcileCancelledBatchDelete(completed, prior, restrictsLocalMessageActions)
            conversationMarmot === appState.marmotOrNull() && ownsBatchDeleteAccount() ->
                interruptedBatchDeleteRetry(attempts, started, completed, prior)
            else -> return
        }
    batchDeletePresentation.retryState.value = retry
}

/** Retains known failures and untouched items, omitting any operation whose result was lost at the fence. */
private fun ConversationController.interruptedBatchDeleteRetry(
    attempts: List<BatchDeleteAttempt>,
    started: Int,
    completed: List<BatchDeleteOperationOutcome>,
    prior: BatchDeleteRetryState?,
): BatchDeleteRetryState? {
    val untouched =
        attempts.drop(started).map {
            BatchDeleteOperationOutcome(it, BatchDeleteFailureCategory.PlatformUnavailable)
        }
    val uncertain = attempts.subList(completed.size, started).mapTo(mutableSetOf()) { it.selection.action.messageId }
    val safePrior =
        prior?.copy(
            originalAttempts = prior.originalAttempts.filterNot { it.selection.action.messageId in uncertain },
            failures = prior.failures.filterNot { it.attempt.selection.action.messageId in uncertain },
        )
    return reconcileCancelledBatchDelete(completed + untouched, safePrior, restrictsLocalMessageActions)
}
