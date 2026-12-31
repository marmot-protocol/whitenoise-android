package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.OptimisticSendDiscard
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.completeDurableAcceptance
import dev.ipf.whitenoise.android.state.discardOptimisticSend
import dev.ipf.whitenoise.android.state.optimisticSendIsMdkOwnedOrUnknown

/** A visible failed bubble can still be native-owned. Check it before Resume drops or replaces any tokens. */
internal suspend fun ConversationController.reconcilePausedPublications(
    paused: AttachmentCollectionOperation,
    lookup: suspend (String) -> CollectionTokenStatus?,
): AttachmentCollectionOperation? {
    val registry = appState.attachmentCollections
    if (paused.accountRef != boundAccountRef || paused.groupIdHex != group.groupIdHex) return null
    val unresolved =
        paused.chunks.filterNot { it.state.isSettled }.any { chunk ->
            val row = chunk.clientToken?.let { optimisticMessages[collectionChunkKey(it)] }
            row?.status == MessageStatus.Failed &&
                row.mediaAdmissionDispatched &&
                resolvePublication(paused.id, row, lookup) == CollectionTokenStatus.UNRESOLVED
        }
    if (unresolved) appState.present(R.string.error_try_again)
    return registry.operations.value[paused.id]?.takeIf { it.paused && !unresolved }
}

/** Rows still in the local queue keep their token until their runner has withdrawn or confirmed them. */
internal suspend fun ConversationController.missingCollectionRowStatuses(
    paused: AttachmentCollectionOperation,
    lookup: suspend (String) -> CollectionTokenStatus?,
): Map<String, CollectionTokenStatus> {
    val queued = { token: String -> collectionChunkKey(token) in optimisticMessages }
    return collectionTokenStatuses(paused, queued, lookup)
}

/**
 * Once admission was dispatched a failed bubble cannot prove the file is unsent, even after cache eviction.
 * Settle confirmed ownership through the original acceptance callback, and remove just the failed placeholder.
 * MDK owns the actual message and will project it. A competing row change invalidates this lookup.
 */
internal suspend fun ConversationController.resolvePublication(
    operationId: String,
    row: TimelineMessage,
    lookup: suspend (String) -> CollectionTokenStatus?,
): CollectionTokenStatus {
    val token = row.record.messageIdHex
    val registry = appState.attachmentCollections
    val status = lookup(token) ?: CollectionTokenStatus.UNRESOLVED
    val current = registry.operations.value[operationId]
    val sameRow = optimisticMessages[row.id] === row && !optimisticSendIsMdkOwnedOrUnknown(row.id)
    if (!sameRow || current?.unsentChunk(token) == null) return CollectionTokenStatus.UNRESOLVED
    if (status == CollectionTokenStatus.ACCEPTED && row.status == MessageStatus.Failed) {
        completeDurableAcceptance(row.id)
        registry.update(operationId) { it.withTokenStatuses(mapOf(token to status), registry.now()) }
        discardOptimisticSend(row.id, token, OptimisticSendDiscard.ABANDONED)
    }
    return status
}

/** Only a local failure or confirmed non-acceptance can free the caption for another file. */
internal suspend fun ConversationController.canHandOverCaption(
    operationId: String,
    row: TimelineMessage,
): Boolean {
    if (optimisticSendIsMdkOwnedOrUnknown(row.id)) return false
    if (!row.mediaAdmissionDispatched) return true
    val operation = appState.attachmentCollections.operations.value[operationId] ?: return false
    val lookup = appState.mdkCollectionTokenStatus(operation.accountRef, operation.groupIdHex)
    return resolvePublication(operationId, row, lookup) == CollectionTokenStatus.NOT_ACCEPTED
}

/** A live runner reaches this point for both row and batch Retry. Eviction must never mint a second accepted send. */
internal suspend fun ConversationController.canRetryCollectionRow(
    run: CollectionRun,
    row: TimelineMessage,
): Boolean {
    val interrupted = row.mediaAdmissionDispatched && row.status == MessageStatus.Failed
    if (!interrupted || retainedMediaUploads.get(row.id) != null) {
        return true
    }
    val lookup = appState.mdkCollectionTokenStatus(run.accountRef, run.groupIdHex)
    val status = resolvePublication(run.operationId, row, lookup)
    if (status == CollectionTokenStatus.UNRESOLVED) {
        val registry = appState.attachmentCollections
        registry.update(run.operationId) { current ->
            if (current.unsentChunk(row.record.messageIdHex) == null) current else current.copy(paused = true)
        }
        appState.present(R.string.error_try_again)
    }
    return status == CollectionTokenStatus.NOT_ACCEPTED
}
