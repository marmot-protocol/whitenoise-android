package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.PrivateShareSendLease
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.AttachmentCollectionRegistry
import dev.ipf.whitenoise.android.state.CollectionChunk
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.LiveCollectionCaption
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedDraftHandling
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.cancelOptimisticSendResult
import dev.ipf.whitenoise.android.state.clearDraftAfterSuccessfulSend
import dev.ipf.whitenoise.android.state.replanned
import dev.ipf.whitenoise.android.state.retractPausedSeed
import dev.ipf.whitenoise.android.state.shouldAcceptMediaUploadForAccount
import dev.ipf.whitenoise.android.state.skipItems
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.state.withChunkToken
import dev.ipf.whitenoise.android.state.withOverflowMoved
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.releaseUnadoptedStagedSources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The state one running operation needs beyond its journaled metadata: the account session it started in,
 * the draft clear owed after chunk 1, and the bytes the composer had already prepared. None of it survives
 * the process, which is why a restored operation re-reads its items from their URIs.
 */
internal class CollectionRun(
    val operationId: String,
    val accountRef: String,
    val groupIdHex: String,
    val sessionEpoch: Long,
    val caption: String?,
    preparedImages: Map<String, PendingAttachment> = emptyMap(),
    preparedDocuments: Map<Uri, PendingAttachment> = emptyMap(),
    val draftClear: DraftSendClearToken? = null,
    private val pickScope: String? = null,
    /** PDFs the person chose to send with their metadata, for this run only; a resumed run asks again. */
    val keepPdfMetadata: Set<Uri> = emptySet(),
) {
    /**
     * The pick an item's slot id or document URI is drafted under: unchanged for a send from the composer, scoped to
     * the operation for a resumed one, so the same document staged in the composer never shares its draft.
     */
    fun pickKey(raw: String): String = pickScope?.let { collectionPickKey(it, raw) } ?: raw

    private val images = java.util.concurrent.ConcurrentHashMap(preparedImages)
    private val documents = java.util.concurrent.ConcurrentHashMap(preparedDocuments)

    /** The composer's prepared bytes for one visual item, if it had any. */
    fun preparedImage(itemId: String): PendingAttachment? = images[itemId]

    /** The composer's prepared bytes for one document URI, if it had any. */
    fun preparedDocument(uri: Uri): PendingAttachment? = documents[uri]

    /**
     * Drops the prepared bytes of a chunk once its queued send owns them, so a long operation never pins
     * every item's bytes until it ends; the controller's retained upload keeps what a Retry needs.
     */
    fun release(
        itemIds: Collection<String>,
        uris: Collection<Uri>,
    ) {
        itemIds.forEach(images::remove)
        uris.forEach(documents::remove)
    }
}

/**
 * The caption chunk keeps only the original text and draft ownership from [captionRun] for a live Resume.
 * A formatted file caption belongs to that file alone, even if its upload fails.
 */
private fun markCollectionChunk(
    controller: ConversationController,
    queued: ConversationController.QueuedAttachmentSend,
    captionRun: CollectionRun?,
) {
    val retained = controller.retainedMediaUploads.get(queued.key) ?: return
    retained.draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
    retained.collectionCaption = captionRun?.caption
    captionRun?.draftClear?.let { retained.draftSendClearToken = it }
}

/** One chunk's attachments in send order, and the items that could not be prepared or did not fit. */
internal class PreparedChunk(
    val images: List<PendingAttachment>,
    val documents: List<PendingAttachment>,
    val skipped: Set<String>,
    val reason: Int?,
    val staged: Collection<StagedUploadSource>,
    /** The first photo that was read but no longer fits, so it starts the next message; null when all fit. */
    val overflow: String?,
    val saturated: Boolean = false,
) {
    val isEmpty: Boolean
        get() = images.isEmpty() && documents.isEmpty()
}

/**
 * Sends a collection operation chunk by chunk through the composer's ordinary media path. Each chunk is
 * prepared only when its turn comes, so retained bytes never exceed one chunk, queued as one message, its MDK
 * token journaled, and only then uploaded. A failed chunk is set aside and the next one goes on, see
 * [CollectionSetAside]; acceptance by MDK, even after a late cancel, settles the chunk as sent.
 */
internal class AttachmentCollectionSender(
    private val owner: () -> ConversationMediaSender,
) {
    private val sender: ConversationMediaSender
        get() = owner()
    private val appState
        get() = sender.appState
    private val registry
        get() = appState.attachmentCollections
    private val setAside by lazy { CollectionSetAside(appState) }

    /** Drives [run] until it finishes, is paused or disappears, and releases [lease] however it ends. */
    suspend fun drive(
        run: CollectionRun,
        lease: PrivateShareSendLease?,
    ) {
        try {
            registry.runners.withLock(run.operationId) {
                while (step(run)) {
                    // Keep this runner exclusive through any suspended seed or upload.
                }
            }
        } finally {
            lease?.let { withContext(NonCancellable + Dispatchers.IO) { it.release() } }
        }
    }

    /**
     * Takes the one action the send needs now: wait on the next chunk's queued message, retry it, send the chunk,
     * hold it while the device has no route, or wait for the user once only failed chunks are left. Returns false
     * once the operation finished, paused or disappeared, or its account session ended.
     */
    private suspend fun step(run: CollectionRun): Boolean {
        registry.cancellations.awaitRecording(run.operationId)
        setAside.settleAbandoned(run)
        val operation = registry.operations.value[run.operationId]?.takeUnless { it.paused || it.isFinished }
        val chunk = operation?.nextChunk
        // With only failed chunks left, the session that started the run waits for the person and another one leaves.
        val waits = operation != null && chunk == null && sessionHolds(run)
        when {
            operation == null -> Unit
            chunk != null -> return advance(run, operation, chunk)
            waits -> setAside.awaitDecision(run)
            else -> leaveToAnotherSession(run, operation)
        }
        return waits
    }

    /** Moves [chunk] one step on. Returns false once another account or session owns the app. */
    private suspend fun advance(
        run: CollectionRun,
        operation: AttachmentCollectionOperation,
        chunk: CollectionChunk,
    ): Boolean {
        val key = chunk.clientToken?.let(::collectionChunkKey).orEmpty()
        val message = appState.optimisticMessages(run.accountRef, run.groupIdHex)[key]
        // A chunk in flight settles for its own account even after a switch, as sent or as a Failed Retry (#5666).
        // One that only waits to be retried starts nothing new once the session is gone.
        val inFlight = message != null && chunk.state != CollectionChunkState.PLANNED
        val holds = inFlight || sessionHolds(run)
        if (!holds) leaveToAnotherSession(run, operation)
        when {
            !holds -> Unit
            message != null -> followQueued(run, chunk, key, message)
            chunk.admissionUnresolved ->
                registry.update(run.operationId) { live ->
                    if (live.nextChunk?.clientToken == chunk.clientToken) live.copy(paused = true) else live
                }
            operation.cancelRequested ->
                persist(run) { op, now ->
                    op.withChunkState(chunk.id, CollectionChunkState.CANCELLED, CollectionItemState.CANCELLED, now)
                }
            chunk.clientToken != null ->
                // Its queued send left without acceptance, so the user discarded it or the session dropped it.
                registry.update(run.operationId) { it.skipItems(chunk.itemIds.toSet(), registry.now()) }
            setAside.routeLost -> setAside.awaitConnection(run, chunk.id)
            // A caption whose own chunk failed goes with this one first. The chunk is then sent from the plan as it
            // stands now, not as this step read it, so a Retry, discard, Pause or Cancel that landed meanwhile counts.
            else -> {
                val claim = setAside.claimPreparation(run, sender.controller, chunk.id)
                if (claim != null) sendChunk(run, claim.first, claim.second)
            }
        }
        return holds
    }

    /**
     * Follows the message [chunk] already queued. One waiting to be retried, after Retry or a lost connection, is
     * retried now that its turn has come and the device has a route. Any other is watched until it settles.
     */
    private suspend fun followQueued(
        run: CollectionRun,
        chunk: CollectionChunk,
        key: String,
        message: TimelineMessage,
    ) {
        val retryDue = chunk.state == CollectionChunkState.PLANNED
        when {
            !retryDue -> setAside.awaitQueuedOutcome(run, chunk.id, key)
            setAside.routeLost && message.status == MessageStatus.Failed -> setAside.awaitConnection(run, chunk.id)
            else -> setAside.retryQueued(run, chunk, message, sender.controller)
        }
    }

    /**
     * Another account or session now owns the app. Once MDK holds a chunk, or a failed message still offers its
     * Retry, the record stays for a later Resume. Before that the composer's native draft still owns everything.
     */
    private fun leaveToAnotherSession(
        run: CollectionRun,
        operation: AttachmentCollectionOperation,
    ) {
        if (operation.ownedByComposerDraft) {
            registry.discard(run.operationId)
        } else {
            registry.update(run.operationId) { it.copy(paused = true, updatedAtMs = registry.now()) }
        }
    }

    /**
     * Prepares, queues and uploads one chunk, recording its MDK token in the journal before the upload. [operation]
     * and [chunk] are the plan the chunk was claimed from, see [CollectionSetAside.claimPreparation].
     */
    @Suppress("ReturnCount") // Withdrawal, a held or empty chunk, a failed seed and an unrecorded token stop here.
    private suspend fun sendChunk(
        run: CollectionRun,
        operation: AttachmentCollectionOperation,
        chunk: CollectionChunk,
    ) {
        val prepared = prepareChunk(run, operation, chunk) ?: return
        if (!sessionHolds(run) || !registry.stillPreparing(run.operationId, chunk.id)) {
            releaseUnadoptedStagedSources(prepared.staged, emptySet())
            return
        }
        if (prepared.saturated) {
            releaseUnadoptedStagedSources(prepared.staged, emptySet())
            persist(run) { op, now ->
                op.withChunkState(chunk.id, CollectionChunkState.FAILED, CollectionItemState.FAILED, now)
            }
            return
        }
        prepared.overflow?.let { first -> persist(run) { op, now -> op.withOverflowMoved(chunk.id, first, now) } }
        if (!appState.settleUnreadPicks(operation, chunk.id, prepared.skipped, prepared.reason, prepared.staged)) return
        val current = sender
        if (prepared.isEmpty) {
            releaseUnadoptedStagedSources(prepared.staged, emptySet())
            return
        }
        val queued =
            seedPreparedChunk(current, run, operation, chunk, prepared, R.string.toast_couldnt_decode_image)
        if (queued == null) {
            persist(run) { op, now -> op.afterRejectedSeed(chunk.id, now) }
            return
        }
        markCollectionChunk(current.controller, queued, run.takeIf { chunk.carriesCaption })
        uploadRecordedChunk(run, operation, chunk, queued, current.controller)
    }

    /** Uploads [queued] once its token is on disk and the live collection still owns it. */
    private suspend fun uploadRecordedChunk(
        run: CollectionRun,
        operation: AttachmentCollectionOperation,
        chunk: CollectionChunk,
        queued: ConversationController.QueuedAttachmentSend,
        controller: ConversationController,
    ) {
        val recorded = registry.recordChunkToken(run, chunk, queued.tempId)
        registry.cancellations.awaitRecording(run.operationId)
        // A cancel, pause or discard that landed while the send was being seeded leaves the chunk without this
        // token, so the send is withdrawn before any upload, as is one whose token the journal could not hold.
        // The live operation, not the recorded snapshot: a discard may have landed while the write was awaited.
        val live = registry.operations.value[run.operationId]?.takeUnless { it.paused || it.cancelRequested }
        val owned =
            live?.nextChunk?.takeIf {
                it.id == chunk.id && it.state == CollectionChunkState.UPLOADING && it.clientToken == queued.tempId
            }
        if (recorded == null || owned == null) {
            val storageFailed = recorded == null && owned != null
            registry.retractPausedSeed(run.operationId, chunk.id, queued.tempId)
            return appState.withdrawUnrecorded(controller, queued, run.operationId, chunk.id, storageFailed)
        }
        run.release(owned.itemIds, operation.items.filter { it.id in owned.itemIds }.map { Uri.parse(it.uri) })
        controller.uploadQueued(queued) { onChunkAccepted(run, chunk) }
    }

    /** Records native ownership and arranges consumption of the original stored files after the journal write. */
    private fun onChunkAccepted(
        run: CollectionRun,
        chunk: CollectionChunk,
    ) {
        val accepted =
            registry.update(run.operationId) {
                it.withChunkState(
                    chunk.id,
                    CollectionChunkState.ACCEPTED,
                    CollectionItemState.PUBLISHED,
                    registry.now(),
                )
            }
        if (chunk.carriesCaption && accepted != null) {
            run.draftClear?.let { appState.clearDraftAfterSuccessfulSend(it, textOnly = true) }
        }
        if (accepted?.needsStoredDraftCleanup == true) {
            appState.launchMutation { appState.finishCollectionDraftCleanup(run.operationId) }
        }
    }

    /**
     * Reads each item of [chunk] on its own, so an unreadable or oversized pick is named and skipped instead
     * of failing the album, and keeps the chunk's in-memory bytes under the retained-upload ceiling. A send that took
     * photos early stops at the first one that no longer fits, because its size was only an estimate until now.
     */
    private suspend fun prepareChunk(
        run: CollectionRun,
        operation: AttachmentCollectionOperation,
        chunk: CollectionChunk,
    ): PreparedChunk? {
        val images = mutableListOf<PendingAttachment>()
        val documents = mutableListOf<PendingAttachment>()
        val skipped = linkedSetOf<String>()
        var reason: Int? = null
        var overflow: String? = null
        var inMemoryBytes = 0L
        val staged = ConcurrentLinkedQueue<StagedUploadSource>()
        // An item already skipped stays in its chunk's membership but is never read or sent again.
        val pending =
            chunk.itemIds.mapNotNull { id -> operation.items.firstOrNull { it.id == id } }.filterNot {
                it.state.isSettled
            }
        val reads = ChunkItemReads(sender, registry, run, chunk.id, operation.sentEarly) { sessionHolds(run) }
        var completed = false
        var saturated = false
        try {
            val queue = pending.iterator()
            var stopped = false
            // A saturated provider fails the chunk retryably, and an overflowing photo starts the next message.
            while (!stopped && queue.hasNext()) {
                val item = queue.next()
                val prepared = reads.read(item, staged) ?: return null
                val attachment = (prepared.images + prepared.documents.attachments).singleOrNull()
                val bytes = attachment.heldBytes()
                when {
                    attachment == null && prepared.providerSaturated -> {
                        saturated = true
                        stopped = true
                    }
                    attachment != null && operation.movesToNextMessage(inMemoryBytes, bytes) -> {
                        overflow = item.id
                        stopped = true
                    }
                    attachment == null || inMemoryBytes + bytes > ConversationController.MEDIA_RETAINED_MAX_BYTES -> {
                        skipped += item.id
                        reason = reason ?: prepared.refusalMessage(
                            sender.context,
                            item.uri,
                            attachment != null,
                            sender.providerReadTimeoutMs,
                        )
                    }
                    else -> {
                        inMemoryBytes += bytes
                        if (item.kind == CollectionItemKind.MEDIA) images += attachment else documents += attachment
                    }
                }
            }
            val withThumbhashes = addMissingThumbhashes(documents)
            completed = true
            // A detached dictation publishes every file with its words, or nothing (#6524).
            val result = PreparedChunk(images, withThumbhashes, skipped, reason, staged.toList(), overflow, saturated)
            return result.takeUnless { appState.dropsDetachedCollection(operation, it) }
        } finally {
            // Copies made before a failure or cancellation have no owner yet, so they are released here.
            if (!completed) withContext(NonCancellable) { releaseUnadoptedStagedSources(staged.toList(), emptySet()) }
        }
    }

    /** Whether the account session that started [run] still owns the app. */
    private fun sessionHolds(run: CollectionRun): Boolean =
        shouldAcceptMediaUploadForAccount(
            run.accountRef,
            run.sessionEpoch,
            appState.activeAccountRef,
            appState.mediaUploadSessionEpoch(),
        )

    /** Applies [transform] to the run's operation; its journal write is queued off the main thread. */
    private fun persist(
        run: CollectionRun,
        transform: (AttachmentCollectionOperation, Long) -> AttachmentCollectionOperation,
    ) {
        registry.update(run.operationId) { transform(it, registry.now()) }
    }
}

/**
 * Withdraws a queued chunk that must not upload, before any upload. When [storageFailed], the journal could not
 * record its token. The withdrawn chunk has no send to reconcile, so the panel can retry once storage is writable.
 * It gives the token up in the same step as the withdrawal, which is therefore not taken for a discard by the person,
 * and it is set aside as failed, or cancelled when Cancel was asked for meanwhile.
 * Otherwise the chunk was cancelled or its operation ended, and nothing is shown.
 */
private suspend fun dev.ipf.whitenoise.android.state.WhiteNoiseAppState.withdrawUnrecorded(
    controller: ConversationController,
    queued: ConversationController.QueuedAttachmentSend,
    operationId: String,
    chunkId: String,
    storageFailed: Boolean,
) {
    val registry = attachmentCollections
    val setAside = {
        registry.update(operationId) { current ->
            val chunk = current.nextChunk
            if (chunk?.id != chunkId || chunk.clientToken != queued.tempId) {
                current
            } else {
                val now = registry.now()
                // A Cancel that landed meanwhile left this chunk to its runner, and a failed chunk nobody can retry
                // would keep the runner turning, so it ends cancelled like a failed upload does after Cancel.
                val failed = CollectionChunkState.FAILED to CollectionItemState.FAILED
                val cancelled = CollectionChunkState.CANCELLED to CollectionItemState.CANCELLED
                val (chunkState, itemState) = if (current.cancelRequested) cancelled else failed
                current.withChunkToken(chunkId, null, now).withChunkState(chunkId, chunkState, itemState, now)
            }
        }
        true
    }
    val withdrawal =
        controller.cancelOptimisticSendResult(queued.optimistic, optimisticKeyOverride = queued.key) {
            !storageFailed || setAside()
        }
    if (storageFailed && withdrawal.isSuccess) present(R.string.share_import_storage)
}

/** Records [token] on the still-preparing [chunk] and waits until the journal holds it. */
private suspend fun AttachmentCollectionRegistry.recordChunkToken(
    run: CollectionRun,
    chunk: CollectionChunk,
    token: String,
): AttachmentCollectionOperation? =
    updateDurably(run.operationId) { op ->
        val next = op.nextChunk?.takeIf { it.id == chunk.id } ?: return@updateDurably null
        if (op.paused || op.cancelRequested || next.state != CollectionChunkState.PREPARING) {
            return@updateDurably null
        }
        val now = now()
        val caption = if (chunk.carriesCaption) LiveCollectionCaption(run.caption, run.draftClear) else op.liveCaption
        op
            .copy(liveCaption = caption)
            .withChunkToken(chunk.id, token, now)
            .withChunkState(chunk.id, CollectionChunkState.UPLOADING, CollectionItemState.UPLOADING, now)
    }

/** A freeze that rejected the seed should require only Resume, not another Retry. */
private fun AttachmentCollectionOperation.afterRejectedSeed(
    chunkId: String,
    now: Long,
): AttachmentCollectionOperation =
    if (paused) {
        replanned(chunkId, now)
    } else {
        withChunkState(chunkId, CollectionChunkState.FAILED, CollectionItemState.FAILED, now)
    }

/** Whether [chunkId] may still be queued: its operation is live, not cancelled or paused, and still on it. */
internal fun AttachmentCollectionRegistry.stillPreparing(
    operationId: String,
    chunkId: String,
): Boolean {
    val live = operations.value[operationId]?.takeUnless { it.cancelRequested || it.paused }
    return live?.chunks?.firstOrNull { it.id == chunkId }?.state == CollectionChunkState.PREPARING
}

/** Tells the user how many picks of a chunk were not sent, with the first reason as detail. */
internal fun dev.ipf.whitenoise.android.state.WhiteNoiseAppState.presentSkippedAttachments(
    count: Int,
    reason: Int?,
) {
    val title = appContext.resources.getQuantityString(R.plurals.attachment_collection_skipped, count, count)
    presentText(AppText.Plain(title), reason?.let { AppText.Resource(it) })
}

/** The controller's optimistic key for a queued send whose MDK token is [token]. */
internal fun collectionChunkKey(token: String): String = "msg:$token"

/**
 * Drives a resumed [operation] to its end. Its items are drafted under picks scoped to the operation and decode in
 * a draft of their own, never in the composer's, even when the composer holds the same document; that draft stays
 * open until the operation stops running here.
 */
internal suspend fun ConversationMediaSender.driveResumedCollection(
    operation: AttachmentCollectionOperation,
    sessionEpoch: Long,
    lease: PrivateShareSendLease?,
    original: ConversationMediaSender,
    keepPdfMetadata: Set<Uri>,
) {
    // Recover only the live send's caption and draft ownership. The journal never stores caption text.
    val caption = operation.liveCaption?.takeIf { operation.chunks.any { it.carriesCaption && !it.state.isSettled } }
    val run =
        CollectionRun(
            operation.id,
            operation.accountRef,
            operation.groupIdHex,
            sessionEpoch,
            caption = caption?.text,
            draftClear = caption?.draftClear,
            pickScope = operation.id,
            keepPdfMetadata = keepPdfMetadata,
        )
    val picks = operation.items.map { run.pickKey(if (it.kind == CollectionItemKind.MEDIA) it.id else it.uri) }
    val send = controller.beginOutgoingSend(picks, ownDraft = true)
    try {
        AttachmentCollectionSender {
            latestCollectionSender(operation.accountRef, operation.groupIdHex) ?: original
        }.drive(run, lease)
    } finally {
        controller.endOutgoingSend(send)
    }
}

/** A resumed operation's own pick for one item, which no composer slot id or document URI can equal. */
internal fun collectionPickKey(
    operationId: String,
    raw: String,
): String = "collection:$operationId:$raw"

/** Explains why an item was skipped without reopening a provider that already timed out. */
private suspend fun ConversationMediaSender.PreparedStagedAttachments.refusalMessage(
    context: Context,
    uri: String,
    fitIssue: Boolean,
    providerReadTimeoutMs: Long,
): Int =
    when {
        fitIssue -> R.string.media_album_too_large
        providerTimedOut ->
            documents.failures.firstOrNull()?.messageResource ?: visualFailureToast
        isCollectionUriUnreadableBounded(context, uri, providerReadTimeoutMs) ->
            R.string.attachment_collection_reselect
        imageOverflowed || documents.albumOverflowed -> R.string.media_album_too_large
        imageStorageUnavailable -> R.string.share_import_storage
        documents.failures.isNotEmpty() -> documents.failures.first().messageResource
        else -> visualFailureToast
    }

/** The bytes this prepared item holds in memory, none when it could not be prepared or its bytes are in a file. */
private fun PendingAttachment?.heldBytes(): Long = this?.inMemoryBytes?.size?.toLong() ?: 0L
