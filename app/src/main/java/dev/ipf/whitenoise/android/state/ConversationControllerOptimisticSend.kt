package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceLayer
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceResult
import dev.ipf.whitenoise.android.diagnostics.PerformanceSendStage
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrace
import dev.ipf.whitenoise.android.ui.conversation.canDeleteCaptionCarrier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Removes one optimistic send and all Android-owned presentation state.
 * The phase entry is deliberately retained while cancellation is in
 * flight so a late parser/upload/retry continuation cannot enter MDK.
 */
internal fun ConversationController.removeCancelledOptimisticSend(
    optimisticKey: String,
    tempId: String,
) {
    if (optimisticSendPhases[optimisticKey] == OptimisticSendPhase.CANCELLED) skipPausedPhotos(tempId)
    discardOptimisticSend(optimisticKey, tempId, OptimisticSendDiscard.CANCELLED)
    noteMessagesGone(setOf(tempId))
}

/**
 * Drops one optimistic send from Android presentation state. [discard]
 * names the intended differences between cancellation, abandonment and
 * the in-flight discard paths; traces, host attempts, membership and
 * tombstones stay with each caller.
 */
internal fun ConversationController.discardOptimisticSend(
    optimisticKey: String,
    tempId: String,
    discard: OptimisticSendDiscard,
) {
    if (discard.releasesEditsAndFailureNotice) {
        pendingMessageEditHandoff.abandon(pendingEditKey(tempId))
        optimisticEdits.remove(tempId)
    }
    val row = optimisticMessages.remove(optimisticKey)
    durableAcceptanceCallbacks.remove(optimisticKey)
    messageById.remove(tempId)
    readAnchoredAtSeconds.remove(tempId)
    retentionAtSendByMessageId.remove(tempId)
    withdrawRefusedReply(tempId)
    val discarded = retainedMediaUploads.get(optimisticKey)
    val ownedDraftAttachments = discarded != null && discarded.draftAttachmentIds.isNotEmpty()
    retainedMediaUploads.remove(optimisticKey)
    // The upload budget may have evicted the upload already, but its row still says that it carried attachments.
    val rowTags = row?.record?.tags.orEmpty()
    val carriedMedia = rowTags.any { it.values.firstOrNull() == "_media_pending" }
    if (discarded != null || carriedMedia) removeWithdrawnSendCopies(tempId)
    activeUploadKeys.remove(optimisticKey)
    // The draft still holds what a discarded send was built from, so the shelf it was hidden from reads it again.
    if (ownedDraftAttachments) recordStoredDraftConsumption()
    if (discard.rollsBackPreview) {
        retentionAtSendByMessageId.remove(tempId)
        rollbackOptimisticChatListPreview(tempId)
    }
    if (discard.removesPhase) optimisticSendPhases.remove(optimisticKey)
    when (discard.diagnostic) {
        DiscardedSendDiagnostic.FORGET -> appState.pendingSendDiagnostics.forget(tempId)
        DiscardedSendDiagnostic.COMPLETE_DROPPED ->
            appState.pendingSendDiagnostics.complete(
                tempId,
                PerformancePhase.SEND_COMPLETE,
                PerformanceResult.DROPPED,
            )
        DiscardedSendDiagnostic.LEAVE_TRACKED -> Unit
    }
    if (discard.releasesEditsAndFailureNotice) {
        appState.dismissSendFailureNotice(sendFailureAttempt(optimisticKey))
    }
    publishTimelineFromIndexes()
}

/** Deletes the copies of a dropped send's attachments that another app received, as deleting a message does. */
private fun ConversationController.removeWithdrawnSendCopies(tempId: String) {
    val account = conversationAccountRef ?: return
    appState.mutationsScope.launchDeletedMessageCleanup {
        appState.purgeRemovedMessagePlayback(account, group.groupIdHex, setOf(tempId))
    }
}

/** Clears optimistic tracking and superseded temporary read/retention anchors once a send reconciles. */
internal fun ConversationController.retireReconciledOptimistic(
    optimisticKey: String,
    optimisticId: String,
    projectedMessageId: String,
) {
    optimisticMessages.remove(optimisticKey)
    optimisticSendPhases.remove(optimisticKey)
    messageById.remove(optimisticId)
    if (optimisticId != projectedMessageId) {
        readAnchoredAtSeconds.remove(optimisticId)
        retentionAtSendByMessageId.remove(optimisticId)
    }
}

/** Resolves a projected row to its local optimistic send token, if still retained. */
internal fun ConversationController.optimisticSendKey(message: AppMessageRecordFfi): String? {
    val directKey = "msg:${message.messageIdHex}"
    if (directKey in optimisticMessages || directKey in optimisticSendPhases) return directKey
    return optimisticMessages.entries.firstOrNull { (_, item) -> item.record == message }?.key
}

/** A refused Delete must not leave a cancellation request for the failed file's next Retry. */
private fun ConversationController.stopActiveTransfer(
    key: String,
    stopTransferAtOnce: Boolean,
) {
    if (stopTransferAtOnce && optimisticMessages[key]?.status != MessageStatus.Failed) {
        retainedMediaUploads.get(key)?.requestTransferCancel()
    }
}

/**
 * Competes with native admission under the group commit lock. Cancelling
 * before admission removes the optimistic row and wakes its sleeping retry.
 * [beforeWithdrawal] lets an owning collection replace its recorded token in the same transaction.
 * Once native owns the send, the canonical pending row remains intact. Withdrawing a collection chunk's
 * message returns once the journal has written what that did to the chunk, so a restart does not bring it back.
 * That includes a message the stopped upload removed by itself before this call got the lock. A write the journal
 * could not make is not waited for again, see [skipDiscardedCollectionChunk].
 * [stopTransferAtOnce] is the person's Cancel, which stops a running upload before the lock is taken. A caller
 * whose [beforeWithdrawal] may still refuse passes false, so a refused withdrawal leaves the upload as it was
 * and a later Retry of the same send is not taken for cancelled.
 */
@Suppress("ReturnCount") // Distinct unavailable-account/key exits precede the single lock-arbitrated result.
internal suspend fun ConversationController.cancelOptimisticSendResult(
    message: AppMessageRecordFfi,
    optimisticKeyOverride: String? = null,
    stopTransferAtOnce: Boolean = true,
    capturedTarget: CollectionDiscardTarget? = null,
    beforeWithdrawal: () -> Boolean = { true },
): Result<Unit> {
    val account =
        conversationAccountRef
            ?: return Result.failure(IllegalStateException("Conversation account unavailable"))
    val optimisticKey =
        optimisticKeyOverride
            ?: optimisticSendKey(message)
            ?: return Result.failure(IllegalStateException("Message is no longer locally cancellable"))
    // Waiting for the lock here would queue behind the send itself, and withdraw it only after it went out.
    if (optimisticSendPhases[optimisticKey] == OptimisticSendPhase.WAITING) {
        return withdrawUnadmittedSend(optimisticKey, message.messageIdHex, beforeWithdrawal)
    }
    val token = message.messageIdHex
    val target = capturedTarget ?: appState.attachmentCollections.discards.capture(account, group.groupIdHex, token)
    // Uploads run outside the commit lock, so this never waits for one. A running file transfer is stopped too.
    stopActiveTransfer(optimisticKey, stopTransferAtOnce)
    val result =
        appState.withGroupCommitLock(account, group.groupIdHex) {
            val phase = optimisticSendPhases[optimisticKey]
            when {
                // The upload this Cancel stopped ended first and removed the message, see [settleStoppedTransfer].
                // Its file is skipped all the same, so no path leaves it for a paused send's Resume.
                phase == OptimisticSendPhase.CANCELLED -> {
                    settleCancelledDelete(token, target, stopTransferAtOnce, beforeWithdrawal)
                }
                stopTransferAtOnce && !canDeleteCaptionCarrier(target, optimisticKey) ->
                    Result.failure(IllegalStateException("Cannot withdraw an unconfirmed caption"))
                optimisticMessages[optimisticKey]?.status == MessageStatus.Failed || phase?.cancellable == true ->
                    withdrawUnadmittedSend(optimisticKey, message.messageIdHex, beforeWithdrawal)
                else -> Result.failure(IllegalStateException("Message is already owned by MarmotKit"))
            }
        }
    if (target != null && result.isSuccess) withContext(Dispatchers.IO) { awaitAttachmentCollectionJournal() }
    return result
}

/** A handover can withdraw the old row before Delete gets the lock. Only the user's Delete follows the file. */
private fun ConversationController.settleCancelledDelete(
    token: String,
    target: CollectionDiscardTarget?,
    userRequested: Boolean,
    beforeWithdrawal: () -> Boolean,
): Result<Unit> {
    if (userRequested && !beforeWithdrawal()) return Result.failure(IllegalStateException("Send ownership changed"))
    val skipped = skipDiscardedCollectionChunk(token)
    return if (skipped || !userRequested || target == null) {
        Result.success(Unit)
    } else {
        appState.attachmentCollections.skipWithdrawnChunk(target)
    }
}

/**
 * Settles the send [optimisticKey] whose upload the person's Cancel stopped before admission: its message goes as
 * cancelled, and a collection chunk that still names [tempId] is skipped in the same step. The Cancel that stopped
 * the upload may still be waiting for the commit lock, and until it has it nothing else may find the file unsent
 * and without a message, as a Resume would, and queue it again.
 */
internal fun ConversationController.settleStoppedTransfer(
    optimisticKey: String,
    tempId: String,
) {
    optimisticSendPhases[optimisticKey] = OptimisticSendPhase.CANCELLED
    optimisticCancellationGeneration.value += 1
    discardedDuringRetry.remove(optimisticKey)
    skipDiscardedCollectionChunk(tempId)
    removeCancelledOptimisticSend(optimisticKey, tempId)
    trimCancelledSendTombstones()
}

/** Takes back a send MDK does not hold and removes its row. A send still in flight then ends as cancelled. */
private fun ConversationController.withdrawUnadmittedSend(
    optimisticKey: String,
    messageId: String,
    beforeWithdrawal: () -> Boolean,
): Result<Unit> {
    if (!beforeWithdrawal()) return Result.failure(IllegalStateException("Send ownership changed"))
    val current = optimisticMessages[optimisticKey]
    val inFlight = current?.status == MessageStatus.Pending
    optimisticSendPhases[optimisticKey] = OptimisticSendPhase.CANCELLED
    optimisticCancellationGeneration.value += 1
    if (inFlight) discardedDuringRetry.add(optimisticKey)
    val token = current?.record?.messageIdHex ?: messageId
    removeCancelledOptimisticSend(optimisticKey, token)
    skipDiscardedCollectionChunk(token)
    if (!inFlight) trimCancelledSendTombstones()
    return Result.success(Unit)
}

/**
 * Runs [block] until it finishes or the send [optimisticKey] is cancelled. A cancel stops [block] at
 * once, so a slow artwork lookup never holds the text order for later sends, and ends the send with
 * [OptimisticSendCancelledException], so it can never publish.
 */
internal suspend fun <T> ConversationController.untilSendCancelled(
    optimisticKey: String,
    block: suspend () -> T,
): T =
    coroutineScope {
        // A lookup that never suspends finishes here without yielding the send to anything else.
        val work = async(start = CoroutineStart.UNDISPATCHED) { block() }
        if (work.isCompleted) return@coroutineScope work.await()
        val watcher =
            launch(start = CoroutineStart.UNDISPATCHED) {
                optimisticCancellationGeneration.first {
                    optimisticSendPhases[optimisticKey] == OptimisticSendPhase.CANCELLED
                }
                work.cancel()
            }
        try {
            work.await()
        } catch (cancel: CancellationException) {
            requireOptimisticSendNotCancelled(optimisticKey)
            throw cancel
        } finally {
            watcher.cancel()
        }
    }

internal fun ConversationController.requireOptimisticSendNotCancelled(optimisticKey: String) {
    if (optimisticSendPhases[optimisticKey] == OptimisticSendPhase.CANCELLED) {
        throw OptimisticSendCancelledException()
    }
}

/**
 * Records that MDK admitted [optimisticKey]'s send, as pending or settled. Its message owns the send's upload from now
 * on, so removing the send gives none of the upload's staging back.
 */
internal fun ConversationController.recordOptimisticSendAcceptance(
    optimisticKey: String,
    summary: dev.ipf.marmotkit.SendSummaryFfi,
) {
    retainedMediaUploads.get(optimisticKey)?.markUploadAdmitted()
    optimisticSendPhases[optimisticKey] =
        if (summary.acceptDisposition == SendAcceptDispositionFfi.ACCEPTED_PENDING) {
            OptimisticSendPhase.ACCEPTED_PENDING
        } else {
            OptimisticSendPhase.SETTLED
        }
}

/**
 * Ends a send attempt the user cancelled before admission: the row and its presentation go, the in-flight
 * discard mark is released and the cancelled-send tombstones stay bounded.
 */
internal fun ConversationController.discardCancelledSendAttempt(
    optimisticKey: String,
    tempId: String,
) {
    discardedDuringRetry.remove(optimisticKey)
    removeCancelledOptimisticSend(optimisticKey, tempId)
    trimCancelledSendTombstones()
}

/** A coroutine cancellation of a send the user already cancelled releases its discard mark before rethrowing. */
internal fun ConversationController.retireCancelledSendTombstone(
    throwable: Throwable,
    optimisticKey: String,
) {
    if (throwable is CancellationException && optimisticSendPhases[optimisticKey] == OptimisticSendPhase.CANCELLED) {
        discardedDuringRetry.remove(optimisticKey)
        trimCancelledSendTombstones()
    }
}

/**
 * Records that a text send's publication may already have reached a relay. Its row stays Pending until an
 * authoritative projection or MDK convergence settles it; publishing again could mint a duplicate event.
 */
internal fun ConversationController.markTextDeliveryUncertain(
    optimisticKey: String,
    tempId: String,
    trace: PerformanceTrace?,
) {
    if (optimisticSendPhases[optimisticKey] == OptimisticSendPhase.PRE_ACCEPTANCE) {
        optimisticSendPhases[optimisticKey] = OptimisticSendPhase.ACCEPTANCE_UNKNOWN
    }
    sendTrace(
        trace,
        PerformancePhase.DELIVERY_UNCERTAIN,
        result = PerformanceResult.PENDING,
        layer = PerformanceLayer.TRANSPORT,
    )
    appState.pendingSendDiagnostics.update(tempId, PerformanceSendStage.DELIVERY_UNCERTAIN)
}

/** Hides this installation's unpublished projected copies of a failed send behind its Failed row. */
internal fun ConversationController.suppressUnpublishedCopiesOf(message: AppMessageRecordFfi) {
    suppressProjectedTimelineItems(
        unpublishedProjectionIdsMatchingMessage(
            timelineRecords = timelineRecords,
            message = message,
            activeAccountIdHex = conversationAccountIdHex,
        ),
    )
}

/**
 * Applies a successful text admission to the optimistic row [optimisticKey], shared by the first send and a
 * manual retry: reconciles the row with [summary], hands any pending edit to the confirmed id, records send
 * diagnostics, settles the chat-list preview once MDK published, and publishes the timeline.
 */
internal fun ConversationController.settleAcceptedTextSend(
    summary: SendSummaryFfi,
    optimisticKey: String,
    tempId: String,
    optimisticRecord: AppMessageRecordFfi,
    timelineOrder: ULong,
): SuccessfulTextSendReconciliation {
    val reconciliation =
        reconcileSuccessfulTextSend(
            summaryMessageIds = summary.messageIds,
            acceptDisposition = summary.acceptDisposition,
            optimisticKey = optimisticKey,
            tempId = tempId,
            optimisticRecord = optimisticRecord,
            optimisticMessages = optimisticMessages,
            messageById = messageById,
            projectedMessageIds = projectedMessageIds,
            timelineOrder = timelineOrder,
            acceptedPendingTextOptimisticIdsByMessageId = acceptedPendingTextOptimisticIds,
        )
    handoffPendingMessageEdit(
        tempId,
        reconciliation.confirmedId,
        ready = !reconciliation.acceptedPending && !reconciliation.awaitingEcho,
    )
    appState.pendingSendDiagnostics.alias(tempId, reconciliation.confirmedId)
    appState.pendingSendDiagnostics.recordAcceptedPending(tempId, reconciliation.acceptedPending)
    // MDK drains durable submissions and schedules convergence. A host recovery
    // call here would hold the group commit lock across network maintenance,
    // preventing the next message from even reaching durable admission.
    if (reconciliation.awaitingProjection) {
        appState.pendingSendDiagnostics.update(tempId, PerformanceSendStage.WAITING_PROJECTION)
    }
    if (!reconciliation.acceptedPending) {
        transferRetentionAtSend(tempId, reconciliation.confirmedId)
        appState
            .boundChats(conversationAccountRef)
            ?.commitOptimisticSentPreview(
                groupIdHex = group.groupIdHex,
                optimisticMessageIdHex = tempId,
                confirmedMessageIdHex = reconciliation.confirmedId,
            )
        invalidatedProjectionIdsMatchingMessage(timelineRecords, reconciliation.confirmed)
            .forEach(::removeProjectedRecord)
    }
    publishTimelineFromIndexes()
    return reconciliation
}

internal fun ConversationController.optimisticSendIsMdkOwnedOrUnknown(optimisticKey: String): Boolean =
    when (optimisticSendPhases[optimisticKey]) {
        OptimisticSendPhase.ACCEPTED_PENDING,
        OptimisticSendPhase.ACCEPTANCE_UNKNOWN,
        OptimisticSendPhase.SETTLED,
        -> true
        else -> false
    }

internal fun ConversationController.trimCancelledSendTombstones() {
    val cancelledKeys =
        optimisticSendPhases
            .asSequence()
            .filter { (key, phase) ->
                phase == OptimisticSendPhase.CANCELLED && key !in discardedDuringRetry
            }.map { (key, _) -> key }
            .toList()
    cancelledKeys
        .take((cancelledKeys.size - MAX_CANCELLED_SEND_TOMBSTONES).coerceAtLeast(0))
        .forEach(optimisticSendPhases::remove)
}

/**
 * Settles the durable-acceptance callback for [optimisticKey], and retires the send-failure
 * notice that attempt raised: once the engine owns the send, the notice is no longer true (#2666).
 */
internal fun ConversationController.completeDurableAcceptance(optimisticKey: String) {
    // A projection or bubble Retry can finish after an account switch dropped the editor callback.
    if (optimisticKey.startsWith("msg:")) appState.completeTaggedComposerDraft(optimisticKey.removePrefix("msg:"))
    durableAcceptanceCallbacks.remove(optimisticKey)?.invoke()
    appState.dismissSendFailureNotice(sendFailureAttempt(optimisticKey))
}

/** Correlation key for a notice raised by the send attempt on optimistic [key]. */
internal fun ConversationController.sendFailureAttempt(key: String) = SendFailureAttempt(conversationAccountRef, group.groupIdHex, key)

internal fun ConversationController.failOptimisticChatListPreview(optimisticMessageIdHex: String) {
    appState.boundChats(conversationAccountRef)?.failOptimisticSentPreview(group.groupIdHex, optimisticMessageIdHex)
}

/** The pending chat-list preview an outgoing send bumps its row with. */
internal fun ConversationController.sentPreview(
    tempId: String,
    plaintext: String,
    contentTokens: MarkdownDocumentFfi,
    timelineAt: ULong,
): ChatListMessagePreviewFfi =
    ChatListMessagePreviewFfi(
        retentionSeconds = null,
        retentionExpiresAt = null,
        messageIdHex = tempId,
        sender = conversationAccountIdHex ?: "",
        senderDisplayName = null,
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = 9uL,
        timelineAt = timelineAt,
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        attachmentKind = null,
        attachmentCount = 0u,
        groupSystem = null,
        deliveryState = ChatListMessageDeliveryStateFfi.PENDING,
        sticker = null,
    )

// The chat-list preview a manual retry re-applies: same optimistic id so
// the row entry flips FAILED → PENDING in place, fresh timestamp so the
// row re-bumps to the top like any new send.
internal fun ConversationController.retryPreview(
    tempId: String,
    record: AppMessageRecordFfi,
): ChatListMessagePreviewFfi = sentPreview(tempId, record.plaintext, record.contentTokens, nowSeconds())
