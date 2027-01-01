package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.ui.conversation.media.SHARED_MEDIA_MAX_AGE_MS
import dev.ipf.whitenoise.android.ui.conversation.media.sweepAgedSharedMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private const val THUMBNAIL_RECONCILIATION_BATCH = 64
private const val CACHE_TARGET_COMPONENTS = 3
private const val FOREGROUND_RECONCILIATION_INTERVAL_MILLIS = 15 * 60 * 1000L

/** Requests cache maintenance outside rendering; concurrent lifecycle requests coalesce onto the current pass. */
internal fun WhiteNoiseAppState.scheduleDisplayThumbnailReconciliation(): Job {
    displayThumbnailReconciliationRequested = true
    displayThumbnailReconciliationJob?.takeIf { it.isActive }?.let { return it }
    return mutationsScope
        .launch {
            do {
                displayThumbnailReconciliationRequested = false
                runCatchingCancellable { reconcileDisplayThumbnails() }
                    .onFailure { android.util.Log.w("DisplayThumbnailCache", "reconciliation_failed") }
            } while (displayThumbnailReconciliationRequested)
        }.also { displayThumbnailReconciliationJob = it }
}

/** A foreground return reuses a recent completed pass, because each pass reads native state for every source. */
internal fun WhiteNoiseAppState.scheduleForegroundDisplayThumbnailReconciliation(): Job? {
    mutationsScope.launch(Dispatchers.IO) { sweepAgedSharedMedia(appContext, SHARED_MEDIA_MAX_AGE_MS) }
    val completedAt = displayThumbnails.reconciledAtElapsedMillis
    val recent =
        completedAt != null &&
            SystemClock.elapsedRealtime() - completedAt < FOREGROUND_RECONCILIATION_INTERVAL_MILLIS
    return if (recent) null else scheduleDisplayThumbnailReconciliation()
}

/** Applies MDK's authoritative removal states across encrypted sources, including unopened conversations. */
internal suspend fun WhiteNoiseAppState.reconcileDisplayThumbnails() {
    displayThumbnailReconciliationMutex.lock()
    try {
        val engine = retentionSweepRuntimeOrNull() ?: return
        val owner = runtimeGeneration to mediaUploadSessionEpoch()
        val stillOwned = {
            retentionSweepRuntimeOrNull() === engine && owner == (runtimeGeneration to mediaUploadSessionEpoch())
        }
        // A deleted-message sweep that failed earlier left its batch queued; retry it before the scan.
        sweepRemovedMessageDisplayThumbnails()
        val accounts = accounts.map { it.label }.toSet() + listOfNotNull(activeAccountRef)
        val sources = withContext(Dispatchers.IO) { displayThumbnails.storedSources() }
        val requests = sources.mapNotNull { source -> source.transferRequest()?.let { source to it } }
        var complete = true
        for ((identity, group) in requests.groupBy { it.second.accountRef to it.second.groupIdHex }) {
            if (identity.first !in accounts) continue
            for (batch in group.chunked(THUMBNAIL_RECONCILIATION_BATCH)) {
                currentCoroutineContext().ensureActive()
                if (!stillOwned()) return
                complete = reconcileDisplayThumbnailBatch(engine, identity.first, identity.second, batch, stillOwned) &&
                    complete
            }
        }
        if (complete) displayThumbnails.reconciledAtElapsedMillis = SystemClock.elapsedRealtime()
    } finally {
        displayThumbnailReconciliationMutex.unlock()
    }
}

/**
 * Reads one bounded group batch and applies only successful native answers: a removal state removes the original
 * and its derivatives, and any other state without a retained body removes the derivatives alone. False when MDK was
 * unreadable, so the pass does not count as complete.
 */
private suspend fun WhiteNoiseAppState.reconcileDisplayThumbnailBatch(
    engine: MarmotInterface,
    account: String,
    groupIdHex: String,
    batch: List<Pair<DisplayThumbnailSource, AttachmentTransferRequest>>,
    stillOwned: () -> Boolean,
): Boolean {
    val resolved = batch.mapNotNull { (source, request) -> resolveNativeAttachmentTarget(request)?.let(source::to) }
    if (resolved.isEmpty() || !stillOwned()) return true
    val tokens = resolved.map { displayThumbnails.captureGeneration(it.first) }
    val states =
        runCatchingCancellable {
            withContext(Dispatchers.IO) {
                engine.attachmentTransferSnapshot(account, groupIdHex, resolved.map { it.second.toFfi() })
            }
        }.getOrNull()
            ?.items
            ?.takeIf { it.size == resolved.size }
    states?.forEachIndexed { index, item ->
        val source = resolved[index].first
        val removed = item.state.removesDisplayThumbnail()
        val unbacked =
            !removed &&
                withContext(Dispatchers.IO) {
                    !item.state.keepsDisplayThumbnail { hostHoldsOriginal(source.attachmentKey) }
                }
        if (removed || unbacked) evictRemovedDisplaySource(source, tokens[index], stillOwned, item.state)
    }
    return states != null
}

/**
 * Checks the snapshot owner before destructive cache work and fences all pending producers of that source.
 * Ordinary cleanup leaves a still already shown in chat in place. Explicit removal also retires that still.
 */
private suspend fun WhiteNoiseAppState.evictRemovedDisplaySource(
    source: DisplayThumbnailSource,
    token: dev.ipf.whitenoise.android.media.DisplayThumbnailToken,
    stillOwned: () -> Boolean,
    state: AttachmentTransferStateFfi,
) {
    val derivativesOnly = !state.removesDisplayThumbnail()
    withContext(NonCancellable) {
        val accepted =
            withContext(Dispatchers.Main.immediate) {
                (stillOwned() && displayThumbnails.isCurrent(token)).also { current ->
                    if (current) removeMediaMemoryCacheEntry(source.attachmentKey, thumbnailsOnly = derivativesOnly)
                }
            }
        if (accepted) {
            withContext(Dispatchers.IO) {
                when {
                    !stillOwned() -> Unit
                    derivativesOnly -> displayThumbnails.remove(source.attachmentKey)
                    else ->
                        removeMediaDiskCacheEntry(
                            source.attachmentKey,
                            retireShown = state == AttachmentTransferStateFfi.REMOVED,
                        )
                }
            }
        }
    }
}

/** Evicts deleted-message derivatives without depending on a loaded timeline or its former attachment count. */
internal suspend fun WhiteNoiseAppState.removeMessageDisplayThumbnails(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
) {
    fenceMessageDisplayThumbnails(account, groupIdHex, messageIdHex)
    sweepRemovedMessageDisplayThumbnails()
}

/**
 * Retires pending producers and memory pixels and queues the disk sweep. It reads no disk, so it belongs inside the
 * group commit lock, while [sweepRemovedMessageDisplayThumbnails] runs after the lock is released.
 */
internal suspend fun WhiteNoiseAppState.fenceMessageDisplayThumbnails(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
) {
    val prefix = mediaCacheKey(account, groupIdHex, messageIdHex, 0).dropLast(1)
    withContext(NonCancellable + Dispatchers.Main.immediate) {
        displayThumbnails.retireMessagePending(prefix)
        mediaMemoryCacheKeysSnapshot()
            .filter { it.startsWith(prefix, ignoreCase = true) }
            .forEach(::removeMediaMemoryCacheEntry)
        displayThumbnails.queueMessageRemoval(prefix)
    }
}

/** Removes every queued deleted message; deletes arriving together share one authenticated cache scan. */
internal suspend fun WhiteNoiseAppState.sweepRemovedMessageDisplayThumbnails() {
    withContext(NonCancellable + Dispatchers.IO) {
        runCatching { displayThumbnails.removeQueuedMessages() }
            .onFailure { android.util.Log.w("DisplayThumbnailCache", "deleted_message_cleanup_failed") }
    }
}

/**
 * Tracks one deletion from its native call to the cleanup it owes. The caller can be cancelled while the native result
 * travels back to it, so the call itself is wrapped in [commit], on the thread that runs it.
 */
internal class MessageDeletion {
    private val owed = AtomicBoolean()

    /** Whether the message is, or may be, deleted, so its local files have to go. */
    val owesCleanup: Boolean get() = owed.get()

    /** Runs [native]. When it is cancelled midway the outcome is unknown, and the message counts as deleted. */
    suspend fun commit(native: suspend () -> Unit) {
        var refused = false
        try {
            native()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expectedRefusal: Exception) {
            refused = true
            throw expectedRefusal
        } finally {
            if (!refused) oweCleanup()
        }
    }

    /** Stops share backs until the cleanup of this deletion ends. */
    fun oweCleanup() {
        if (owed.compareAndSet(false, true)) DeletedMessageCleanups.begin()
    }
}

/**
 * Runs [deleteNative] and fences [target]'s derivatives under the commit lock, then sweeps them from disk without
 * holding it. The caller keeps the native call in view of its authorization guard, inside [MessageDeletion.commit].
 */
internal suspend fun ConversationController.deleteMessageForEveryone(
    account: String,
    target: String,
    deleteNative: suspend MessageDeletion.() -> Unit,
) {
    // The fence drops the memory keys that name this message's encrypted originals, so read them first.
    val residentKeys = appState.residentMessageMediaKeys(account, group.groupIdHex, target)
    val launchCleanup = {
        appState.mutationsScope
            .launch { appState.removeDeletedMessageMedia(account, group.groupIdHex, target, residentKeys) }
            .invokeOnCompletion { DeletedMessageCleanups.end() }
    }
    val deletion = MessageDeletion()
    try {
        appState.withGroupCommitLock(account, group.groupIdHex) {
            deletion.deleteNative()
            deletion.oweCleanup()
            appState.fenceMessageDisplayThumbnails(account, group.groupIdHex, target)
        }
    } finally {
        // A committed deletion owes its cleanup even when the caller is cancelled before it learns the result.
        if (deletion.owesCleanup) launchCleanup()
    }
}

/** Recovers only the cache's own encrypted source descriptor; native state remains authoritative. */
internal fun DisplayThumbnailSource.transferRequest(): AttachmentTransferRequest? {
    val fields = attachmentKey.split('|')
    if (fields.size <= CACHE_TARGET_COMPONENTS) return null
    val (groupIdHex, messageIdHex, indexText) = fields.takeLast(CACHE_TARGET_COMPONENTS)
    return indexText.toIntOrNull()?.takeIf { it >= 0 }?.let { index ->
        AttachmentTransferRequest(
            fields.dropLast(CACHE_TARGET_COMPONENTS).joinToString("|"),
            groupIdHex,
            messageIdHex,
            index,
            sourceMessageIdHex,
        )
    }
}
