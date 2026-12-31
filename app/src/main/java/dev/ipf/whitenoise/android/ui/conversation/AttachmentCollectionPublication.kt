package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.AttachmentCollectionRegistry
import dev.ipf.whitenoise.android.state.CollectionDiscardTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.OptimisticSendDiscard
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.claimCollectionResume
import dev.ipf.whitenoise.android.state.completeDurableAcceptance
import dev.ipf.whitenoise.android.state.discardOptimisticSend
import dev.ipf.whitenoise.android.state.optimisticSendIsMdkOwnedOrUnknown

/** Claim before waiting for a paused runner, so another tap cannot start a second one. */
internal fun AttachmentCollectionRegistry.claimPausedResume(operationId: String): Boolean =
    operations.value[operationId]?.paused == true && claimCollectionResume(operationId)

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

/** Delete can transfer a skipped caption too, even while the runner waits on its own status probe. */
internal suspend fun ConversationController.canDeleteCaptionCarrier(
    target: CollectionDiscardTarget?,
    key: String,
): Boolean {
    val row = optimisticMessages[key]
    val operation = target?.let { appState.attachmentCollections.operations.value[it.operationId] }
    val carrier =
        operation?.liveCaption?.text?.isNotBlank() == true &&
            operation.unsentChunk(target.token)?.carriesCaption == true
    return !carrier || row?.status != MessageStatus.Failed || canHandOverCaption(operation.id, row)
}

/** Only a local failure or confirmed non-acceptance can free the caption for another file. */
internal suspend fun ConversationController.canHandOverCaption(
    operationId: String,
    row: TimelineMessage,
): Boolean {
    val operation = appState.attachmentCollections.operations.value[operationId] ?: return false
    return when {
        optimisticSendIsMdkOwnedOrUnknown(row.id) -> false
        !row.mediaAdmissionDispatched -> true
        else -> confirmNonAcceptance(operation, row)
    }
}

/** A live runner reaches this point for both row and batch Retry. Eviction must never mint a second accepted send. */
internal suspend fun ConversationController.canRetryCollectionRow(
    run: CollectionRun,
    row: TimelineMessage,
): Boolean {
    val interrupted = row.mediaAdmissionDispatched && row.status == MessageStatus.Failed
    val operation = appState.attachmentCollections.operations.value[run.operationId]
    return !interrupted ||
        retainedMediaUploads.get(row.id) != null ||
        (operation != null && confirmNonAcceptance(operation, row))
}

/** Pause before another file can retire the composer draft, which alone retains caption text across restart. */
private suspend fun ConversationController.confirmNonAcceptance(
    operation: AttachmentCollectionOperation,
    row: TimelineMessage,
): Boolean {
    val lookup = appState.mdkCollectionTokenStatus(operation.accountRef, operation.groupIdHex)
    val status = resolvePublication(operation.id, row, lookup)
    if (status == CollectionTokenStatus.UNRESOLVED && optimisticMessages[row.id] === row) {
        val registry = appState.attachmentCollections
        registry.update(operation.id) { current ->
            if (current.unsentChunk(row.record.messageIdHex) == null) current else current.copy(paused = true)
        }
        appState.present(R.string.error_try_again)
    }
    return status == CollectionTokenStatus.NOT_ACCEPTED
}
