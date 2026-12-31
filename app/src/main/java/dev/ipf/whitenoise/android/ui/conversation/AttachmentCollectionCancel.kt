package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.withChunkState

/**
 * Records Cancel before stopping local uploads. A dispatched token stays probeable until its native status is
 * known, including when a paused collection has no local row. A failed journal write leaves Cancel available.
 */
internal suspend fun ConversationController.cancelCollection(
    operationId: String,
    discardPausedOnly: Boolean = false,
) {
    val registry = appState.attachmentCollections
    val (before, cancelled) =
        registry.cancellations
            .record(operationId, discardPausedOnly)
            .onFailure { appState.present(R.string.error_try_again, R.string.share_import_storage) }
            .getOrNull() ?: return
    withdrawCollectionRows(before, cancelled)
    reconcileCancelledCollection(cancelled)
    appState.finishCollectionDraftCleanup(operationId)
}

/** Withdraw an upload even if it was paused after the optimistic message was queued. */
private suspend fun ConversationController.withdrawCollectionRows(
    before: AttachmentCollectionOperation,
    cancelled: AttachmentCollectionOperation,
) {
    val registry = appState.attachmentCollections
    // Include a token recorded while the stop was pending, but leave accepted sends alone.
    val wasOpen = before.chunks.filter { !it.state.isSettled }.mapTo(hashSetOf()) { it.id }
    val withdrawn =
        cancelled.chunks.filter { chunk ->
            chunk.state != CollectionChunkState.ACCEPTED && (!chunk.state.isSettled || chunk.id in wasOpen)
        }
    withdrawn.forEach { chunk ->
        val token = chunk.clientToken ?: return@forEach
        if (!withdrawCollectionRow(token)) return@forEach
        // A paused runner may have exited before observing the failure. Settle only the row we withdrew.
        registry.update(before.id) { current ->
            val live = current.chunks.firstOrNull { it.id == chunk.id && it.clientToken == token }
            if (live != null && !live.state.isSettled && !live.admissionUnresolved) {
                current.withChunkState(
                    chunk.id,
                    CollectionChunkState.CANCELLED,
                    CollectionItemState.CANCELLED,
                    registry.now(),
                )
            } else {
                current
            }
        }
    }
}

/** Probe dispatched tokens whose optimistic row vanished, retaining incomplete answers for the next recovery. */
private suspend fun ConversationController.reconcileCancelledCollection(cancelled: AttachmentCollectionOperation) {
    val registry = appState.attachmentCollections
    appState.withGroupCommitLock(cancelled.accountRef, cancelled.groupIdHex) {
        val current = registry.operations.value[cancelled.id] ?: return@withGroupCommitLock
        val unresolved = current.chunks.filter { it.admissionUnresolved && !it.state.isSettled }
        if (unresolved.isEmpty()) return@withGroupCommitLock
        val lookup = appState.mdkCollectionTokenStatus(current.accountRef, current.groupIdHex)
        val statuses = missingCollectionRowStatuses(current.copy(chunks = unresolved), lookup)
        registry.update(cancelled.id) { live ->
            val checked = live.withTokenStatuses(statuses, registry.now())
            checked.copy(paused = checked.chunks.any { it.admissionUnresolved && !it.state.isSettled })
        }
    }
}

/** Only a successful local withdrawal can finish an upload. Native ownership still wins a late cancellation. */
private suspend fun ConversationController.withdrawCollectionRow(token: String): Boolean {
    val key = collectionChunkKey(token)
    val local = optimisticMessages[key]
    val item = local ?: timeline.firstOrNull { it.id == key } ?: return false
    val failed = item.status == MessageStatus.Failed
    return if (failed && local == null) {
        discardFailedSend(item)
        false
    } else {
        deleteMessage(item.record, presentFailure = failed, optimisticKeyOverride = key) && key !in optimisticMessages
    }
}
