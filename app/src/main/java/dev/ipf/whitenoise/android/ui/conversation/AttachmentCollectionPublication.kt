package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.AttachmentCollectionRegistry
import dev.ipf.whitenoise.android.state.CollectionChunk
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionDiscardTarget
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.OptimisticSendDiscard
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.claimCollectionResume
import dev.ipf.whitenoise.android.state.completeDurableAcceptance
import dev.ipf.whitenoise.android.state.discardOptimisticSend
import dev.ipf.whitenoise.android.state.optimisticSendIsMdkOwnedOrUnknown
import dev.ipf.whitenoise.android.state.skipItems
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.state.withUnresolvedAdmission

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
    // One failed probe must not keep a later, accepted file and its draft waiting for another Resume.
    var unresolved = false
    for (chunk in paused.chunks) {
        val row = failedPublication(chunk) ?: continue
        val status = resolvePublication(paused.id, row, lookup)
        if (paused.cancelRequested && status == CollectionTokenStatus.NOT_ACCEPTED) {
            val token = row.record.messageIdHex
            registry.update(paused.id) { it.withTokenStatuses(mapOf(token to status), registry.now()) }
            discardOptimisticSend(row.id, token, OptimisticSendDiscard.ABANDONED)
        } else if (status == CollectionTokenStatus.NOT_ACCEPTED) {
            recordCollectionNonAcceptance(paused.id, row)
        } else if (status == CollectionTokenStatus.UNRESOLVED) {
            unresolved = true
        }
    }
    if (unresolved) appState.present(R.string.error_try_again)
    return registry.operations.value[paused.id]?.takeIf { it.paused && !unresolved }
}

/** Look up each bubble just before its probe because a previous native read can suspend. */
private fun ConversationController.failedPublication(chunk: CollectionChunk): TimelineMessage? {
    if (chunk.state.isSettled || !chunk.admissionUnresolved) return null
    val row = chunk.clientToken?.let { optimisticMessages[collectionChunkKey(it)] }
    return row?.takeIf { it.status == MessageStatus.Failed }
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

/**
 * Probe under the commit lock, but defer withdrawal until Delete rechecks its owner after the suspension.
 * Null refuses the withdrawal. A failed batch check leaves the original row and chunk retryable together.
 */
internal suspend fun ConversationController.prepareCollectionWithdrawal(
    target: CollectionDiscardTarget?,
    key: String,
): (() -> Boolean)? {
    val noChange = { true }
    val row = optimisticMessages[key]
    if (target == null || row?.status != MessageStatus.Failed) return noChange
    val operation = appState.attachmentCollections.operations.value[target.operationId] ?: return noChange
    val chunk = operation.unsentChunk(target.token)
    val liveCaption = operation.liveCaption?.text?.isNotBlank() == true && chunk?.carriesCaption == true
    return when {
        chunk?.admissionUnresolved == true -> {
            if (confirmNonAcceptance(operation, row)) {
                { withdrawConfirmedCollectionToken(operation.id, target.token) }
            } else {
                null
            }
        }
        liveCaption && !canHandOverCaption(operation.id, row) -> null
        else -> noChange
    }
}

/** Only a local failure or confirmed non-acceptance can free the caption for another file. */
internal suspend fun ConversationController.canHandOverCaption(
    operationId: String,
    row: TimelineMessage,
): Boolean {
    val operation = appState.attachmentCollections.operations.value[operationId] ?: return false
    val chunk = operation.unsentChunk(row.record.messageIdHex) ?: return false
    return when {
        optimisticSendIsMdkOwnedOrUnknown(row.id) -> false
        !chunk.admissionUnresolved -> true
        else -> confirmNonAcceptance(operation, row)
    }
}

/** A Retry must settle earlier native ownership before the upload becomes cancellable again. */
internal suspend fun ConversationController.canRetryCollectionRow(
    run: CollectionRun,
    row: TimelineMessage,
): Boolean {
    val operation = appState.attachmentCollections.operations.value[run.operationId] ?: return false
    val chunk = operation.unsentChunk(row.record.messageIdHex) ?: return false
    if (row.status != MessageStatus.Failed || !chunk.admissionUnresolved) return true
    return appState.withGroupCommitLock(run.accountRef, run.groupIdHex) {
        confirmNonAcceptance(operation, row).also { notAccepted ->
            if (notAccepted) recordCollectionNonAcceptance(operation.id, row)
        }
    }
}

/** A confirmed rejection closes the preceding attempt before another upload can begin. */
private fun ConversationController.recordCollectionNonAcceptance(
    operationId: String,
    row: TimelineMessage,
) {
    appState.attachmentCollections.update(operationId) { it.withUnresolvedAdmission(row.record.messageIdHex, false) }
    retainedMediaUploads.get(row.id)?.admissionDispatched = false
}

/** Pause before another file can retire the composer draft, which alone retains caption text across restart. */
private suspend fun ConversationController.confirmNonAcceptance(
    operation: AttachmentCollectionOperation,
    row: TimelineMessage,
): Boolean {
    val lookup = appState.mdkCollectionTokenStatus(operation.accountRef, operation.groupIdHex)
    val status = resolvePublication(operation.id, row, lookup)
    val registry = appState.attachmentCollections
    val token = row.record.messageIdHex
    if (status == CollectionTokenStatus.UNRESOLVED && optimisticMessages[row.id] === row) {
        registry.update(operation.id) { current ->
            if (current.unsentChunk(token) == null) current else current.copy(paused = true)
        }
        appState.present(R.string.error_try_again)
    }
    return status == CollectionTokenStatus.NOT_ACCEPTED
}

/** Settles this exact token before its confirmed-unsent row is removed under the commit lock. */
internal fun ConversationController.withdrawConfirmedCollectionToken(
    operationId: String,
    token: String,
): Boolean {
    val registry = appState.attachmentCollections
    var withdrawn = false
    registry.update(operationId) { current ->
        val chunk = current.unsentChunk(token) ?: return@update current
        withdrawn = true
        if (current.cancelRequested) {
            current.withChunkState(
                chunk.id,
                CollectionChunkState.CANCELLED,
                CollectionItemState.CANCELLED,
                registry.now(),
            )
        } else {
            current.skipItems(chunk.itemIds.toSet(), registry.now())
        }
    }
    return withdrawn
}
