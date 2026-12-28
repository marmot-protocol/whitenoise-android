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
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Process-wide owner of collection sends. Operations live here rather than in a screen, so rotation,
 * activity recreation and backgrounding keep them; every change is mirrored to the metadata journal so a
 * restarted process can recover them. A finished, discarded or invalidated operation leaves both at once.
 *
 * Transitions change the in-memory state at once, on the caller's thread, and queue their journal effect on
 * one background thread in the same order, so no caller encodes or writes the journal on the main thread and
 * a write from an earlier transition can never land after a later deletion.
 */
internal class AttachmentCollectionRegistry(
    private val journal: AttachmentCollectionJournal,
    private val onDraftOriginalsReleased: (accountRef: String, groupIdHex: String) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val state = MutableStateFlow<Map<String, AttachmentCollectionOperation>>(emptyMap())

    // Orders each transition's state change with the queuing of its journal effect.
    private val lock = Any()
    val admissions = CollectionAdmissionFence(lock)

    /** Every live operation by id. */
    val operations: StateFlow<Map<String, AttachmentCollectionOperation>> = state.asStateFlow()

    /** The current time, shared with the runner so journal timestamps agree. */
    fun now(): Long = clock()

    /**
     * Adds [operation] and journals it; false when the journal could not hold it, and the operation is removed
     * again. Blocks on the journal, so it is called off the main thread.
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
                old to journaled { journal.write(operation) }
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
            ?.also { it.notifyOriginalRelease(onDraftOriginalsReleased) }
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
        transition.notifyOriginalRelease(onDraftOriginalsReleased)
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
        val effect =
            if (!remainsRegistered) {
                state.update { it - operationId }
                journaled {
                    journal.delete(next.accountRef, next.groupIdHex, next.id)
                    true
                }
            } else {
                state.update { it + (operationId to next) }
                journaled { journal.write(next) }
            }
        return AppliedTransition(next, effect, releasedStoredOriginals(before, next, remainsRegistered))
    }

    /** Discards a collection and reports whether releasing its draft originals refreshed the composer. */
    fun discard(operationId: String): Boolean {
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
                    state.update { it - operationId }
                    val effect =
                        journaled {
                            journal.delete(removed.accountRef, removed.groupIdHex, removed.id)
                            true
                        }
                    AppliedTransition(
                        removed,
                        effect,
                        releasedStoredOriginals(removed, removed, remainsRegistered = false),
                    )
                }
            } ?: return false
        transition.notifyOriginalRelease(onDraftOriginalsReleased)
        return transition.releasedDraftOriginals
    }

    /** Forgets every operation of a conversation whose destination is no longer valid. */
    fun invalidateConversation(
        accountRef: String,
        groupIdHex: String,
    ) {
        synchronized(lock) {
            admissions.invalidate(accountRef, groupIdHex)
            state.update { current ->
                current.filterValues { it.accountRef != accountRef || it.groupIdHex != groupIdHex }
            }
            journaled {
                journal.deleteConversation(accountRef, groupIdHex)
                true
            }
        }
    }

    /** Forgets every operation of a signed-out account. */
    fun forgetAccount(accountRef: String) {
        synchronized(lock) {
            admissions.invalidate(accountRef)
            state.update { current -> current.filterValues { it.accountRef != accountRef } }
            journaled {
                journal.deleteAccount(accountRef)
                true
            }
        }
    }

    /**
     * Journaled operations of one conversation that this process does not already run, with expired
     * records swept first, read after every queued effect. Blocks, so it is called off the main thread.
     */
    fun journaledFor(
        accountRef: String,
        groupIdHex: String,
    ): List<AttachmentCollectionOperation> {
        synchronized(lock) {
            state.update { current ->
                current.filterValues {
                    val sameChat = it.accountRef == accountRef && it.groupIdHex == groupIdHex
                    val deferred = it.cleanupOnly && it.paused && !it.needsStoredDraftCleanup
                    !(sameChat && deferred)
                }
            }
        }
        val records =
            JOURNAL_EFFECTS
                .submit(
                    Callable {
                        val liveIds = state.value.keys
                        journal.sweepExpired(liveIds)
                        journal.read(accountRef, groupIdHex, liveIds)
                    },
                ).get()
        val live = state.value.keys
        return records.filter { it.id !in live }
    }

    /** Runs the early-startup cache sweep behind any in-flight journal effects. Call from I/O. */
    fun sweepExpired() {
        journaled {
            journal.sweepExpired(state.value.keys)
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
                        if (operation.id in state.value || !admissions.accept(admission, operation)) {
                            false
                        } else {
                            state.update { it + (operation.id to operation) }
                            true
                        }
                    }
            }
        return withContext(Dispatchers.IO) { effect.get() }
    }

    /** One applied change and the draft and journal work that may follow it. */
    private data class AppliedTransition(
        val operation: AttachmentCollectionOperation,
        val journalEffect: Future<Boolean>,
        val releasedDraftOriginals: Boolean,
    ) {
        /** Invalidates the shelf after updating its ownership. Call outside the registry lock. */
        fun notifyOriginalRelease(notify: (accountRef: String, groupIdHex: String) -> Unit) {
            if (releasedDraftOriginals) notify(operation.accountRef, operation.groupIdHex)
        }
    }
}

/** Detects a persisted original that the transition stops hiding, including picks sharing one native ID. */
private fun releasedStoredOriginals(
    before: AttachmentCollectionOperation,
    after: AttachmentCollectionOperation,
    remainsRegistered: Boolean,
): Boolean {
    if (before.isReplyDraftCleanup || (remainsRegistered && before.items === after.items)) return false
    val hiddenBefore = before.items.hiddenStoredOriginals()
    if (hiddenBefore.isEmpty()) return false
    val hiddenAfter = if (remainsRegistered) after.items.hiddenStoredOriginals() else emptySet()
    return after.items.any { item ->
        val source = item.storedDraft
        source != null &&
            !source.consumed &&
            item.state != CollectionItemState.PUBLISHED &&
            source.attachmentId in hiddenBefore &&
            source.attachmentId !in hiddenAfter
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
    }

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

    /** Invalidates staged work for one removed chat, or every chat when the account leaves. */
    fun invalidate(
        accountRef: String,
        groupIdHex: String? = null,
    ) {
        synchronized(lock) {
            preparing.removeAll { it.accountRef == accountRef && (groupIdHex == null || it.groupIdHex == groupIdHex) }
        }
    }
}

// One thread for every registry's journal effects, so each registry's effects run in the order it queued them.
private val JOURNAL_EFFECTS =
    Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "attachment-collection-journal").apply { isDaemon = true }
    }

/** Queues [effect] behind every earlier one; a failure counts as not recorded. */
private fun journaled(effect: () -> Boolean): Future<Boolean> {
    val task = Callable { runCatching(effect).getOrDefault(false) }
    return JOURNAL_EFFECTS.submit(task)
}

/** Waits until every journal effect queued so far has run; tests use it before reading the files. */
internal fun awaitAttachmentCollectionJournal() {
    journaled { true }.get()
}

private val resumingCollections = mutableSetOf<String>()

/** Claims the resume of [operationId]; false while another resume of it is still in progress. */
internal fun claimCollectionResume(operationId: String): Boolean {
    synchronized(resumingCollections) {
        return resumingCollections.add(operationId)
    }
}

/** Ends a resume claim once the operation is no longer paused, or the resume gave up. */
internal fun releaseCollectionResume(operationId: String) {
    synchronized(resumingCollections) { resumingCollections.remove(operationId) }
}

private val registries = WeakHashMap<WhiteNoiseAppState, AttachmentCollectionRegistry>()

/** This app state's collection registry, journaling under the app's no-backup directory. */
internal val WhiteNoiseAppState.attachmentCollections: AttachmentCollectionRegistry
    get() =
        synchronized(registries) {
            registries.getOrPut(this) {
                val sources = CollectionDraftSourceFiles(appContext.cacheDir)
                val journal = AttachmentCollectionJournal(appContext.noBackupFilesDir, draftSources = sources)
                val owner = WeakReference(this)
                AttachmentCollectionRegistry(
                    journal,
                    onDraftOriginalsReleased = { accountRef, groupIdHex ->
                        owner.get()?.retainedConversationStates?.recordNativeComposerCleanup(accountRef, groupIdHex)
                    },
                )
            }
        }
