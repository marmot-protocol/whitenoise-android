package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.flow.MutableStateFlow

/** One pre-journal collection attempt, invalidated by removal of its account or conversation. */
internal class CollectionAdmission(
    val accountRef: String,
    val groupIdHex: String,
)

/** Tracks temporary admission permits under the registry lock so deletion cannot race a new journal write. */
internal class CollectionAdmissionFence(
    private val lock: Any,
) {
    private val preparing = mutableSetOf<CollectionAdmission>()
    private val lastRemoval = mutableMapOf<Pair<String, String?>, Long>()

    /** Wake a locked recovery when its account or chat is removed, without exposing any identifiers. */
    val removalRevision = MutableStateFlow(0L)

    /** Captures the destination before staging begins. */
    fun begin(
        accountRef: String,
        groupIdHex: String,
    ): CollectionAdmission = synchronized(lock) { CollectionAdmission(accountRef, groupIdHex).also(preparing::add) }

    /** Consumes exactly the attempt named by the operation, if its destination still owns it. */
    fun accept(
        admission: CollectionAdmission,
        operation: AttachmentCollectionOperation,
    ): Boolean =
        synchronized(lock) {
            admission.accountRef == operation.accountRef &&
                admission.groupIdHex == operation.groupIdHex &&
                preparing.remove(admission)
        }

    /** Releases an absent, aborted, or already-consumed staging attempt. */
    fun release(admission: CollectionAdmission) {
        synchronized(lock) { preparing.remove(admission) }
    }

    /** Whether a collection send for [accountRef] and [groupIdHex] is still preparing before admission. */
    fun hasPending(
        accountRef: String,
        groupIdHex: String,
    ): Boolean = synchronized(lock) { preparing.any { it.accountRef == accountRef && it.groupIdHex == groupIdHex } }

    /** A successor might be removed after handover but before its id becomes known. */
    fun removedSince(
        accountRef: String,
        groups: Set<String>,
        revision: Long,
    ): Boolean =
        synchronized(lock) {
            (lastRemoval[accountRef to null] ?: 0L) > revision ||
                groups.any { (lastRemoval[accountRef to it] ?: 0L) > revision }
        }

    /** Always stop staged work, but fence off returning words only when the chat or account was removed. */
    fun invalidate(
        accountRef: String,
        groupIdHex: String? = null,
        removed: Boolean,
    ) {
        synchronized(lock) {
            if (removed) {
                val next = removalRevision.value + 1
                lastRemoval[accountRef to groupIdHex] = next
                removalRevision.value = next
            }
            preparing.removeAll { it.accountRef == accountRef && (groupIdHex == null || it.groupIdHex == groupIdHex) }
        }
    }
}

/** Release originals for matching chunks without reopening settled items or changing the runner's pause state. */
internal fun AttachmentCollectionOperation.cancelChunks(
    nowMs: Long,
    canCancel: (CollectionChunk) -> Boolean,
): AttachmentCollectionOperation {
    val cancelled =
        chunks.map { chunk ->
            val stoppable = !chunk.state.isSettled && canCancel(chunk)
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
        updatedAtMs = nowMs,
    )
}

/** An upload can still be accepted even if the operation holds no stored composer files. */
private val AttachmentCollectionOperation.hasPendingUpload: Boolean
    get() = chunks.any { !it.state.isSettled && it.clientToken != null }

/** A freeze preserves every unsent early photo. An upload already in progress can still settle. */
internal fun AttachmentCollectionOperation.onReadOnlyChat(
    retired: Boolean,
    nowMs: Long,
): AttachmentCollectionOperation {
    val canPause = sentEarly && !admitting
    return if (!retired && canPause) {
        copy(paused = true, updatedAtMs = nowMs)
    } else {
        cancelChunks(nowMs) { it.clientToken == null }
    }
}

private val resumingCollections = mutableSetOf<String>()

/** Claims the resume of [operationId]; false while another resume of it is still in progress. */
internal fun claimCollectionResume(operationId: String): Boolean {
    synchronized(resumingCollections) {
        return resumingCollections.add(operationId)
    }
}

/** A Retry must leave the paused record unchanged while Resume reconciles its tokens. */
internal fun collectionResumeInProgress(operationId: String): Boolean {
    synchronized(resumingCollections) {
        return operationId in resumingCollections
    }
}

/** Ends a resume claim once the operation is no longer paused, or the resume gave up. */
internal fun releaseCollectionResume(operationId: String) {
    synchronized(resumingCollections) { resumingCollections.remove(operationId) }
}

/** Await the previous runner before reading the state of a paused operation for Resume. */
internal suspend fun AttachmentCollectionRegistry.awaitPausedCollection(id: String): AttachmentCollectionOperation? =
    runners.withLock(id) { operations.value[id]?.takeIf { it.paused } }

/** Replan a paused photo's seed before withdrawing its row, even if pause prevented the token write. */
internal fun AttachmentCollectionRegistry.retractPausedSeed(
    operationId: String,
    chunkId: String,
    token: String,
) {
    if (operations.value[operationId]?.paused != true) return
    update(operationId) { op ->
        val seed = op.chunks.firstOrNull { it.id == chunkId && !it.state.isSettled && !it.admissionUnresolved }
        val unrecordedSeed = seed?.state == CollectionChunkState.PREPARING && seed.clientToken == null
        val ownsSeed = seed?.clientToken == token || unrecordedSeed
        if (op.paused && !op.cancelRequested && ownsSeed) op.replanned(chunkId, now()) else op
    }
}

/** Withdrawing a pending or failed bubble while paused must exclude those same photos from the next Resume. */
internal fun ConversationController.skipPausedPhotos(token: String) {
    val registry = appState.attachmentCollections
    val send =
        registry.operations.value.values.firstOrNull { op ->
            val here = op.accountRef == conversationAccountRef && op.groupIdHex == group.groupIdHex
            val pausedPhotos = op.sentEarly && op.paused && !op.cancelRequested
            here && pausedPhotos && op.chunks.any { it.clientToken == token && !it.state.isSettled }
        } ?: return
    registry.update(send.id) { current ->
        val chunk =
            current.chunks.firstOrNull { it.clientToken == token && !it.state.isSettled && !it.admissionUnresolved }
        val pausedPhotos = current.sentEarly && current.paused && !current.cancelRequested
        if (pausedPhotos && chunk != null) {
            current.skipItems(chunk.itemIds.toSet(), registry.now())
        } else {
            current
        }
    }
}

/** Retirement never restores photos. Keep only metadata for sends that can still settle. */
internal fun AttachmentCollectionJournal.discardRetiredSends(
    accountRef: String,
    groupIdHex: String,
    protectedIds: Set<String>,
) {
    read(accountRef, groupIdHex, protectedIds).forEach { operation ->
        when {
            !operation.mayNeedStoredDraftCleanup && !operation.hasPendingUpload ->
                delete(accountRef, groupIdHex, operation.id)
            operation.sentEarly -> retainSettlementMetadata(operation)
        }
    }
}
