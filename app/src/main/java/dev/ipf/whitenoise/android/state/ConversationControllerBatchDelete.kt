package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationKind
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationOutcome
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteRetryState
import dev.ipf.whitenoise.android.ui.conversation.executeBatchDelete
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Deletes one message through its normal confirmation and preserves the structured outcome. */
internal suspend fun ConversationController.deleteMessageResult(
    message: AppMessageRecordFfi,
    presentFailure: Boolean = true,
    optimisticKeyOverride: String? = null,
): Result<Unit> {
    val account = boundAccountRef
    return when {
        account == null -> Result.failure(IllegalStateException("Conversation account unavailable"))
        isOptimisticMessageId(message.messageIdHex) -> {
            val result = cancelOptimisticSendResult(message, optimisticKeyOverride)
            if (result.isFailure && presentFailure) {
                appState.presentFailure(
                    R.string.toast_couldnt_delete_message,
                    "MESSAGE_CANCEL",
                    requireNotNull(result.exceptionOrNull()),
                )
            }
            result
        }
        // Same capability model the delete surface renders from; re-checked
        // here so the mutation path stays authoritative even if a stale or
        // forged UI state requests an unauthorized scope. Also makes repeat
        // requests idempotent: once the optimistic tombstone is set, the
        // capability reads alreadyDeleted and the second call is a no-op.
        !deleteCapabilityFor(message).canDeleteForEveryone ->
            Result.failure(SecurityException("Delete capability unavailable"))
        else -> {
            val target = message.messageIdHex
            optimisticDeleteTombstones = optimisticDeleteTombstones + target
            runCatchingCancellable(
                onCancellation = { rollbackOptimisticDelete(target) },
            ) {
                deleteMessageForEveryone(account, target) {
                    appState.marmotIo { commit { deleteMessage(account, group.groupIdHex, target) } }
                }
            }.onFailure { failure ->
                rollbackOptimisticDelete(target)
                if (presentFailure) {
                    appState.presentFailure(R.string.toast_couldnt_delete_message, "MESSAGE_DELETE", failure)
                }
            }
        }
    }
}

/** Captures the batch before notifying the caller and runs its native work on the process mutation scope. */
internal fun ConversationController.submitBatchDelete(
    attempts: List<BatchDeleteAttempt>,
    priorRetryState: BatchDeleteRetryState?,
    onAccepted: () -> Unit,
) {
    val unavailable = controllerCleared || attempts.isEmpty()
    if (unavailable || !ownsPreparedBatchDelete() || restrictsLocalMessageActions) return
    val presentation = batchDeletePresentation
    if (!presentation.submissionGuard.tryStart()) return
    val distinctAttempts = attempts.distinctBy { it.selection.action.messageId }.map { captureBatchTarget(it) }
    val targets = distinctAttempts.associate { it.selection.action.messageId to it.collectionTarget }
    prepareBatchDelete(distinctAttempts)
    presentation.inFlight.value = true
    onAccepted()
    appState.launchMutation {
        val completedOutcomes = mutableListOf<BatchDeleteOperationOutcome>()
        val dispatched = AtomicBoolean()
        val onDispatch = { dispatched.set(true) }
        try {
            val result =
                runCatchingCancellable(
                    onCancellation = {
                        publishInterruptedBatchDeleteRetry(
                            distinctAttempts,
                            dispatched.get(),
                            completedOutcomes,
                            priorRetryState,
                        )
                    },
                ) {
                    executeBatchDelete(
                        attempts = distinctAttempts,
                        deleteForEveryone = { commitPreparedBatchDelete(it, onDispatch, targets[it.messageIdHex]) },
                        hideLocally = { commitPreparedBatchLocalHide(it, onDispatch) },
                        onOutcome = { outcome ->
                            completedOutcomes += outcome
                            dispatched.set(false)
                            requirePreparedBatchDeleteOwner()
                            val target = outcome.attempt.selection.action.messageId
                            presentation.finishPendingRemoval(
                                target,
                                mayRestore = !outcome.succeeded && canRestoreMessageAfterRemoval(target),
                            )
                        },
                    )
                }.getOrThrow()
            if (!ownsPreparedBatchDelete()) return@launchMutation
            val retryState = priorRetryState?.afterRetry(result) ?: BatchDeleteRetryState.from(result)
            presentation.retryState.value =
                retryState.takeIf { it.failures.isNotEmpty() && !restrictsLocalMessageActions }
            if (retryState.failures.isEmpty()) {
                presentConversationTransient(R.string.batch_delete_complete)
            }
        } finally {
            presentation.releasePendingRemovals(this::canRestoreMessageAfterRemoval)
            presentation.submissionGuard.finish()
            presentation.inFlight.value = false
        }
    }
}

/** A published delete, timeline removal or durable hide still excludes the message after pending work stops. */
internal fun ConversationController.canRestoreMessageAfterRemoval(messageId: String): Boolean {
    val current = currentBatchDeleteConversation()
    return ownsBatchDeleteAccount() &&
        !current.hasBatchDeleteTombstone(messageId) &&
        messageId !in current.pendingTimelineRemovedMessageIds &&
        messageId !in appState.cachedHiddenMessageIdsInGroup(boundAccountRef, group.groupIdHex)
}

/** Admit every permitted scope in one presentation update before starting any I/O. */
internal fun ConversationController.prepareBatchDelete(attempts: List<BatchDeleteAttempt>) {
    val accountAvailable = boundAccountRef != null
    val allowed =
        attempts.filter { attempt ->
            val record = attempt.selection.record
            val capability = deleteCapabilityFor(record)
            accountAvailable &&
                record.messageIdHex == attempt.selection.action.messageId &&
                group.groupIdHex == record.groupIdHex &&
                when (attempt.operation) {
                    BatchDeleteOperationKind.DeleteForEveryone ->
                        capability.canDeleteForEveryone || canRetryWithdrawnFile(attempt)
                    BatchDeleteOperationKind.HideLocally -> capability.canDeleteForMe
                }
        }
    batchDeletePresentation.pendingIds.value = allowed.mapTo(mutableSetOf()) { it.selection.action.messageId }
    batchDeletePresentation.pendingLocalHideIds.value =
        allowed
            .filter { it.operation == BatchDeleteOperationKind.HideLocally }
            .mapTo(mutableSetOf()) { it.selection.action.messageId }
}

/** Publishes a permitted batch item under the ordinary delete lock and cache-cleanup boundary. */
internal suspend fun ConversationController.commitPreparedBatchDelete(
    record: AppMessageRecordFfi,
    onDispatch: () -> Unit = {},
    collectionTarget: CollectionDiscardTarget? = null,
): Result<Unit> =
    runCatchingCancellable {
        val account = requireNotNull(boundAccountRef)
        val target = record.messageIdHex
        checkPreparedBatchDelete(target)
        if (isOptimisticMessageId(target)) {
            cancelOptimisticSendResult(record, capturedTarget = collectionTarget) {
                requirePreparedBatchDeleteOwner()
                onDispatch()
                true
            }.getOrThrow()
        } else {
            commitPreparedBatchRemoteDelete(account, record, onDispatch)
        }
    }

/**
 * Rechecks the current mounted roster in the commit lock. A cold remount waits outside the lock and
 * the next attempt picks up the newest owner, including a different remount or a settled denial.
 */
private suspend fun ConversationController.commitPreparedBatchRemoteDelete(
    account: String,
    record: AppMessageRecordFfi,
    onDispatch: () -> Unit,
) {
    val target = record.messageIdHex
    while (true) {
        try {
            deleteMessageForEveryone(account, target) {
                val latest = currentBatchDeleteConversation()
                checkPreparedBatchDelete(target)
                if (!latest.hasBatchDeleteTombstone(target)) {
                    latest.requireBatchDeleteAuthority(record)
                    dispatchPreparedBatchDelete(this, account, target, onDispatch)
                }
            }
            if (ownsPreparedBatchDelete()) {
                val latest = currentBatchDeleteConversation()
                latest.optimisticDeleteTombstones = latest.optimisticDeleteTombstones + target
            }
            return
        } catch (pending: BatchDeleteRosterPending) {
            snapshotFlow {
                !ownsPreparedBatchDelete() ||
                    currentBatchDeleteConversation() !== pending.controller ||
                    !pending.controller.isWaitingForBatchDeleteRoster()
            }.first { it }
            requirePreparedBatchDeleteOwner()
        }
    }
}

/** Refuses a settled denial and identifies an unverified roster that could still settle. */
private fun ConversationController.requireBatchDeleteAuthority(record: AppMessageRecordFfi) {
    if (isWaitingForBatchDeleteRoster()) {
        throw BatchDeleteRosterPending(this)
    }
    if (!deleteCapabilityFor(record, alreadyDeleted = false).canDeleteForEveryone) {
        throw SecurityException("Delete capability unavailable")
    }
}

/** Releases the commit lock while the live successor is still loading its roster. */
private class BatchDeleteRosterPending(
    val controller: ConversationController,
) : Exception()

/** Persists an admitted device-only hide and refreshes the current owner's transcript. */
internal suspend fun ConversationController.commitPreparedBatchLocalHide(
    messageId: String,
    onDispatch: () -> Unit = {},
): Result<Unit> =
    runCatchingCancellable {
        checkPreparedBatchDelete(messageId)
        if (messageId !in batchDeletePresentation.pendingLocalHideIds.value) {
            throw SecurityException("Local hide capability unavailable")
        }
        check(!currentBatchDeleteConversation().restrictsLocalMessageActions)
        val hidden =
            appState.hideMessageForMe(
                boundAccountRef,
                group.groupIdHex,
                messageId,
                mayPublish = this::ownsBatchDeleteAccount,
                requireOwner = {
                    requirePreparedBatchDeleteOwner()
                    onDispatch()
                },
            )
        if (hidden && ownsPreparedBatchDelete()) currentBatchDeleteConversation().publishTimelineFromIndexes()
        // The admitted write survives cancellation. Reconcile unresolved items before reporting ordinary failures.
        currentCoroutineContext().ensureActive()
        if (!hidden) throw IOException("Local message hide was not persisted")
    }

/** Returns the newest eligible remount, falling back to the admitted controller after Back. */
private fun ConversationController.currentBatchDeleteConversation(): ConversationController =
    appState.conversationControllers.snapshot().lastOrNull {
        it.conversationRuntimeGeneration == conversationRuntimeGeneration &&
            it.acceptsConversationActionOwner(boundAccountRef, group.groupIdHex)
    } ?: this

/** Includes MDK updates that reached the current view before its queued batch item. */
private fun ConversationController.hasBatchDeleteTombstone(messageId: String): Boolean =
    messageId in optimisticDeleteTombstones || retainedTimelineItem(messageId)?.projected?.deleted == true

/** Requires the original owner and an item admitted into the active batch. */
private fun ConversationController.checkPreparedBatchDelete(messageId: String) {
    requirePreparedBatchDeleteOwner()
    if (messageId !in batchDeletePresentation.pendingIds.value) throw SecurityException("Delete capability unavailable")
}
