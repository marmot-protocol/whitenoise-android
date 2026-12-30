package dev.ipf.whitenoise.android.state

/** Stable identity of the file Delete targeted before waiting for an in-flight caption handover. */
internal class CollectionDiscardTarget(
    val operationId: String,
    val chunkId: String,
)

/** Capture the original chunk while its timeline row still names the old upload. */
internal fun AttachmentCollectionRegistry.discardTarget(
    account: String,
    groupId: String,
    token: String,
): CollectionDiscardTarget? =
    operations.value.values
        .filter { it.accountRef == account && it.groupIdHex == groupId }
        .firstNotNullOfOrNull { op -> op.unsentChunk(token)?.let { CollectionDiscardTarget(op.id, it.id) } }

/** Skip only an unqueued successor. A replacement send with its own token may already belong to MDK. */
internal fun AttachmentCollectionRegistry.skipWithdrawnChunk(target: CollectionDiscardTarget): Result<Unit> {
    var changed = false
    update(target.operationId) { current ->
        val chunk = current.chunks.firstOrNull { it.id == target.chunkId }
        when {
            chunk?.state == CollectionChunkState.SKIPPED || chunk?.state == CollectionChunkState.CANCELLED -> current
            chunk == null || chunk.state == CollectionChunkState.ACCEPTED || chunk.clientToken != null -> {
                changed = true
                current
            }
            else -> current.skipItems(chunk.itemIds.toSet(), now())
        }
    }
    return if (changed) Result.failure(IllegalStateException("Send ownership changed")) else Result.success(Unit)
}
