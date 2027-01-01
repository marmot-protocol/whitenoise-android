package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Process-wide owner of collection sends. Operations live here rather than in a screen, so rotation,
 * activity recreation and backgrounding keep them; every change is mirrored to the metadata journal so a
 * restarted process can recover them. A finished, discarded or invalidated operation leaves both at once.
 *
 * Transitions change the in-memory state at once, on the caller's thread, and queue their journal effect on
 * one background thread in the same order, so no caller encodes or writes the journal on the main thread and
 * a write from an earlier transition can never land after a later deletion.
 */
@Suppress("TooManyFunctions") // Single serialized owner for collection send state and journal cleanup.
internal class AttachmentCollectionRegistry(
    private val journal: AttachmentCollectionJournal,
    onDraftOriginalsReleased: (accountRef: String, groupIdHex: String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val state = MutableStateFlow<Map<String, AttachmentCollectionOperation>>(emptyMap())

    /** Wakes idle runners on a switch, even if the same account is active again when they resume. */
    val sessionChanges = MutableStateFlow(0L)

    // Orders each transition's state change with the queuing of its journal effect.
    private val lock = Any()
    val draftReleaseJournal = CollectionDraftReleaseJournal(lock, journal, onDraftOriginalsReleased)
    val admissions = CollectionAdmissionFence(lock)
    val retiredDictations = RetiredCollectionDictations(lock)

    /** A paused operation may still be finishing a seed or upload. Only its runner holds this per-send lock. */
    val runners = KeyedMutexPool()

    /** Every live operation by id. */
    val operations: StateFlow<Map<String, AttachmentCollectionOperation>> = state.asStateFlow()
    val discards = CollectionDiscardTargets(lock, state)

    /** The current time, shared with the runner so journal timestamps agree. */
    fun now(): Long = clock()

    /**
     * Adds [operation] and journals it; false when the journal could not hold it or cleanup already deleted a camera,
     * paste or copied file it reads, and the operation is removed again. Blocks on the journal. Call off Main.
     */
    fun start(
        operation: AttachmentCollectionOperation,
        admission: CollectionAdmission? = null,
        canStart: () -> Boolean = { true },
    ): Boolean {
        // Live before its record exists, so a concurrent restore never adopts and deletes it as a stray record.
        val provisional = operation.copy(admitting = true)
        val (previous, effect) =
            synchronized(lock) {
                if (!canStart() || (admission != null && !admissions.accept(admission, operation))) return false
                val old = state.value[operation.id]
                state.update { it + (operation.id to provisional) }
                old to draftReleaseJournal.queueWrite(operation, keepRecord = true, checkSources = true)
            }
        val written = effect.get()
        return synchronized(lock) {
            val current = state.value
            if (current[operation.id] !== provisional) return@synchronized false
            state.value =
                when {
                    written -> current + (operation.id to operation)
                    // An earlier attempt may still have a durable token under this ID.
                    previous != null -> current + (operation.id to previous)
                    else -> current - operation.id
                }
            written
        }
    }

    /**
     * Applies [transform] to one operation and queues its journal effect. A finished operation is removed
     * once any pending native draft cleanup completes. Returns the result, or null when the operation is gone.
     */
    fun update(
        operationId: String,
        transform: (AttachmentCollectionOperation) -> AttachmentCollectionOperation,
    ): AttachmentCollectionOperation? =
        synchronized(lock) { apply(operationId, transform) }
            ?.operation

    /**
     * Like [update], but waits until the journal holds the result: null when the operation is gone or the
     * journal could not record it. A chunk token must be on disk before its upload begins. Memory has already
     * advanced when the write fails, so the caller corrects it.
     */
    suspend fun updateDurably(
        operationId: String,
        transform: (AttachmentCollectionOperation) -> AttachmentCollectionOperation,
    ): AttachmentCollectionOperation? {
        val transition = synchronized(lock) { apply(operationId, transform) } ?: return null
        val (next, effect) = transition
        return next.takeIf { withContext(Dispatchers.IO) { effect.get() } }
    }

    /** Applies one transition in memory and queues its journal effect; the caller holds [lock]. */
    private fun apply(
        operationId: String,
        transform: (AttachmentCollectionOperation) -> AttachmentCollectionOperation,
    ): AppliedTransition? {
        val before = state.value[operationId] ?: return null
        val next = transform(before)
        val remainsRegistered = next.phase != CollectionOperationPhase.FINISHED || next.needsStoredDraftCleanup
        val released = releasedStoredOriginals(before, next, remainsRegistered)
        val effect = draftReleaseJournal.queueWrite(next, remainsRegistered, released)
        if (!remainsRegistered) discards.retire(next)
        if (next.chunks.any { it.carriesCaption && it.state == CollectionChunkState.ACCEPTED }) {
            before.liveCaption?.recordAcceptance()
        }
        state.update { if (remainsRegistered) it + (operationId to next) else it - operationId }
        return AppliedTransition(next, effect, released.isNotEmpty())
    }

    /** Rollback keeps the composer's originals. Returns whether durable release will refresh the composer. */
    fun discard(
        operationId: String,
        keepOriginals: Boolean = false,
    ): Boolean {
        val transition =
            synchronized(lock) {
                val removed = state.value[operationId]?.takeIf { it.canDiscard } ?: return false
                if (removed.needsStoredDraftCleanup) {
                    apply(operationId) { current ->
                        current.chunks.fold(current) { op, chunk ->
                            op.withChunkState(
                                chunk.id,
                                CollectionChunkState.CANCELLED,
                                CollectionItemState.CANCELLED,
                                now(),
                            )
                        }
                    }
                } else {
                    val released = releasedStoredOriginals(removed, removed, remainsRegistered = false)
                    val effect = draftReleaseJournal.queueWrite(removed, false, released, keepOriginals)
                    // Discard abandons the remaining files, but cannot claim an active or accepted upload.
                    discards.retire(removed.cancelUnaccepted(now()))
                    state.update { it - operationId }
                    AppliedTransition(removed, effect, released.isNotEmpty())
                }
            }
        return transition?.releasedDraftOriginals == true
    }

    /**
     * A read-only chat stops new preparations. A recorded token can still be accepted, so its operation and
     * journal must survive to settle the draft. Only a committed deletion forgets the entire conversation.
     */
    fun invalidateConversation(
        accountRef: String,
        groupIdHex: String,
        deleted: Boolean = false,
        retired: Boolean = false,
    ) {
        synchronized(lock) {
            admissions.invalidate(accountRef, groupIdHex, removed = deleted)
            if (!deleted) {
                if (retired) retiredDictations.retire(accountRef, groupIdHex)
                state.value.values
                    .filter { it.accountRef == accountRef && it.groupIdHex == groupIdHex }
                    .filter { send ->
                        send.sentEarly || send.chunks.any { !it.state.isSettled && it.clientToken == null }
                    }.forEach { send ->
                        apply(send.id) { it.onReadOnlyChat(retired, now()) }
                    }
                if (retired) {
                    journaled {
                        val protectedIds = draftReleaseJournal.protect { state.value.keys }
                        journal.discardRetiredSends(accountRef, groupIdHex, protectedIds)
                        true
                    }
                }
                return
            }
            retiredDictations.forget(accountRef, groupIdHex)
            draftReleaseJournal.forget(accountRef, groupIdHex)
            state.update { current ->
                current.filterValues { it.accountRef != accountRef || it.groupIdHex != groupIdHex }
            }
            journaled {
                journal.deleteConversation(accountRef, groupIdHex)
                true
            }
        }
    }

    /** Forgets every operation of a signed-out account; the result reports whether its records left the disk. */
    fun forgetAccount(accountRef: String): Future<Boolean> =
        synchronized(lock) {
            admissions.invalidate(accountRef, removed = true)
            retiredDictations.forget(accountRef)
            draftReleaseJournal.forget(accountRef)
            state.update { current -> current.filterValues { it.accountRef != accountRef } }
            journaled { journal.deleteAccount(accountRef) }
        }

    /**
     * Runs [effect] on the journal thread with the originals still named after every queued effect and those of
     * sends waiting for their first write, or null when unreadable. No send can be journaled between that read and a
     * deletion. Blocks; call from I/O, and do not call back into the registry from [effect].
     */
    fun <T> withJournaledOriginals(effect: (Set<String>?) -> T): T =
        onAttachmentCollectionJournal {
            val admitting =
                state.value.values
                    .filter { it.admitting }
                    .flatMap { it.items }
            // Keeping a name too many is harmless, so any URI's last segment counts.
            effect(journal.originalNames()?.plus(admitting.map { it.uri.substringAfterLast('/') }))
        }

    /**
     * Journaled operations of one conversation that this process does not already run, with expired
     * records swept first, read after every queued effect. Blocks, so it is called off the main thread.
     */
    fun journaledFor(
        accountRef: String,
        groupIdHex: String,
    ): List<AttachmentCollectionOperation> {
        val pendingRead =
            synchronized(lock) {
                state.update { current ->
                    current.filterValues {
                        val sameChat = it.accountRef == accountRef && it.groupIdHex == groupIdHex
                        val deferred = it.cleanupOnly && it.paused && !it.needsStoredDraftCleanup
                        !(sameChat && deferred)
                    }
                }
                val retry = draftReleaseJournal.captureRetry(accountRef, groupIdHex)
                JOURNAL_EFFECTS.submit(
                    Callable {
                        retry()
                        val protectedIds = draftReleaseJournal.protect { state.value.keys }
                        journal.sweepExpired(protectedIds)
                        journal.read(accountRef, groupIdHex, protectedIds)
                    },
                )
            }
        val records = pendingRead.get()
        val protectedIds = draftReleaseJournal.protect { state.value.keys }
        return records.filter { it.id !in protectedIds }
    }

    /** Runs the early-startup cache sweep behind any in-flight journal effects. Call from I/O. */
    fun sweepExpired() {
        journaled {
            journal.sweepExpired(draftReleaseJournal.protect { state.value.keys })
            true
        }.get()
    }

    /** Publishes a restore only if its record survived while MDK was being queried. */
    suspend fun adopt(
        operation: AttachmentCollectionOperation,
        admission: CollectionAdmission,
    ): Boolean {
        val effect =
            journaled {
                journal.contains(operation) &&
                    synchronized(lock) {
                        if (
                            operation.id in state.value ||
                            draftReleaseJournal.holds(operation.id) ||
                            !admissions.accept(admission, operation)
                        ) {
                            false
                        } else {
                            state.update { it + (operation.id to operation) }
                            true
                        }
                    }
            }
        return withContext(Dispatchers.IO) { effect.get() }
    }

    /** One applied change and its queued journal result. */
    private data class AppliedTransition(
        val operation: AttachmentCollectionOperation,
        val journalEffect: Future<Boolean>,
        val releasedDraftOriginals: Boolean,
    )
}

/** Protects pending draft releases and terminal deletions until the journal acknowledges them. */
internal class CollectionDraftReleaseJournal(
    private val lock: Any,
    private val journal: AttachmentCollectionJournal,
    private val onDraftOriginalsReleased: (accountRef: String, groupIdHex: String) -> Unit,
) {
    private val pendingReleases = mutableMapOf<String, PendingRelease>()
    private var journalSequence = 0L

    /** Originals still named by the last recoverable version of a collection. */
    fun ownedOriginals(
        accountRef: String,
        groupIdHex: String,
    ): Set<String> =
        synchronized(lock) {
            pendingReleases.values
                .filter { it.matches(accountRef, groupIdHex) }
                .flatMapTo(HashSet()) { it.heldThrough.keys }
        }

    /** A terminal operation with an unrecorded release is still protected from journal restore and expiry. */
    fun protect(liveIds: () -> Set<String>): Set<String> = synchronized(lock) { liveIds() + pendingReleases.keys }

    /** Indicates whether an unrecorded release prevents adopting a stale record for this ID. */
    fun holds(operationId: String): Boolean = synchronized(lock) { operationId in pendingReleases }

    /** Release draft ownership on sign-out, but keep retrying terminal unlinks without the original payload. */
    fun forget(
        accountRef: String,
        groupIdHex: String? = null,
    ) {
        synchronized(lock) {
            pendingReleases.values.removeAll { pending ->
                val write = pending.latest
                val matches = write.account == accountRef && (groupIdHex == null || write.group == groupIdHex)
                if (matches) pending.heldThrough.clear()
                matches && write.record != null
            }
        }
    }

    /** Queues one ordered write while the registry lock prevents changes to operation ownership. */
    fun queueWrite(
        operation: AttachmentCollectionOperation,
        keepRecord: Boolean,
        released: Set<String> = emptySet(),
        keepOriginals: Boolean = false,
        checkSources: Boolean = false,
    ): Future<Boolean> {
        val write = JournalWrite(operation, keepRecord, ++journalSequence, keepOriginals)
        // Protect every terminal deletion until unlink succeeds, even when no draft originals need release.
        val pending =
            pendingReleases[operation.id] ?: if (keepRecord && released.isEmpty()) null else PendingRelease(write)
        if (pending != null) {
            pending.latest = write
            released.forEach { pending.heldThrough[it] = write.sequence }
            pendingReleases[operation.id] = pending
        }
        return journaled { (!checkSources || journal.holdsSources(operation)) && persist(write) }
    }

    /** A successful write acknowledges only the releases already captured when that write was queued. */
    private fun persist(write: JournalWrite): Boolean {
        val saved =
            runCatching {
                write.record?.let(journal::write)
                    ?: journal.delete(write.account, write.group, write.id, write.keepOriginals)
            }.getOrDefault(false)
        if (!saved) {
            scheduleRetry(write)
            return false
        }
        val released =
            synchronized(lock) {
                val pending = pendingReleases[write.id] ?: return@synchronized false
                val changed = pending.heldThrough.values.removeAll { it <= write.sequence }
                // An earlier write cannot acknowledge a later deletion with no originals of its own.
                if (pending.latest === write && pending.heldThrough.isEmpty()) pendingReleases.remove(write.id)
                changed
            }
        if (released) onDraftOriginalsReleased(write.account, write.group)
        return true
    }

    /** Reattempts a blocked release without needing another composer restore to wake it. */
    private fun scheduleRetry(write: JournalWrite) {
        val delayMillis =
            synchronized(lock) {
                val pending = pendingReleases[write.id] ?: return
                if (pending.latest !== write || write.retryScheduled) return
                write.retryScheduled = true
                write.retryDelayMillis.also { write.retryDelayMillis = (it * 2).coerceAtMost(RELEASE_RETRY_MAX_MILLIS) }
            }
        JOURNAL_EFFECTS.schedule({
            // Retry this exact write on the ordered queue. A superseding transition queues its own write.
            val stillLatest =
                synchronized(lock) {
                    write.retryScheduled = false
                    pendingReleases[write.id]?.latest === write
                }
            if (stillLatest) persist(write)
        }, delayMillis, TimeUnit.MILLISECONDS)
    }

    /** Captures releases for the ordered restore read to retry if an earlier queued write failed. */
    fun captureRetry(
        accountRef: String,
        groupIdHex: String,
    ): () -> Unit {
        val queued =
            synchronized(lock) {
                pendingReleases.values.filter { it.matches(accountRef, groupIdHex) }.map { it.latest }
            }
        return {
            queued.forEach { write ->
                val retry = synchronized(lock) { pendingReleases[write.id]?.latest === write }
                if (retry) runCatching { persist(write) }
            }
        }
    }

    private class JournalWrite(
        operation: AttachmentCollectionOperation,
        keepRecord: Boolean,
        val sequence: Long,
        val keepOriginals: Boolean,
    ) {
        val account = operation.accountRef
        val group = operation.groupIdHex
        val id = operation.id
        val record = operation.takeIf { keepRecord }
        var retryDelayMillis = RELEASE_RETRY_INITIAL_MILLIS
        var retryScheduled = false
    }

    private class PendingRelease(
        var latest: JournalWrite,
    ) {
        val heldThrough = mutableMapOf<String, Long>()

        /** The chat that owns these originals until the next successful journal change. */
        fun matches(
            accountRef: String,
            groupIdHex: String,
        ): Boolean = latest.account == accountRef && latest.group == groupIdHex
    }
}

/** Detects a persisted original that the transition stops hiding, including picks sharing one native ID. */
private fun releasedStoredOriginals(
    before: AttachmentCollectionOperation,
    after: AttachmentCollectionOperation,
    remainsRegistered: Boolean,
): Set<String> {
    if (before.isReplyDraftCleanup || (remainsRegistered && before.items === after.items)) return emptySet()
    val hiddenBefore = before.items.hiddenStoredOriginals()
    if (hiddenBefore.isEmpty()) return emptySet()
    val hiddenAfter = if (remainsRegistered) after.items.hiddenStoredOriginals() else emptySet()
    return after.items.mapNotNullTo(HashSet()) { item ->
        item.storedDraft
            ?.takeIf { source ->
                !source.consumed &&
                    item.state != CollectionItemState.PUBLISHED &&
                    source.attachmentId in hiddenBefore &&
                    source.attachmentId !in hiddenAfter
            }?.attachmentId
    }
}

/** Mirrors the stored ID ownership used by the composer for ordinary collections. */
private fun List<CollectionItem>.hiddenStoredOriginals(): Set<String> =
    mapNotNullTo(HashSet()) { item ->
        item.storedDraft?.attachmentId?.takeUnless {
            item.state == CollectionItemState.CANCELLED || item.state == CollectionItemState.SKIPPED
        }
    }

/** Whether a current collection still owns native originals that an unrelated send must preserve. */
internal fun WhiteNoiseAppState.hasCollectionDrafts(
    account: String,
    group: String,
): Boolean =
    attachmentCollections.operations.value.values.any { operation ->
        operation.accountRef == account &&
            operation.groupIdHex == group &&
            operation.items.any { it.storedDraft?.consumed == false }
    } ||
        attachmentCollections.draftReleaseJournal.ownedOriginals(account, group).isNotEmpty()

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

private const val RELEASE_RETRY_INITIAL_MILLIS = 1_000L
private const val RELEASE_RETRY_MAX_MILLIS = 30_000L

// One thread for every registry's journal effects, so each registry's effects run in the order it queued them.
@Suppress("MissingUseCall") // The app process owns the shared executor until exit.
private val JOURNAL_EFFECTS =
    ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "attachment-collection-journal").apply { isDaemon = true }
    }

/** Queues [effect] behind every earlier one; a failure counts as not recorded. */
private fun journaled(effect: () -> Boolean): Future<Boolean> {
    val task = Callable { runCatching(effect).getOrDefault(false) }
    return JOURNAL_EFFECTS.submit(task)
}

/** Runs [block] on the journal thread, after every queued effect and before any later one. Blocks; call from I/O. */
internal fun <T> onAttachmentCollectionJournal(block: () -> T): T = JOURNAL_EFFECTS.submit(Callable(block)).get()

/** Waits until every journal effect queued so far has run; tests use it before reading the files. */
internal fun awaitAttachmentCollectionJournal() {
    journaled { true }.get()
}

private val registries = WeakHashMap<WhiteNoiseAppState, AttachmentCollectionRegistry>()

/** Notify only an existing registry, without opening a journal for accounts that never sent a collection. */
internal fun WhiteNoiseAppState.notifyCollectionSessionChange() {
    val registry = synchronized(registries) { registries[this] } ?: return
    registry.sessionChanges.value = mediaUploadSessionEpoch()
}

/** This app state's collection registry, journaling under the app's no-backup directory. */
internal val WhiteNoiseAppState.attachmentCollections: AttachmentCollectionRegistry
    get() =
        synchronized(registries) {
            registries.getOrPut(this) {
                val sources = CollectionDraftSourceFiles(appContext)
                val journal = AttachmentCollectionJournal(appContext.noBackupFilesDir, draftSources = sources)
                val owner = WeakReference(this)
                AttachmentCollectionRegistry(
                    journal,
                    onDraftOriginalsReleased = { accountRef, groupIdHex ->
                        owner.get()?.let { app ->
                            app.launchMutation {
                                app.retainedConversationStates.recordRetainedNativeComposerCleanup(
                                    accountRef,
                                    groupIdHex,
                                )
                            }
                        }
                    },
                )
            }
        }
