package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationKind

/** Keep the original file identity even when an earlier deletion outlasts its optimistic message. */
internal fun ConversationController.captureBatchTarget(attempt: BatchDeleteAttempt): BatchDeleteAttempt {
    val id = attempt.selection.action.messageId
    val account = boundAccountRef
    val localSend = attempt.operation == BatchDeleteOperationKind.DeleteForEveryone && isOptimisticMessageId(id)
    if (account == null || !localSend || attempt.collectionTarget != null) return attempt
    val target = appState.attachmentCollections.discardTarget(account, group.groupIdHex, id)
    return attempt.copy(collectionTarget = target)
}

/** A retry can follow only its cancelled local row, never a new send that has claimed the same file. */
internal fun ConversationController.canRetryWithdrawnFile(attempt: BatchDeleteAttempt): Boolean {
    val target = attempt.collectionTarget ?: return false
    val op = appState.attachmentCollections.operations.value[target.operationId]
    val token = attempt.selection.action.messageId
    return target.token == token &&
        isOptimisticMessageId(token) &&
        optimisticSendPhases["msg:$token"] == OptimisticSendPhase.CANCELLED &&
        op != null &&
        op.accountRef == boundAccountRef &&
        op.groupIdHex == group.groupIdHex &&
        op.chunks.any { it.id == target.chunkId && it.clientToken == null && it.state != CollectionChunkState.ACCEPTED }
}

/** Stable identity of the file Delete targeted before waiting for an in-flight caption handover. */
internal class CollectionDiscardTarget(
    val operationId: String,
    val chunkId: String,
    val token: String,
)

/** Capture the original chunk while its timeline row still names the old upload. */
internal fun AttachmentCollectionRegistry.discardTarget(
    account: String,
    groupId: String,
    token: String,
): CollectionDiscardTarget? =
    operations.value.values
        .filter { it.accountRef == account && it.groupIdHex == groupId }
        .firstNotNullOfOrNull { op -> op.unsentChunk(token)?.let { CollectionDiscardTarget(op.id, it.id, token) } }

/** Skip only an unqueued successor. A replacement send with its own token may already belong to MDK. */
internal fun AttachmentCollectionRegistry.skipWithdrawnChunk(target: CollectionDiscardTarget): Result<Unit> {
    // A missing operation may already have sent the replacement. Only a matching record proves the skip.
    var skipped = false
    update(target.operationId) { current ->
        val chunk = current.chunks.firstOrNull { it.id == target.chunkId }
        when {
            chunk?.state == CollectionChunkState.SKIPPED || chunk?.state == CollectionChunkState.CANCELLED -> {
                skipped = true
                current
            }
            chunk == null || chunk.state == CollectionChunkState.ACCEPTED || chunk.clientToken != null -> current
            else -> {
                skipped = true
                current.skipItems(chunk.itemIds.toSet(), now())
            }
        }
    }
    return if (skipped) Result.success(Unit) else Result.failure(IllegalStateException("Send ownership changed"))
}
