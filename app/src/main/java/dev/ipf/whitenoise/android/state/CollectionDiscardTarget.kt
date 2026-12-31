package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationKind
import kotlinx.coroutines.flow.StateFlow
import java.util.WeakHashMap

/** Keep the original file identity even when an earlier deletion outlasts its optimistic message. */
internal fun ConversationController.captureBatchTarget(attempt: BatchDeleteAttempt): BatchDeleteAttempt {
    val id = attempt.selection.action.messageId
    val account = boundAccountRef
    val localSend = attempt.operation == BatchDeleteOperationKind.DeleteForEveryone && isOptimisticMessageId(id)
    if (account == null || !localSend || attempt.collectionTarget != null) return attempt
    val target = appState.attachmentCollections.discards.capture(account, group.groupIdHex, id)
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
) {
    @Volatile
    var retiredUnsent = false
}

/** A pending Delete keeps its own outcome without retaining old uploads or a history of completed sends. */
internal class CollectionDiscardTargets(
    private val lock: Any,
    private val operations: StateFlow<Map<String, AttachmentCollectionOperation>>,
) {
    private val waiting = WeakHashMap<CollectionDiscardTarget, Unit>()

    /** Capture the file and register interest in its final state atomically with registry removal. */
    fun capture(
        account: String,
        groupId: String,
        token: String,
    ): CollectionDiscardTarget? =
        synchronized(lock) {
            operations.value.values
                .filter { it.accountRef == account && it.groupIdHex == groupId }
                .firstNotNullOfOrNull { op ->
                    op.unsentChunk(token)?.let { CollectionDiscardTarget(op.id, it.id, token) }
                }?.also { waiting[it] = Unit }
        }

    /** Called under the registry lock. Only an explicit skip or cancellation proves that the file never sent. */
    fun retire(operation: AttachmentCollectionOperation) {
        waiting.keys.removeAll { target ->
            if (target.operationId != operation.id) return@removeAll false
            val state = operation.chunks.firstOrNull { it.id == target.chunkId }?.state
            target.retiredUnsent = state == CollectionChunkState.SKIPPED || state == CollectionChunkState.CANCELLED
            true
        }
    }
}

/** Skip only an unqueued successor. A replacement send with its own token may already belong to MDK. */
internal fun AttachmentCollectionRegistry.skipWithdrawnChunk(target: CollectionDiscardTarget): Result<Unit> {
    // A missing operation may have sent a replacement. Check the outcome captured before retirement.
    var skipped = false
    val updated =
        update(target.operationId) { current ->
            val chunk = current.chunks.firstOrNull { it.id == target.chunkId }
            when {
                chunk?.state == CollectionChunkState.SKIPPED || chunk?.state == CollectionChunkState.CANCELLED -> {
                    skipped = true
                    current
                }
                chunk == null || chunk.state == CollectionChunkState.ACCEPTED -> current
                chunk.clientToken != null -> {
                    // Cancel sending withdrew this exact row under the lock. The runner settles the upload later.
                    skipped = current.cancelRequested && chunk.clientToken == target.token
                    current
                }
                else -> {
                    skipped = true
                    current.skipItems(chunk.itemIds.toSet(), now())
                }
            }
        }
    if (skipped || (updated == null && target.retiredUnsent)) return Result.success(Unit)
    return Result.failure(IllegalStateException("Send ownership changed"))
}
