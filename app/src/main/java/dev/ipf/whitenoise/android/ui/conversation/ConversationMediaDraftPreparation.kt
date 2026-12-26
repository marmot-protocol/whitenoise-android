package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.media.editor.PhotoSourceReadGate
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedPickBudget
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendStaging
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadHandle
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.closeQuietly
import dev.ipf.whitenoise.android.ui.conversation.media.dispatchProviderCleanup
import dev.ipf.whitenoise.android.ui.conversation.media.queryBoundedContentSize
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

private const val MAX_CONCURRENT_DRAFT_PREPARATIONS = 4

/** Outcome of one bounded provider read for composer draft preparation. */
internal sealed interface DraftProviderReadOutcome {
    /** Provider read succeeded and returned a sendable or file-backed [attachment]. */
    data class Ready(
        val attachment: PendingAttachment,
    ) : DraftProviderReadOutcome

    /** Provider returned unreadable, empty, unsupported, or oversized content without stalling. */
    data object Unavailable : DraftProviderReadOutcome

    /** Provider stalled past its read deadline and was abandoned cleanly. */
    data object TimedOut : DraftProviderReadOutcome
}

private sealed interface BoundedReadStep<out T> {
    data object Retry : BoundedReadStep<Nothing>

    class Ran<out T>(
        value: T,
    ) : BoundedReadStep<T> {
        val value: T = value
    }
}

/**
 * Per-job execution context for draft preparation: [readPermits] bounds ONLY untrusted provider reads in this lane,
 * [commitBytes] bounds uncommitted in-memory heap for followers while never blocking the lane head, and
 * [awaitCommitTurn] preserves shelf commit order.
 */
internal class DraftPreparationContext(
    val readPermits: Semaphore,
    private val commitBytes: PendingCommitByteBudget,
    private val priorTurns: List<CompletableDeferred<Unit>>,
    private val bypass: CompletableDeferred<Unit>,
) {
    /** True when every earlier item in this lane has finished (or been bypassed), so this item is lane head. */
    private fun isLaneHead(): Boolean = bypass.isCompleted || priorTurns.all { it.isCompleted }

    /** Acquires one lane read permit strictly for the duration of a lightweight untrusted provider read. */
    suspend fun <T> withReadPermit(block: suspend () -> T): T = readPermits.withPermit { block() }

    /**
     * Runs a payload-producing provider read under both [readPermits] and [commitBytes]. Re-checks headroom INSIDE
     * [readPermits] (releasing the permit before waiting if full) so concurrent followers cannot stampede past
     * [MAX_PENDING_COMMIT_BYTES], while the current lane head always runs immediately. Caller must release the
     * returned [CommitByteReservation] once commit finishes or fails.
     */
    @Suppress("TooGenericExceptionCaught") // Must release follower byte estimate on any throwable before rethrowing.
    suspend fun <T> withBoundedRead(block: suspend (CommitByteReservation) -> T): T {
        while (true) {
            if (!isLaneHead()) commitBytes.awaitHeadroomOrHead(priorTurns)
            val step =
                readPermits.withPermit {
                    val reservation = commitBytes.tryReserveRead(isLaneHead())
                    if (reservation == null) {
                        BoundedReadStep.Retry
                    } else {
                        try {
                            BoundedReadStep.Ran(block(reservation))
                        } catch (failure: Throwable) {
                            reservation.release()
                            throw failure
                        }
                    }
                }
            if (step is BoundedReadStep.Ran) return step.value
        }
    }

    /**
     * A photo source gate that reads under [withBoundedRead] and sizes the reservation to the stored source bytes.
     * [onReserved] receives the reservation, which the caller releases once the photo committed or failed.
     */
    fun photoSourceGate(onReserved: (CommitByteReservation) -> Unit) =
        PhotoSourceReadGate { read ->
            withBoundedRead { held ->
                onReserved(held)
                read().also { result ->
                    val source = (result as? ProviderReadResult.Completed)?.value
                    held.update(source?.sourceBytes?.size?.toLong() ?: 0L)
                }
            }
        }

    /** Waits for earlier items in this lane to finish committing without holding any read permit. */
    suspend fun awaitCommitTurn() = awaitCommitTurn(priorTurns, bypass)

    companion object {
        /** Unbounded no-op context for direct calls outside [DraftPreparationTracker]. */
        val Direct =
            DraftPreparationContext(
                Semaphore(Int.MAX_VALUE),
                PendingCommitByteBudget(Long.MAX_VALUE),
                emptyList(),
                CompletableDeferred(Unit),
            )
    }
}

/**
 * Isolates file-backed snapshots created on a detached provider worker so late completions after timeout or
 * cancellation delete their temporary files immediately and never mutate a caller's shared [FileBackedSendStaging].
 */
internal class GuardedProviderStaging(
    private val parent: FileBackedSendStaging? = null,
) {
    private val lock = Any()
    private var discarded = false
    private val copies = mutableListOf<StagedUploadSource>()
    private var workerSink: FileBackedSendStaging? = null

    /** Returns the worker-local staging sink, rejecting late copies if [handle] is already aborted. */
    fun workerStaging(handle: ProviderReadHandle): FileBackedSendStaging {
        val sink =
            FileBackedSendStaging { source ->
                val closeNow =
                    synchronized(lock) {
                        if (discarded || handle.isAborted) {
                            true
                        } else {
                            copies += source
                            false
                        }
                    }
                if (closeNow) source.closeQuietly()
            }
        parent?.let { sink.reserve(it.largestUploadWriteBytes) }
        synchronized(lock) { workerSink = sink }
        return sink
    }

    /** Adopts [adopted] into [parent] on normal completion and closes every unadopted temporary copy. */
    fun commitAdopted(adopted: Collection<StagedUploadSource>) {
        val kept = adopted.toSet()
        var reservedBytes = 0L
        val extras =
            synchronized(lock) {
                reservedBytes = workerSink?.largestUploadWriteBytes ?: 0L
                val unadopted = copies.filterNot { it in kept }
                copies.clear()
                unadopted
            }
        if (extras.isNotEmpty()) dispatchProviderCleanup { extras.forEach(StagedUploadSource::closeQuietly) }
        parent?.let { sink ->
            sink.reserve(reservedBytes)
            adopted.forEach(sink::staged)
        }
    }

    /** Marks this staging abandoned and deletes all recorded (and any future late) temporary copies off-Main. */
    fun discardAll() {
        val snapshot =
            synchronized(lock) {
                discarded = true
                val pending = copies.toList()
                copies.clear()
                pending
            }
        if (snapshot.isNotEmpty()) dispatchProviderCleanup { snapshot.forEach(StagedUploadSource::closeQuietly) }
    }
}

/**
 * Tracks per-item cancellable preparation jobs with independent visual/document lane read permits
 * ([MAX_CONCURRENT_DRAFT_PREPARATIONS] each, released before commit-turn waits) and per-lane pending-commit byte
 * budgets so stalled items in one lane cannot starve another lane or accumulate unbounded heap.
 */
internal class DraftPreparationTracker(
    private val appState: WhiteNoiseAppState,
    private val onPreparingChange: (Set<String>) -> Unit,
    private val onTimedOutUrisChange: (Set<Uri>) -> Unit = {},
    maxPendingCommitBytes: Long = MAX_PENDING_COMMIT_BYTES,
) {
    private val photoReadPermits = Semaphore(MAX_CONCURRENT_DRAFT_PREPARATIONS)
    private val documentReadPermits = Semaphore(MAX_CONCURRENT_DRAFT_PREPARATIONS)
    private val photoCommitBytes = PendingCommitByteBudget(maxPendingCommitBytes)
    private val documentCommitBytes = PendingCommitByteBudget(maxPendingCommitBytes)
    private val activeJobs = linkedMapOf<String, Job>()
    private val activePhotoTurns = linkedMapOf<String, CompletableDeferred<Unit>>()
    private val activeDocumentTurns = linkedMapOf<String, CompletableDeferred<Unit>>()
    private val bypassSignals = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val failedKeys = mutableSetOf<String>()
    private val timedOutUris = mutableMapOf<String, Uri>()

    /** True while [key] has an in-flight preparation job or already failed for this selection lifetime. */
    fun isActiveOrFailed(key: String): Boolean = key in activeJobs || key in failedKeys

    /** True only while [key] currently has an active preparation job. */
    fun isActive(key: String): Boolean = key in activeJobs

    /** Launches one per-key job on [WhiteNoiseAppState.mutationsScope] with isolated lane permits and commit order. */
    fun launch(
        key: String,
        isDocument: Boolean = false,
        work: suspend (DraftPreparationContext) -> Unit,
    ) {
        if (key in activeJobs) return
        val lane = if (isDocument) activeDocumentTurns else activePhotoTurns
        val permits = if (isDocument) documentReadPermits else photoReadPermits
        val commitBytes = if (isDocument) documentCommitBytes else photoCommitBytes
        val priorTurns = lane.values.toList()
        val myTurn = CompletableDeferred<Unit>()
        val myBypass = CompletableDeferred<Unit>()
        val prepContext = DraftPreparationContext(permits, commitBytes, priorTurns, myBypass)
        lateinit var launched: Job
        launched =
            appState.mutationsScope.launch(start = CoroutineStart.LAZY) {
                try {
                    work(prepContext)
                } finally {
                    myTurn.complete(Unit)
                    finish(key, launched)
                }
            }
        activeJobs[key] = launched
        lane[key] = myTurn
        bypassSignals[key] = myBypass
        onPreparingChange(activeJobs.keys.toSet())
        if (!launched.start()) {
            myTurn.complete(Unit)
            finish(key, launched)
        }
    }

    /** Lets [key] (and ready items ahead of it in its lane) commit without waiting behind an earlier stalled item. */
    fun prioritize(key: String) {
        bypassSignals[key]?.complete(Unit)
        if (key in activePhotoTurns) {
            activePhotoTurns.keys.takeWhile { it != key }.forEach { bypassSignals[it]?.complete(Unit) }
        }
    }

    /** Records a terminal read failure or timeout so shelf recompositions do not infinitely retry the same pick. */
    fun markFailed(
        key: String,
        timedOutUri: Uri? = null,
    ) {
        failedKeys += key
        if (timedOutUri != null && timedOutUris.put(key, timedOutUri) != timedOutUri) {
            onTimedOutUrisChange(timedOutUris.values.toSet())
        }
    }

    /** Clears a prior failure record when the user explicitly requests a fresh attempt on [key]. */
    fun clearFailed(key: String) {
        failedKeys -= key
        if (timedOutUris.remove(key) != null) onTimedOutUrisChange(timedOutUris.values.toSet())
    }

    /** URIs whose background preparation already timed out, so PDF inspection does not re-stall on them. */
    fun timedOutUris(): Set<Uri> = timedOutUris.values.toSet()

    /** Cancels any active preparation for [key], clears its failure mark, and immediately updates preparing state. */
    fun cancel(key: String) {
        failedKeys -= key
        if (timedOutUris.remove(key) != null) onTimedOutUrisChange(timedOutUris.values.toSet())
        activePhotoTurns.remove(key)?.complete(Unit)
        activeDocumentTurns.remove(key)?.complete(Unit)
        bypassSignals.remove(key)?.complete(Unit)
        val job = activeJobs.remove(key) ?: return
        onPreparingChange(activeJobs.keys.toSet())
        job.cancel()
    }

    /** Cancels any active preparations and clears failure records for keys no longer present on the shelf. */
    fun cancelExcept(retainedKeys: Set<String>) {
        failedKeys.retainAll(retainedKeys)
        if (timedOutUris.keys.retainAll(retainedKeys)) onTimedOutUrisChange(timedOutUris.values.toSet())
        val removed = activeJobs.keys.filterNot { it in retainedKeys }
        if (removed.isEmpty()) return
        val jobs =
            removed.mapNotNull { key ->
                activePhotoTurns.remove(key)?.complete(Unit)
                activeDocumentTurns.remove(key)?.complete(Unit)
                bypassSignals.remove(key)?.complete(Unit)
                activeJobs.remove(key)
            }
        onPreparingChange(activeJobs.keys.toSet())
        jobs.forEach(Job::cancel)
    }

    /** Cancels every active preparation and clears all failure records, e.g. on account switch. */
    fun cancelAll() {
        failedKeys.clear()
        if (timedOutUris.isNotEmpty()) {
            timedOutUris.clear()
            onTimedOutUrisChange(emptySet())
        }
        activePhotoTurns.values.forEach { it.complete(Unit) }
        activeDocumentTurns.values.forEach { it.complete(Unit) }
        bypassSignals.values.forEach { it.complete(Unit) }
        activePhotoTurns.clear()
        activeDocumentTurns.clear()
        bypassSignals.clear()
        if (activeJobs.isEmpty()) return
        val jobs = activeJobs.values.toList()
        activeJobs.clear()
        onPreparingChange(emptySet())
        jobs.forEach(Job::cancel)
    }

    /** Removes [key] once its matching [job] ends and publishes the updated preparing set. */
    private fun finish(
        key: String,
        job: Job,
    ) {
        if (activeJobs[key] === job) {
            activeJobs.remove(key)
            activePhotoTurns.remove(key)?.complete(Unit)
            activeDocumentTurns.remove(key)?.complete(Unit)
            bypassSignals.remove(key)?.complete(Unit)
            onPreparingChange(activeJobs.keys.toSet())
        }
    }
}

/** Waits for earlier items in the same lane to finish committing, or wakes early when [bypass] is signalled. */
private suspend fun awaitCommitTurn(
    priorTurns: List<CompletableDeferred<Unit>>,
    bypass: CompletableDeferred<Unit>,
) {
    for (prior in priorTurns) {
        if (bypass.isCompleted) break
        if (!prior.isCompleted) {
            select<Unit> {
                prior.onJoin {}
                bypass.onJoin {}
            }
        }
    }
}

/** Presents a conversation-scoped notice when a provider read times out, if the owner is still active. */
internal fun presentProviderTimeoutNotice(
    appState: WhiteNoiseAppState,
    accountRef: String,
    groupIdHex: String,
    disposed: Boolean,
    @StringRes messageRes: Int,
) {
    if (!disposed && accountRef == appState.activeAccountRef) {
        appState.presentConversationTransient(
            accountRef,
            groupIdHex,
            messageRes,
            kind = TransientNoticeKind.Information,
        )
    }
}

/** Releases an attachment's temporary upload file off the main thread without suspending. */
internal fun PendingAttachment.closeSourceOffMain() {
    val source = sourceFile ?: return
    dispatchProviderCleanup { source.closeQuietly() }
}

/** Builds a chunk-level cancellation and stall-progress callback for one [ProviderReadHandle]. */
internal fun ProviderReadHandle.progressCheck(): () -> Unit =
    {
        touchProgress()
        checkActive()
    }

/** Runs one bounded draft read with guarded file-backed staging, mapping timeout and late copies cleanly. */
internal suspend fun runGuardedDraftRead(
    timeoutMs: Long,
    authority: String? = null,
    firstByteTimeoutMs: Long = timeoutMs,
    block: (ProviderReadHandle, FileBackedSendStaging) -> PendingAttachment?,
): DraftProviderReadOutcome {
    val guarded = GuardedProviderStaging()
    var committed = false
    return try {
        val read =
            runBoundedProviderRead(
                timeoutMs = timeoutMs,
                authority = authority,
                onAbandoned = { late ->
                    guarded.discardAll()
                    late?.closeSourceOffMain()
                },
                firstByteTimeoutMs = firstByteTimeoutMs,
            ) { handle ->
                block(handle, guarded.workerStaging(handle))
            }
        when (read) {
            ProviderReadResult.TimedOut,
            ProviderReadResult.Saturated,
            -> DraftProviderReadOutcome.TimedOut
            is ProviderReadResult.Completed -> {
                val attachment = read.value
                guarded.commitAdopted(listOfNotNull(attachment?.sourceFile))
                committed = true
                attachment?.let(DraftProviderReadOutcome::Ready) ?: DraftProviderReadOutcome.Unavailable
            }
        }
    } finally {
        if (!committed) guarded.discardAll()
    }
}

/**
 * Runs one bounded document-pick read with guarded staging, keeping saturation distinct from timeout. With a shared
 * [DocumentReadAccumulator.fileBacked] budget the worker stages on a fork, and the caller admits and adopts each
 * snapshot only after the read completed, so a wedged worker never mutates the message budget.
 */
internal suspend fun readGuardedDocumentInto(
    timeoutMs: Long,
    authority: String? = null,
    parentStaging: FileBackedSendStaging,
    state: DocumentReadAccumulator,
    readSingle: (DocumentReadAccumulator) -> Unit,
) {
    val shared = state.fileBacked
    val guarded = GuardedProviderStaging(parentStaging.takeIf { shared == null })
    var committed = false
    try {
        val read =
            runBoundedProviderRead(
                timeoutMs = timeoutMs,
                authority = authority,
                onAbandoned = { late ->
                    guarded.discardAll()
                    late.attachments.forEach(PendingAttachment::closeSourceOffMain)
                },
            ) { handle ->
                val workerStaging = guarded.workerStaging(handle)
                val single =
                    DocumentReadAccumulator(
                        checkCancellation = handle.progressCheck(),
                        staging = workerStaging,
                        providerHandle = handle,
                        fileBacked = shared?.forkForWorker(workerStaging),
                    )
                readSingle(single)
                single.outcome()
            }
        when (read) {
            is ProviderReadResult.Completed -> {
                guarded.commitAdopted(read.value.attachments.mapNotNull { it.sourceFile })
                committed = true
                val before = state.attachments.size
                state.merge(read.value)
                if (shared != null) {
                    admitNewDocumentToFileBudget(state, before)
                    state.attachments
                        .drop(before)
                        .mapNotNull { it.sourceFile }
                        .forEach(shared::adoptStagedFromWorker)
                }
            }
            ProviderReadResult.TimedOut -> {
                state.failures += DocumentReadFailure.UNREADABLE
                state.providerTimedOut = true
            }
            ProviderReadResult.Saturated -> state.providerSaturated = true
        }
    } finally {
        if (!committed) guarded.discardAll()
    }
}

/** Runs one bounded visual pick read on an isolated fork; caller adopts only after [FileBackedPickBudget.admit]. */
internal suspend fun readGuardedVisualOutcome(
    timeoutMs: Long,
    authority: String? = null,
    fileBacked: FileBackedPickBudget?,
    firstByteTimeoutMs: Long = timeoutMs,
    readSingle: (ProviderReadHandle, FileBackedPickBudget?) -> ImageAttachmentReadOutcome,
): ImageAttachmentReadOutcome {
    val guarded = GuardedProviderStaging()
    var committed = false
    return try {
        val read =
            runBoundedProviderRead(
                timeoutMs = timeoutMs,
                authority = authority,
                onAbandoned = { late ->
                    guarded.discardAll()
                    late.attachment?.closeSourceOffMain()
                },
                firstByteTimeoutMs = firstByteTimeoutMs,
            ) { handle ->
                val workerBudget = fileBacked?.forkForWorker(guarded.workerStaging(handle))
                readSingle(handle, workerBudget)
            }
        when (read) {
            ProviderReadResult.TimedOut -> ImageAttachmentReadOutcome(null, providerTimedOut = true)
            ProviderReadResult.Saturated -> ImageAttachmentReadOutcome(null, providerSaturated = true)
            is ProviderReadResult.Completed -> {
                val source = read.value.attachment?.sourceFile
                guarded.commitAdopted(listOfNotNull(source))
                committed = true
                read.value
            }
        }
    } finally {
        if (!committed) guarded.discardAll()
    }
}

/**
 * Queries unprepared collection item sizes concurrently under a shared aggregate wall-clock deadline so a large batch
 * containing slow or wedged providers never stalls Send acceptance serially.
 */
internal suspend fun resolveCollectionItemSizes(
    context: Context,
    request: CollectionSendRequest,
    providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
): Map<Uri, Long?> {
    val resolver = context.contentResolver
    val unprepared =
        buildSet {
            request.imageSlots.forEach { if (it.id !in request.preparedImages) add(it.uri) }
            request.documentUris.forEach { if (it !in request.preparedDocuments) add(it) }
        }
    if (unprepared.isEmpty()) return emptyMap()
    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(providerReadTimeoutMs)
    val permits = Semaphore(MAX_CONCURRENT_DRAFT_PREPARATIONS)
    return coroutineScope {
        unprepared
            .map { uri ->
                async {
                    permits.withPermit {
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                        val size =
                            if (remainingMs <= 0L) {
                                -1L
                            } else {
                                (
                                    runBoundedProviderRead(
                                        timeoutMs = remainingMs,
                                        maxTotalMs = remainingMs,
                                        authority = uri.authority,
                                    ) { handle ->
                                        resolver.queryBoundedContentSize(uri, handle)
                                    } as? ProviderReadResult.Completed
                                )?.value ?: -1L
                            }
                        uri to size.takeIf { it >= 0L }
                    }
                }
            }.awaitAll()
            .toMap()
    }
}
