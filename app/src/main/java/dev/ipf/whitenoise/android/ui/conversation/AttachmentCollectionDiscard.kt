package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.cancelOptimisticSendResult
import dev.ipf.whitenoise.android.state.claimCollectionResume
import dev.ipf.whitenoise.android.state.optimisticSendIsMdkOwnedOrUnknown
import dev.ipf.whitenoise.android.state.releaseCollectionResume

/** Keep the paused record in charge of Retry until every local row has been withdrawn. */
internal suspend fun ConversationController.discardPausedCollection(operationId: String) {
    val registry = appState.attachmentCollections
    val paused = registry.operations.value[operationId] ?: return
    val sameChat = paused.accountRef == boundAccountRef && paused.groupIdHex == group.groupIdHex
    val canDiscard = sameChat && paused.paused && paused.canDiscard
    if (!canDiscard || !claimCollectionResume(operationId)) return
    try {
        withdrawPausedRows(paused)
        val current = registry.operations.value[operationId]
        if (current?.paused == true && current.canDiscard) discardReconciledRows(current)
    } finally {
        releaseCollectionResume(operationId)
    }
}

/** Only the original local row may be cancelled. An acceptance that wins the commit lock still owns its file. */
private suspend fun ConversationController.withdrawPausedRows(paused: AttachmentCollectionOperation) {
    val registry = appState.attachmentCollections
    paused.chunks.filterNot { it.state.isSettled }.forEach { chunk ->
        val token = chunk.clientToken ?: return@forEach
        val key = collectionChunkKey(token)
        val row = optimisticMessages[key] ?: return@forEach
        if (!optimisticSendIsMdkOwnedOrUnknown(key)) {
            cancelOptimisticSendResult(row.record, optimisticKeyOverride = key) {
                val current = registry.operations.value[paused.id]
                current?.paused == true &&
                    current.unsentChunk(token)?.id == chunk.id &&
                    !optimisticSendIsMdkOwnedOrUnknown(key)
            }
        }
    }
}

/** A missing bubble alone does not prove withdrawal. Reconcile its token before releasing stored originals. */
private suspend fun ConversationController.discardReconciledRows(paused: AttachmentCollectionOperation) {
    val registry = appState.attachmentCollections
    val statuses =
        collectionTokenStatuses(
            paused,
            { token -> collectionChunkKey(token) in optimisticMessages },
            appState.mdkCollectionTokenStatus(paused.accountRef, paused.groupIdHex),
        )
    val stillOwned =
        paused.chunks.any { chunk ->
            !chunk.state.isSettled && chunk.clientToken != null && chunk.clientToken !in statuses
        }
    if (registry.operations.value[paused.id] != paused) return
    if (stillOwned || CollectionTokenStatus.UNRESOLVED in statuses.values) {
        appState.present(R.string.error_try_again)
        return
    }
    registry.update(paused.id) { it.withTokenStatuses(statuses, registry.now()) }
    registry.discard(paused.id)
}
