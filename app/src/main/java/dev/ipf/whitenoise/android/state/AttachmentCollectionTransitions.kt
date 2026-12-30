package dev.ipf.whitenoise.android.state

/**
 * Moves one chunk and its unsettled items to [chunkState] and [itemState]. A settled chunk keeps its state,
 * except that acceptance always wins: MDK may accept a chunk whose cancellation came too late, and that chunk
 * is sent, not cancelled. An item skipped during preparation was never part of the sent message, so even
 * acceptance leaves it skipped. Published items never move again and progress never runs backwards.
 */
internal fun AttachmentCollectionOperation.withChunkState(
    chunkId: String,
    chunkState: CollectionChunkState,
    itemState: CollectionItemState,
    nowMs: Long,
): AttachmentCollectionOperation {
    val accepting = chunkState == CollectionChunkState.ACCEPTED
    val chunk =
        chunks
            .firstOrNull { it.id == chunkId }
            ?.takeUnless { it.state == CollectionChunkState.ACCEPTED || (it.state.isSettled && !accepting) }
            ?: return this
    val ids = chunk.itemIds.toSet()
    return copy(
        liveCaption = liveCaption.takeUnless { accepting && chunk.carriesCaption },
        chunks = chunks.map { if (it.id == chunkId) it.copy(state = chunkState) else it },
        items =
            items.map { item ->
                val final = item.state == CollectionItemState.PUBLISHED || item.state == CollectionItemState.SKIPPED
                val movable = !final && (accepting || !item.state.isSettled)
                if (item.id in ids && movable) item.copy(state = itemState) else item
            },
        updatedAtMs = nowMs,
    )
}

/** Records the send token before upload, or clears it after the associated send was withdrawn. */
internal fun AttachmentCollectionOperation.withChunkToken(
    chunkId: String,
    token: String?,
    nowMs: Long,
): AttachmentCollectionOperation =
    copy(
        chunks = chunks.map { if (it.id == chunkId && !it.state.isSettled) it.copy(clientToken = token) else it },
        updatedAtMs = nowMs,
    )

/**
 * Settles items that will not be sent: [itemIds] become skipped, and a chunk left with nothing to send is
 * skipped with them. Used for unreadable picks and for the items of a failed chunk the user removed. A caption
 * whose chunk is skipped moves to the next chunk without a message, so it is still sent and the draft still clears.
 */
internal fun AttachmentCollectionOperation.skipItems(
    itemIds: Set<String>,
    nowMs: Long,
): AttachmentCollectionOperation {
    val skipped =
        items.map { item ->
            if (item.id in itemIds && !item.state.isSettled) item.copy(state = CollectionItemState.SKIPPED) else item
        }
    val stateById = skipped.associate { it.id to it.state }
    return copy(
        items = skipped,
        chunks =
            chunks
                .map { chunk ->
                    val allSkipped = chunk.itemIds.all { stateById[it] == CollectionItemState.SKIPPED }
                    val skip = !chunk.state.isSettled && allSkipped
                    if (skip) chunk.copy(state = CollectionChunkState.SKIPPED) else chunk
                }.withCaptionHandedOff(),
        updatedAtMs = nowMs,
    )
}

/**
 * Moves the caption off a skipped chunk onto the first chunk that waits without a message, if there is one. A chunk
 * that already built its message, or is building it now, did so without the caption and cannot take it as it is.
 */
private fun List<CollectionChunk>.withCaptionHandedOff(): List<CollectionChunk> {
    val owner = firstOrNull { it.carriesCaption }?.takeIf { it.state == CollectionChunkState.SKIPPED }
    val waiting = setOf(CollectionChunkState.PLANNED, CollectionChunkState.FAILED)
    val next = firstOrNull { it.state in waiting && it.clientToken == null }
    if (owner == null || next == null) return this
    return map {
        when (it.id) {
            owner.id -> it.copy(carriesCaption = false)
            next.id -> it.copy(carriesCaption = true)
            else -> it
        }
    }
}

/**
 * Cancels every chunk MDK has not accepted. A chunk still uploading stays as it is: if MDK accepts it after
 * all, [withChunkState] records it as sent; otherwise the runner settles it once its attempt ends.
 */
internal fun AttachmentCollectionOperation.cancelUnaccepted(nowMs: Long): AttachmentCollectionOperation {
    val cancelled =
        chunks.map { chunk ->
            val stoppable = !chunk.state.isSettled && chunk.state != CollectionChunkState.UPLOADING
            if (stoppable) chunk.copy(state = CollectionChunkState.CANCELLED) else chunk
        }
    val cancelledIds =
        cancelled.filter { it.state == CollectionChunkState.CANCELLED }.flatMapTo(mutableSetOf()) { it.itemIds }
    return copy(
        chunks = cancelled,
        items =
            items.map { item ->
                if (item.id in cancelledIds && !item.state.isSettled) {
                    item.copy(state = CollectionItemState.CANCELLED)
                } else {
                    item
                }
            },
        cancelRequested = true,
        paused = false,
        updatedAtMs = nowMs,
    )
}

/**
 * Returns failed chunks to the queue, every one of them or only [chunkIds], with their unsent items waiting again.
 * A chunk keeps its token: the runner then retries the message it already queued, so an upload that finished is
 * reused and nothing is sent twice. A chunk that failed before it had a message is prepared afresh.
 */
internal fun AttachmentCollectionOperation.withFailedRequeued(
    nowMs: Long,
    chunkIds: Set<String>? = null,
): AttachmentCollectionOperation =
    failedChunks
        .filter { chunkIds == null || it.id in chunkIds }
        .fold(this) { operation, chunk ->
            operation.withChunkState(chunk.id, CollectionChunkState.PLANNED, CollectionItemState.QUEUED, nowMs)
        }

/**
 * Prepares a restored operation to continue. Unreadable items are skipped and leave their chunks; a chunk
 * whose membership changed gets a new id from the next plan [generation], one whose members are intact keeps
 * its id and token, and the caption moves to the first unsent chunk if its original chunk is now empty. Resume is
 * the person asking for the rest, so chunks that had failed are queued again with the others.
 */
internal fun AttachmentCollectionOperation.resumedWithout(
    unrecoverable: Set<String>,
    generation: Int,
    nowMs: Long,
): AttachmentCollectionOperation {
    val trimmed = skipItems(unrecoverable, nowMs).withFailedRequeued(nowMs)
    val captionPending =
        trimmed.chunks.any { it.carriesCaption && !it.state.isSettled } ||
            chunks.any { it.carriesCaption && !it.state.isSettled }
    val replanned =
        trimmed.chunks.map { chunk ->
            val kept = chunk.itemIds.filterNot { it in unrecoverable }
            if (chunk.state.isSettled || kept == chunk.itemIds) {
                chunk
            } else {
                chunk.copy(id = collectionChunkId(id, generation, kept), itemIds = kept, clientToken = null)
            }
        }
    // A live message still owns the caption until the runner withdraws it under the commit lock.
    val carrier = replanned.firstOrNull { it.carriesCaption && !it.state.isSettled && it.clientToken != null }
    val captionOwner = carrier?.id ?: replanned.firstOrNull { !it.state.isSettled }?.id.takeIf { captionPending }
    return trimmed.copy(
        chunks =
            replanned.map { chunk ->
                if (chunk.state.isSettled) chunk else chunk.copy(carriesCaption = chunk.id == captionOwner)
            },
        paused = false,
        unrecoverableItemIds = emptySet(),
        updatedAtMs = nowMs,
    )
}

/**
 * Returns an unsettled chunk to planned with its token cleared, so its next attempt is a fresh MDK
 * submission: MDK never admitted the old token, or the bytes a Retry would reuse are gone.
 */
internal fun AttachmentCollectionOperation.replanned(
    chunkId: String,
    nowMs: Long,
): AttachmentCollectionOperation =
    withChunkState(chunkId, CollectionChunkState.PLANNED, CollectionItemState.QUEUED, nowMs).let { next ->
        next.copy(
            chunks =
                next.chunks.map { chunk ->
                    if (chunk.id == chunkId && !chunk.state.isSettled) chunk.copy(clientToken = null) else chunk
                },
        )
    }

/**
 * Gives [firstMovedId] and the items after it in [chunkId] a message of their own right behind it, for photos that
 * outgrew one message while they were prepared. A chunk that was already queued, or would keep nothing, stays whole.
 */
internal fun AttachmentCollectionOperation.withOverflowMoved(
    chunkId: String,
    firstMovedId: String,
    nowMs: Long,
): AttachmentCollectionOperation {
    val position = chunks.indexOfFirst { it.id == chunkId && it.clientToken == null && !it.state.isSettled }
    val split = chunks.getOrNull(position)?.itemIds?.indexOf(firstMovedId) ?: -1
    if (split <= 0) return this
    val chunk = chunks[position]
    val moved = chunk.itemIds.drop(split)
    // The index only names the timeline row, so a new one leaves every other row where it is.
    val next = CollectionChunk(collectionChunkId(id, 0, moved), chunks.maxOf { it.index } + 1, moved, false)
    val kept = chunk.copy(itemIds = chunk.itemIds.take(split))
    return copy(
        chunks = chunks.take(position) + kept + next + chunks.drop(position + 1),
        items =
            items.map { item ->
                val waits = item.id in moved && !item.state.isSettled
                if (waits) item.copy(state = CollectionItemState.QUEUED) else item
            },
        updatedAtMs = nowMs,
    )
}

/** Fails [chunkId] before anything of it was queued, naming only [failed]; its other items wait with it. */
internal fun AttachmentCollectionOperation.withFailedItems(
    chunkId: String,
    failed: Set<String>,
    nowMs: Long,
): AttachmentCollectionOperation {
    val held = withChunkState(chunkId, CollectionChunkState.FAILED, CollectionItemState.QUEUED, nowMs)
    return held.copy(
        items =
            held.items.map { item ->
                val fails = item.id in failed && !item.state.isSettled
                if (fails) item.copy(state = CollectionItemState.FAILED) else item
            },
    )
}

/**
 * Drops what failed of [chunk]. A message that never left because some of its photos could not be prepared loses only
 * those and is planned again; any other failed message is dropped whole.
 */
internal fun AttachmentCollectionOperation.withoutFailedItems(
    chunk: CollectionChunk,
    nowMs: Long,
): AttachmentCollectionOperation {
    val open = items.filter { it.id in chunk.itemIds && !it.state.isSettled }
    val failed = open.filter { it.state == CollectionItemState.FAILED }
    val partly = chunk.clientToken == null && failed.isNotEmpty() && failed.size < open.size
    return if (partly) {
        skipItems(failed.mapTo(hashSetOf()) { it.id }, nowMs).replanned(chunk.id, nowMs)
    } else {
        skipItems(chunk.itemIds.toSet(), nowMs)
    }
}
