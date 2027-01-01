package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.cancelUnaccepted
import dev.ipf.whitenoise.android.state.withChunkState

/** An optimistic row can predate its projection into the visible timeline. */
private fun ConversationController.hasLiveCollectionRow(operation: AttachmentCollectionOperation): Boolean =
    operation.chunks.any { chunk ->
        val token = chunk.clientToken
        !chunk.state.isSettled && token != null && collectionChunkKey(token) in optimisticMessages
    }

/**
 * Cancels everything MDK has not accepted. A queued chunk is withdrawn through its bubble; if MDK already
 * owns it, the cancellation is refused there and the chunk later settles as sent. A paused send can
 * still have a live upload. Only discard a restored record directly when there is no local row to stop.
 */
internal suspend fun ConversationController.cancelCollection(
    operationId: String,
    discardPausedOnly: Boolean = false,
) {
    val registry = appState.attachmentCollections
    val before = registry.operations.value[operationId] ?: return
    if (discardPausedOnly && (!before.paused || !before.canDiscard)) return
    if (before.paused && !hasLiveCollectionRow(before)) {
        registry.discard(operationId)
    } else {
        cancelLiveCollection(before)
    }
}

/** Withdraw an upload even if it was paused after the optimistic message was queued. */
private suspend fun ConversationController.cancelLiveCollection(before: AttachmentCollectionOperation) {
    val registry = appState.attachmentCollections
    val cancelled = registry.update(before.id) { it.cancelUnaccepted(registry.now()) } ?: return
    // Tokens come from the cancelled snapshot, so one recorded after `before` is withdrawn as well, and a chunk
    // MDK accepted meanwhile is never touched.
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
            if (current.chunks.any { it.id == chunk.id && it.clientToken == token && !it.state.isSettled }) {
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
