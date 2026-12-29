package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R

/**
 * Retries a failed media send [current] through the shared upload path. A collection can prepare its chunk
 * from the original selection after the bounded retry cache evicts the failed upload.
 */
internal suspend fun ConversationController.retryFailedMediaSend(
    account: String,
    key: String,
    current: TimelineMessage,
) {
    val registry = appState.attachmentCollections
    val mediaTempId = current.record.messageIdHex
    val collectionChunk = current.presentationId.startsWith(COLLECTION_CHUNK_PRESENTATION_PREFIX)
    if (!registry.canSendChunk(account, group.groupIdHex, mediaTempId, requireOwner = collectionChunk)) return
    if (optimisticMessages[key] !== current || !mediaUploadSessionStillCurrent(account)) return
    if (recoverCollectionRetry(account, key, current)) return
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
                    it.nextChunk?.clientToken == token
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
                val chunk =
                    current.nextChunk?.takeIf {
                        !current.cleanupOnly &&
                            !current.cancelRequested &&
                            it.clientToken == token &&
                            !registry.cancellations.isRecording(operation.id)
                    }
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
