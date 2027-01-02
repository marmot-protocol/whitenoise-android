package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.canHandOverCaption

/**
 * Retries a failed media send [current] through the shared upload path. A collection can prepare its chunk
 * from the original selection after the bounded retry cache evicts the failed upload. A message its collection
 * set aside is retried by that collection's runner, one message at a time.
 */
internal suspend fun ConversationController.retryFailedMediaSend(
    account: String,
    key: String,
    current: TimelineMessage,
    claimedCollectionId: String?,
) {
    val registry = appState.attachmentCollections
    val mediaTempId = current.record.messageIdHex
    val collectionChunk = current.presentationId.startsWith(COLLECTION_CHUNK_PRESENTATION_PREFIX)
    if (claimedCollectionId == null && requeueSetAsideChunk(account, current)) return
    if (!registry.canSendChunk(account, group.groupIdHex, mediaTempId, requireOwner = collectionChunk)) return
    if (optimisticMessages[key] !== current || !mediaUploadSessionStillCurrent(account)) return
    if (claimedCollectionId != null) {
        val owner = registry.operations.value[claimedCollectionId]
        if (owner?.ownsRetry(account, group.groupIdHex, mediaTempId) != true) return
    }
    if (recoverCollectionRetry(account, key, current)) return
    retainedMediaUploads.get(key)?.dictatedCaption?.beginRetry()
    val mediaOrder = retriedTimelineOrder(current.timelineOrder) { nextOptimisticTimelineOrder() }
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
 * Hands a Retry on a failed message to the collection that holds its chunk, and tells whether the caller has nothing
 * left to do. The collection's runner sends one message at a time and retries this one when its turn comes, so a
 * second tap while it waits changes nothing. A paused collection has no runner: its chunk goes back to waiting with
 * its message and the paused notice shows, and Resume sends it. No Retry uploads beside the runner.
 */
private suspend fun ConversationController.requeueSetAsideChunk(
    account: String,
    failed: TimelineMessage,
): Boolean {
    val registry = appState.attachmentCollections
    val token = failed.record.messageIdHex
    // A failed bubble is actionable while the runner is still checking for a lost connection.
    val waiting = setOf(CollectionChunkState.FAILED, CollectionChunkState.PLANNED, CollectionChunkState.UPLOADING)
    val operation =
        registry.operations.value.values.firstOrNull { candidate ->
            !candidate.cleanupOnly &&
                candidate.accountRef == account &&
                candidate.groupIdHex == group.groupIdHex &&
                candidate.unsentChunk(token) != null
        } ?: return false
    var paused: AttachmentCollectionOperation? = null
    registry.cancellations.afterRecording<Unit>(operation.id) {
        if (optimisticMessages[failed.id] !== failed || !mediaUploadSessionStillCurrent(account)) return@afterRecording
        registry.update(operation.id) { current ->
            val chunk = current.unsentChunk(token) ?: return@update current
            if (current.cancelRequested || (!current.paused && chunk.state !in waiting)) return@update current
            if (current.paused && collectionResumeInProgress(current.id)) return@update current
            paused = current.takeIf { it.paused }
            val now = registry.now()
            current.withChunkState(chunk.id, CollectionChunkState.PLANNED, CollectionItemState.QUEUED, now)
        }
    }
    paused?.let { held ->
        val notice = AppText.Resource(R.string.attachment_collection_paused, listOf(held.published, held.total))
        appState.presentConversationTransient(account, held.groupIdHex, notice, kind = TransientNoticeKind.Information)
    }
    // A competing cancellation or withdrawal must never turn a collection Retry into a standalone upload.
    return true
}

/** The runner may bypass the queue only for its own live, claimed upload. */
private fun AttachmentCollectionOperation.ownsRetry(
    account: String,
    group: String,
    token: String,
): Boolean {
    val chunk = nextChunk
    return accountRef == account &&
        groupIdHex == group &&
        !paused &&
        !cancelRequested &&
        chunk?.state == CollectionChunkState.UPLOADING &&
        chunk.clientToken == token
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
        chunk?.takeIf { !it.admissionUnresolved && (it.state in waiting || uploading || candidate.cancelRequested) }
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
            when {
                chunk == null -> current
                current.cancelRequested ->
                    current.withChunkState(
                        chunk.id,
                        CollectionChunkState.CANCELLED,
                        CollectionItemState.CANCELLED,
                        registry.now(),
                    )
                else -> current.skipItems(chunk.itemIds.toSet(), registry.now())
            }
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
    if (!canHandOverCaption(operation.id, failed)) return true
    val interrupted = replanEvictedCollectionRetry(account, operation.id, failed)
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

/** Waits outside the commit lock if durable Cancel is still deciding which action owns the token. */
private suspend fun ConversationController.replanEvictedCollectionRetry(
    account: String,
    operationId: String,
    failed: TimelineMessage,
): AttachmentCollectionOperation? {
    val registry = appState.attachmentCollections
    val key = failed.id
    val token = failed.record.messageIdHex
    var interrupted: AttachmentCollectionOperation? = null
    val stillOwnsRetry = { optimisticMessages[key] === failed && mediaUploadSessionStillCurrent(account) }
    do {
        registry.cancellations.awaitRecording(operationId)
        if (!stillOwnsRetry()) break
        var waitForCancel = false
        cancelOptimisticSendResult(failed.record, optimisticKeyOverride = key, stopTransferAtOnce = false) {
            if (!stillOwnsRetry()) {
                false
            } else {
                var replanned = false
                registry.update(operationId) { current ->
                    waitForCancel = registry.cancellations.isRecording(operationId)
                    val chunk = current.unsentChunk(token) ?: return@update current
                    when {
                        waitForCancel || current.cleanupOnly || current.cancelRequested -> current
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
        // Waiting inside the group lock would delay the Cancel withdrawal, which also takes it.
    } while (waitForCancel)
    return interrupted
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
