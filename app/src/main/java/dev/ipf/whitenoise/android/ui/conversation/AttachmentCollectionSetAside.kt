package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CaptionHandover
import dev.ipf.whitenoise.android.state.CollectionChunk
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.cancelOptimisticSendResult
import dev.ipf.whitenoise.android.state.captionHandover
import dev.ipf.whitenoise.android.state.skipItems
import dev.ipf.whitenoise.android.state.withCaptionHandedOver
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.state.withFailedRequeued
import dev.ipf.whitenoise.android.state.withPreparationClaimed
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long a failure waits for the device to report a lost connection before it counts against the file. A dropped
 * link can fail the upload a moment before Android delivers the network callback.
 */
internal const val COLLECTION_CONNECTION_LOSS_SETTLE_MS = 750L

/**
 * Decides what a collection's runner does with a chunk that failed (#6519). The chunk is set aside and the next one
 * goes on, so one bad file never holds the rest. A failure that comes with a lost connection is no verdict on the
 * file: that chunk waits and is retried when the device has a route again, and no later chunk starts meanwhile.
 * Chunks set aside wait here for Retry, Skip or Cancel once nothing else is left to send.
 */
internal class CollectionSetAside(
    private val appState: WhiteNoiseAppState,
) {
    private val registry
        get() = appState.attachmentCollections

    /**
     * The plan that still owed a caption handover when that handover was refused, so one that cannot happen is asked
     * once and the send goes on. Any change to the plan, and any handover that works, makes the next one due again.
     * A handover refused because a Retry or discard changed what the plan owes leaves this empty.
     */
    private var refusedPlan: List<CollectionChunk>? = null

    /** The device reports that nothing can be uploaded right now, see `ConnectivitySignals.routeLost`. */
    val routeLost: Boolean
        get() = appState.connectivitySignals.value.routeLost

    /**
     * Skips chunks set aside whose failed message is gone without them, before the runner picks its next chunk, so
     * nothing waits on a message nobody can retry. A message the person discards skips its chunk by itself.
     */
    fun settleAbandoned(run: CollectionRun) {
        val optimistic = appState.optimisticMessages(run.accountRef, run.groupIdHex)
        val abandoned = { chunk: CollectionChunk ->
            chunk.clientToken?.let { optimistic[collectionChunkKey(it)] == null } == true
        }
        val live = registry.operations.value[run.operationId]?.takeUnless { it.paused } ?: return
        if (live.failedChunks.none(abandoned)) return
        registry.update(run.operationId) { current ->
            val gone = current.failedChunks.filter { !current.paused && abandoned(it) }
            current.skipItems(gone.flatMapTo(hashSetOf()) { it.itemIds }, registry.now())
        }
    }

    /**
     * Gives the caption to the chunk about to be sent for the first time, when the chunk that carried it has failed,
     * and tells whether a handover was due. The caller then starts over from the plan as it stands, whether the
     * caption moved or a Retry or discard of the failed message got there first. Only a run that still knows the
     * caption moves it, see [captionHandover].
     */
    private suspend fun passCaptionOn(
        run: CollectionRun,
        controller: ConversationController,
    ): Boolean {
        val live = registry.operations.value[run.operationId]?.takeUnless { it.paused || it.cancelRequested }
        val handover = live?.let { run.owedHandover(it, refusedPlan) }
        if (live == null || handover == null) return false
        refusedPlan = controller.handCaptionOver(live.id, handover)
        return true
    }

    /**
     * Claims [chunkId] for preparation and returns the plan and the chunk to send, both as they stand now. A caption
     * handover that is due happens first, see [passCaptionOn]. Returns null after a handover, and when the chunk is no
     * longer the one to send, and the caller starts over. A chunk is therefore never built from a plan read before
     * the runner last waited.
     */
    suspend fun claimPreparation(
        run: CollectionRun,
        controller: ConversationController,
        chunkId: String,
    ): Pair<AttachmentCollectionOperation, CollectionChunk>? {
        if (passCaptionOn(run, controller)) return null
        var claimed = false
        val plan =
            registry.update(run.operationId) { current ->
                val owed = run.owedHandover(current, refusedPlan)
                val next = if (owed == null) current.withPreparationClaimed(chunkId, registry.now()) else null
                claimed = next != null
                next ?: current
            }
        val chunk = plan?.chunks?.firstOrNull { it.id == chunkId && claimed }
        return if (plan != null && chunk != null) plan to chunk else null
    }

    /**
     * Waits while a message of this send other than [chunk]'s is uploading, and tells whether it waited. A Retry
     * tapped while the send was paused uploads by itself, and a Resume that follows must not start a second upload
     * beside it. The caller starts over from the plan as it stands afterwards.
     */
    suspend fun awaitOtherUpload(
        run: CollectionRun,
        chunk: CollectionChunk,
    ): Boolean {
        val optimistic = appState.optimisticMessages(run.accountRef, run.groupIdHex)
        val uploading = { optimistic.filterValues { it.status == MessageStatus.Pending }.keys.toHashSet() }
        // A chunk still uploading is only followed. One that waits, or whose preparation was interrupted, starts one.
        val starts = chunk.state != CollectionChunkState.UPLOADING
        val waits = starts && registry.operations.value[run.operationId].uploadsBeside(chunk.id, uploading())
        if (waits) {
            combine(snapshotFlow(uploading), registry.operations.map { it[run.operationId] }) { keys, operation ->
                operation.uploadsBeside(chunk.id, keys)
            }.first { busy -> !busy }
        }
        return waits
    }

    /**
     * Waits until the message queued for [chunkId] is accepted, removed or fails, then settles the chunk. A removed
     * message was discarded, so its items are skipped. A failed one is set aside, or waits for the connection.
     */
    suspend fun awaitQueuedOutcome(
        run: CollectionRun,
        chunkId: String,
        key: String,
    ) {
        val optimistic = appState.optimisticMessages(run.accountRef, run.groupIdHex)
        val (status, operation) =
            combine(
                snapshotFlow { optimistic[key]?.status },
                registry.operations.map { it[run.operationId] },
            ) { status, operation -> status to operation }.first { (status, operation) ->
                operation?.sends(chunkId, key) != true || status == null || status == MessageStatus.Failed
            }
        if (operation?.sends(chunkId, key) != true) return
        if (status == MessageStatus.Failed) settleFailed(run, chunkId, key) else settleRemoved(run, chunkId, key)
    }

    /** A removed row can reach the watcher before the replacement token. Settle only the live owner. */
    private fun settleRemoved(
        run: CollectionRun,
        chunkId: String,
        key: String,
    ) {
        val optimistic = appState.optimisticMessages(run.accountRef, run.groupIdHex)
        registry.update(run.operationId) { current ->
            val removed = current.nextChunk?.itemIds.orEmpty()
            if (current.sends(chunkId, key) && optimistic[key] == null) {
                current.skipItems(removed.toSet(), registry.now())
            } else {
                current
            }
        }
    }

    /**
     * Takes a failed message's chunk out of the runner's way. After Cancel it is cancelled. When the connection was
     * lost it goes back to waiting with its token, so the same message is retried once a route returns. Otherwise it
     * is set aside as failed and the next chunk goes on.
     */
    private suspend fun settleFailed(
        run: CollectionRun,
        chunkId: String,
        key: String,
    ) {
        val cancelled = registry.operations.value[run.operationId]?.cancelRequested == true
        val lostConnection = !cancelled && connectionLost()
        val optimistic = appState.optimisticMessages(run.accountRef, run.groupIdHex)
        registry.update(run.operationId) { current ->
            val now = registry.now()
            when {
                !current.sends(chunkId, key) || optimistic[key]?.status != MessageStatus.Failed -> current
                current.cancelRequested ->
                    current.withChunkState(chunkId, CollectionChunkState.CANCELLED, CollectionItemState.CANCELLED, now)
                lostConnection ->
                    current.withChunkState(chunkId, CollectionChunkState.PLANNED, CollectionItemState.QUEUED, now)
                else -> current.withChunkState(chunkId, CollectionChunkState.FAILED, CollectionItemState.FAILED, now)
            }
        }
    }

    /** Whether a failure seen now came with a lost connection: the device reports no route, or does within a moment. */
    private suspend fun connectionLost(): Boolean {
        val signals = appState.connectivitySignals
        if (signals.value.routeLost) return true
        return withTimeoutOrNull(COLLECTION_CONNECTION_LOSS_SETTLE_MS) { signals.first { it.routeLost } } != null
    }

    /**
     * Holds [chunkId] back while the device has no route, so the files still to send wait instead of failing one
     * after another. Returns when the route is back, or the operation pauses, is cancelled, ends or moves on.
     */
    suspend fun awaitConnection(
        run: CollectionRun,
        chunkId: String,
    ) {
        combine(
            appState.connectivitySignals,
            registry.operations.map { it[run.operationId] },
        ) { signals, operation -> signals.routeLost to operation }.first { (lost, operation) ->
            !lost || operation == null || operation.paused || operation.nextChunk?.id != chunkId
        }
    }

    /**
     * Waits while every chunk still unsent has failed: until one is retried or skipped, a failed message is
     * discarded, or the operation pauses, is cancelled or ends.
     */
    suspend fun awaitDecision(run: CollectionRun) {
        val optimistic = appState.optimisticMessages(run.accountRef, run.groupIdHex)
        combine(
            snapshotFlow { optimistic.keys.toHashSet() },
            registry.operations.map { it[run.operationId] },
        ) { queued, operation -> queued to operation }.first { (queued, operation) ->
            operation == null ||
                operation.cancelRequested ||
                operation.phase != CollectionOperationPhase.BLOCKED ||
                operation.failedChunks.any { chunk ->
                    chunk.clientToken?.let { collectionChunkKey(it) !in queued } == true
                }
        }
    }

    /**
     * Retries the message [chunk] already queued, now that its turn has come: the same token and, when the upload had
     * finished, the same upload. Returns when that attempt ends. A message someone already retried is only followed.
     */
    suspend fun retryQueued(
        run: CollectionRun,
        chunk: CollectionChunk,
        queued: TimelineMessage,
        controller: ConversationController,
    ) {
        var claimed = false
        registry.update(run.operationId) { current ->
            val live = current.nextChunk?.takeIf { it.id == chunk.id && it.clientToken == chunk.clientToken }
            if (live == null || current.paused || current.cancelRequested) {
                current
            } else {
                claimed = true
                val now = registry.now()
                current.withChunkState(chunk.id, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, now)
            }
        }
        if (claimed && queued.status == MessageStatus.Failed) controller.retryFailedSend(queued)
    }
}

/**
 * The caption handover [operation] owes before its next chunk is sent. None for a run that no longer knows the
 * caption, and none on [refusedPlan], the plan a handover was just refused on.
 */
private fun CollectionRun.owedHandover(
    operation: AttachmentCollectionOperation,
    refusedPlan: List<CollectionChunk>?,
): CaptionHandover? {
    val due = !caption.isNullOrBlank() && operation.chunks != refusedPlan
    return operation.captionHandover?.takeIf { due }
}

/**
 * Whether a message of this running send other than [chunkId]'s is among [uploading], the keys of the messages being
 * sent right now. A paused, cancelled or ended send holds nobody back.
 */
private fun AttachmentCollectionOperation?.uploadsBeside(
    chunkId: String,
    uploading: Set<String>,
): Boolean {
    val live = this?.takeUnless { it.paused || it.cancelRequested } ?: return false
    val others = live.chunks.filter { it.id != chunkId && !it.state.isSettled }
    return others.any { other -> other.clientToken?.let(::collectionChunkKey) in uploading }
}

/** Whether the runner is still on [chunkId] with the message [key], and not paused. */
private fun AttachmentCollectionOperation.sends(
    chunkId: String,
    key: String,
): Boolean {
    val chunk = nextChunk
    return !paused && chunk?.id == chunkId && chunk.clientToken?.let(::collectionChunkKey) == key
}

/**
 * Moves the caption from a chunk that failed to the chunk about to be sent, so the caption goes once, with the next
 * file that is sent. The failed message that held the caption is withdrawn under the commit lock in the same step,
 * and its chunk is prepared afresh, without the caption, when it is retried. Returns null when the caption moved,
 * and also when a Retry or discard overtook the move, so that the plan now owes another handover or none. Otherwise
 * returns the plan that still owes this handover although it was refused, as it stood at the refusal, so the caller
 * does not ask for the same one again on the same plan.
 */
internal suspend fun ConversationController.handCaptionOver(
    operationId: String,
    handover: CaptionHandover,
): List<CollectionChunk>? {
    val registry = appState.attachmentCollections
    var moved = false
    var refusedOn: AttachmentCollectionOperation? = null
    val move = {
        registry.update(operationId) { current ->
            moved = current.captionHandover == handover && !current.cancelRequested && !current.paused
            refusedOn = current.takeUnless { moved }
            if (moved) current.withCaptionHandedOver(handover, registry.now()) else current
        }
        moved
    }
    val key = handover.from.clientToken?.let(::collectionChunkKey)
    val queued = key?.let { optimisticMessages[it] }
    when {
        key == null -> move()
        queued?.status == MessageStatus.Failed ->
            // A Retry can overtake this while it waits for the lock, so nothing is stopped before the move is sure.
            cancelOptimisticSendResult(queued.record, optimisticKeyOverride = key, stopTransferAtOnce = false) {
                optimisticMessages[key]?.status == MessageStatus.Failed && move()
            }
        else -> Unit
    }
    val refused = refusedOn ?: registry.operations.value[operationId]
    val stillOwed = !moved && refused?.captionHandover == handover
    return refused?.chunks?.takeIf { stillOwed }
}

/** Queues every failed chunk of [operationId] again, so one action retries all the files that failed. */
internal fun ConversationController.retryFailedCollectionChunks(operationId: String) {
    val registry = appState.attachmentCollections
    registry.update(operationId) { current ->
        if (current.cancelRequested || current.paused) current else current.withFailedRequeued(registry.now())
    }
}

/** Skips every failed chunk of [operationId], which ends the send once nothing else is left. */
internal suspend fun ConversationController.skipFailedCollectionChunks(operationId: String) {
    val failed =
        appState.attachmentCollections.operations.value[operationId]
            ?.failedChunks
            .orEmpty()
    failed.forEach { skipCollectionChunk(operationId, it.id) }
}
