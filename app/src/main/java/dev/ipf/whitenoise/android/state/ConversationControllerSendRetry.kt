package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R

/**
 * Retries a failed media send [current] through the shared upload path. A collection can prepare its chunk
 * from the original selection after the bounded retry cache evicts the failed upload. A message its collection
 * set aside is retried by that collection's runner, one message at a time.
 */
internal suspend fun ConversationController.retryFailedMediaSend(
    account: String,
    key: String,
    current: TimelineMessage,
) {
    if (requeueSetAsideChunk(account, current)) return
    if (recoverCollectionRetry(account, key, current)) return
    val mediaOrder = retriedTimelineOrder(current.timelineOrder) { nextOptimisticTimelineOrder() }
    val mediaTempId = current.record.messageIdHex
    optimisticMessages[key] =
        current.copy(
            status = MessageStatus.Pending,
            timelineOrder = mediaOrder,
        )
    optimisticSendPhases[key] = OptimisticSendPhase.PRE_ACCEPTANCE
    // Ordinary retries keep the same upload and client token. performMediaUpload reports when
    // a standalone attachment's payload has been evicted and needs to be attached again.
    activeUploadKeys.add(key)
    appState.trackInFlightMediaUpload(conversationAccountRef, group.groupIdHex, key)
    publishTimelineFromIndexes()
    // The retry is a fresh pending send from the list's point of view:
    // flip the row's failed preview back to pending and re-bump its
    // position. performMediaUpload owns the terminal state.
    appState
        .boundChats(conversationAccountRef)
        ?.applyOptimisticSentPreview(
            group.groupIdHex,
            retryPreview(mediaTempId, current.record),
        )
    appState.pendingSendDiagnostics.startMediaSend(mediaTempId, manualRetry = true)
    performMediaUpload(account, key, mediaTempId, mediaOrder, current.record)
}

/**
 * Hands a Retry on a failed message to the collection that set its chunk aside, and tells whether the caller has
 * nothing left to do. The collection's runner sends one message at a time and retries this one when its turn comes,
 * so a second tap while it waits changes nothing. A paused collection has no runner, so the caller retries the
 * message itself and its acceptance settles the chunk. While another message of that paused collection is being
 * sent, the Retry is declined with the paused notice, which keeps the collection to one upload at a time.
 */
private fun ConversationController.requeueSetAsideChunk(
    account: String,
    failed: TimelineMessage,
): Boolean {
    val registry = appState.attachmentCollections
    val token = failed.record.messageIdHex
    val waiting = setOf(CollectionChunkState.FAILED, CollectionChunkState.PLANNED)
    val operation =
        registry.operations.value.values.firstOrNull { candidate ->
            !candidate.cleanupOnly &&
                candidate.accountRef == account &&
                candidate.groupIdHex == group.groupIdHex &&
                candidate.unsentChunk(token)?.state in waiting
        } ?: return false
    var handedOver = false
    var declined: AttachmentCollectionOperation? = null
    registry.update(operation.id) { current ->
        val chunk = current.unsentChunk(token)?.takeIf { it.state in waiting }
        handedOver = chunk != null && !current.cancelRequested && !current.paused
        declined = current.takeIf { chunk != null && it.paused && sendsAnotherChunk(it, token) }
        if (chunk != null && handedOver) current.withFailedRequeued(registry.now(), setOf(chunk.id)) else current
    }
    declined?.let { paused ->
        val notice = AppText.Resource(R.string.attachment_collection_paused, listOf(paused.published, paused.total))
        val kind = TransientNoticeKind.Information
        appState.presentConversationTransient(account, paused.groupIdHex, notice, kind = kind)
    }
    return handedOver || declined != null
}

/** Whether a message of [operation] other than [token] is being sent right now. */
private fun ConversationController.sendsAnotherChunk(
    operation: AttachmentCollectionOperation,
    token: String,
): Boolean =
    operation.chunks.any { chunk ->
        val other = chunk.clientToken?.takeIf { it != token && !chunk.state.isSettled }
        other != null && optimisticMessages["msg:$other"]?.status == MessageStatus.Pending
    }

/**
 * Skips the chunk whose message [token] was withdrawn while the chunk still named it, which is what a discard by the
 * person does, and tells whether it skipped one. The skip happens in the same step as the withdrawal and its journal
 * write is queued at once, so the runner never resumes a discarded file, and a restart does not either once that
 * write succeeds — a failed write leaves the file eligible after a restart, see below. That holds for a failed or
 * waiting message and for one still uploading: a restart that found the file uploading would send it again.
 * A collection that withdraws its own message clears the chunk's token first and is left alone, and so is a send
 * being cancelled, whose runner settles the chunk as cancelled.
 *
 * The caller waits for that journal write but cannot undo the withdrawal when the write fails, for example with
 * storage full. The skip then holds for the running app, and the send's next change writes the whole record again,
 * skip included. A restart before a write succeeds reads the older record, in which the file is still unsent.
 */
internal fun ConversationController.skipDiscardedCollectionChunk(token: String): Boolean {
    val registry = appState.attachmentCollections
    val waiting = setOf(CollectionChunkState.FAILED, CollectionChunkState.PLANNED)
    val discarded = { candidate: AttachmentCollectionOperation ->
        val chunk = candidate.unsentChunk(token)
        val uploading = chunk?.state == CollectionChunkState.UPLOADING && !candidate.cancelRequested
        chunk?.takeIf { it.state in waiting || uploading }
    }
    val operation =
        registry.operations.value.values.firstOrNull { candidate ->
            candidate.groupIdHex == group.groupIdHex && discarded(candidate) != null
        }
    var skipped = false
    if (operation != null) {
        registry.update(operation.id) { current ->
            val chunk = discarded(current)
            skipped = chunk != null
            if (chunk == null) current else current.skipItems(chunk.itemIds.toSet(), registry.now())
        }
    }
    return skipped
}

/**
 * Recovers an evicted upload for a user-visible collection. Paused collections keep the failed row and show
 * their interrupted progress, and standalone sends keep their ordinary reattach path.
 */
private suspend fun ConversationController.recoverCollectionRetry(
    account: String,
    key: String,
    failed: TimelineMessage,
): Boolean {
    val registry = appState.attachmentCollections
    val groupId = group.groupIdHex
    val token = failed.record.messageIdHex
    val operation =
        if (retainedMediaUploads.get(key) == null) {
            registry.operations.value.values.firstOrNull {
                !it.cleanupOnly &&
                    it.accountRef == account &&
                    it.groupIdHex == groupId &&
                    it.unsentChunk(token) != null
            }
        } else {
            null
        } ?: return false
    var interrupted: AttachmentCollectionOperation? = null
    cancelOptimisticSendResult(failed.record, optimisticKeyOverride = key) {
        if (optimisticMessages[key]?.status != MessageStatus.Failed) {
            false
        } else {
            var replanned = false
            registry.update(operation.id) { current ->
                val open = !current.cleanupOnly && !current.cancelRequested
                val chunk = current.chunks.firstOrNull { open && !it.state.isSettled && it.clientToken == token }
                when {
                    chunk == null -> current
                    current.paused -> {
                        interrupted = current
                        current
                    }
                    else -> {
                        replanned = true
                        current.replanned(chunk.id, registry.now())
                    }
                }
            }
            replanned
        }
    }
    interrupted?.let { paused ->
        appState.presentConversationTransient(
            account,
            groupId,
            AppText.Resource(R.string.attachment_collection_paused, listOf(paused.published, paused.total)),
            kind = TransientNoticeKind.Information,
        )
    }
    // A competing action can take ownership while the lock is contended. Its result owns the row now.
    return true
}

/**
 * Flips a failed text send [current] back to Pending under its existing key and client token [tempId], with
 * [refreshedRecord] at [order], and re-bumps its chat-list row like a new send.
 */
internal fun ConversationController.markFailedTextSendPending(
    key: String,
    tempId: String,
    current: TimelineMessage,
    refreshedRecord: AppMessageRecordFfi,
    order: ULong,
) {
    discardedDuringRetry.remove(key)
    optimisticSendPhases[key] = OptimisticSendPhase.PRE_ACCEPTANCE
    optimisticMessages[key] =
        current.copy(
            record = refreshedRecord,
            status = MessageStatus.Pending,
            timelineOrder = order,
        )
    messageById[tempId] = refreshedRecord
    publishTimelineFromIndexes()
    appState
        .boundChats(conversationAccountRef)
        ?.applyOptimisticSentPreview(
            group.groupIdHex,
            retryPreview(tempId, refreshedRecord),
        )
}

/**
 * Settles a retried text send that MDK already committed as [committedProjection] without publishing it again:
 * the optimistic row hands its display position, retention and chat-list preview to the projected row.
 */
internal fun ConversationController.settleRetryFromCommittedProjection(
    key: String,
    tempId: String,
    committedProjection: TimelineMessageRecordFfi,
) {
    optimisticSendPhases[key] = OptimisticSendPhase.ACCEPTED_PENDING
    preserveOptimisticDisplayPosition(committedProjection.messageIdHex, tempId)
    completeDurableAcceptance(key)
    transferRetentionAtSend(tempId, committedProjection.messageIdHex)
    appState
        .boundChats(conversationAccountRef)
        ?.commitOptimisticSentPreview(
            groupIdHex = group.groupIdHex,
            optimisticMessageIdHex = tempId,
            confirmedMessageIdHex = committedProjection.messageIdHex,
        )
    optimisticMessages.remove(key)
    messageById.remove(tempId)
    if (tempId != committedProjection.messageIdHex) {
        readAnchoredAtSeconds.remove(tempId)
    }
    val projectedRecord = upsertProjectedRecord(committedProjection)
    handoffPendingMessageEdit(tempId, committedProjection.messageIdHex, ready = true)
    invalidatedProjectionIdsMatchingMessage(timelineRecords, projectedRecord)
        .forEach(::removeProjectedRecord)
    if (discardedDuringRetry.remove(key)) {
        publishTimelineFromIndexes()
        optimisticSendPhases.remove(key)
        trimCancelledSendTombstones()
        return
    }
    publishTimelineFromIndexes()
    optimisticSendPhases.remove(key)
}
