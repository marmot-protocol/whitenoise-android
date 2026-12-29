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

    /** Caption handovers already tried, so one that could not happen is asked once and the send goes on. */
    private val handoversTried = HashSet<CaptionHandover>()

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
     * and tells whether it moved. The caller then starts over from the changed operation. Only a run that still knows
     * the caption moves it, see [captionHandover].
     */
    suspend fun passCaptionOn(
        run: CollectionRun,
        controller: ConversationController,
    ): Boolean {
        val live = registry.operations.value[run.operationId]?.takeUnless { it.paused || it.cancelRequested }
        val handover = live?.captionHandover?.takeUnless { run.caption.isNullOrBlank() }
        return handover != null && handoversTried.add(handover) && controller.handCaptionOver(live.id, handover)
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
 * and its chunk is prepared afresh, without the caption, when it is retried. Returns whether the caption moved.
 */
internal suspend fun ConversationController.handCaptionOver(
    operationId: String,
    handover: CaptionHandover,
): Boolean {
    val registry = appState.attachmentCollections
    var moved = false
    val move = {
        registry.update(operationId) { current ->
            moved = current.captionHandover == handover && !current.cancelRequested && !current.paused
            if (moved) current.withCaptionHandedOver(handover, registry.now()) else current
        }
        moved
    }
    val key = handover.from.clientToken?.let(::collectionChunkKey)
    val queued = key?.let { optimisticMessages[it] }
    when {
        key == null -> move()
        queued?.status == MessageStatus.Failed ->
            cancelOptimisticSendResult(queued.record, optimisticKeyOverride = key) {
                optimisticMessages[key]?.status == MessageStatus.Failed && move()
            }
        else -> Unit
    }
    return moved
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
