package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.media.editor.CoalescingMessageDraftWriter
import dev.ipf.whitenoise.android.media.editor.MessageDraftMergeCompletion
import dev.ipf.whitenoise.android.media.editor.MessageDraftMutationResult
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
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
    ): AttachmentCollectionOperation? = synchronized(lock) { apply(operationId, transform)?.first }

    /**
     * Like [update], but waits until the journal holds the result: null when the operation is gone or the
     * journal could not record it. A chunk token must be on disk before its upload begins. Memory has already
     * advanced when the write fails, so the caller corrects it.
     */
    suspend fun updateDurably(
        operationId: String,
        transform: (AttachmentCollectionOperation) -> AttachmentCollectionOperation,
    ): AttachmentCollectionOperation? {
        val (next, effect) = synchronized(lock) { apply(operationId, transform) } ?: return null
        return next.takeIf { withContext(Dispatchers.IO) { effect.get() } }
    }

    /** Applies one transition in memory and queues its journal effect; the caller holds [lock]. */
    private fun apply(
        operationId: String,
        transform: (AttachmentCollectionOperation) -> AttachmentCollectionOperation,
    ): Pair<AttachmentCollectionOperation, Future<Boolean>>? {
        val next = state.value[operationId]?.let(transform) ?: return null
        val effect =
            if (next.phase == CollectionOperationPhase.FINISHED && !next.needsStoredDraftCleanup) {
                state.update { it - operationId }
                journaled {
                    journal.delete(next.accountRef, next.groupIdHex, next.id)
                    true
                }
            } else {
                state.update { it + (operationId to next) }
                journaled { journal.write(next) }
            }
        return next to effect
    }

    /** Forgets one operation and its record, after an explicit discard or a lost destination. */
    fun discard(operationId: String) {
        synchronized(lock) {
            val removed = state.value[operationId]?.takeIf { it.canDiscard } ?: return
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
                return
            }
            state.update { it - operationId }
            journaled {
                journal.delete(removed.accountRef, removed.groupIdHex, removed.id)
                true
            }
        }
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
                AttachmentCollectionRegistry(journal)
            }
        }

/** Owns queued UI-open notification cleanup across rapid conversation transitions. */
internal class ConversationOpenNotificationDismissalCoordinator(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val presenter: LocalNotificationPresenter,
) {
    private val lifetime = StalenessGuard()

    /** Invalidates cleanup queued by every earlier visible-conversation transition. */
    fun invalidate() {
        lifetime.advance()
    }

    /** Captures the opening boundary synchronously, then cancels its cards off main. */
    fun dismiss(
        accountRef: String?,
        groupIdHex: String?,
    ) {
        val target = conversationOpenDismissalTarget(accountRef, groupIdHex) ?: return
        val generation = lifetime.capture()
        val request = presenter.captureConversationDismissal(target.accountRef, target.groupIdHex) ?: return
        scope.launch(dispatcher) {
            presenter.dismissConversationMessages(request, dispatcher) { lifetime.isCurrent(generation) }
        }
    }
}

/** Optional conversation header shortcuts; each one reuses the chat details action of the same name. */
internal enum class HeaderShortcut { Search, MuteUnmute, ReadAloud, Members, AddMembers, Agent }

/** Device-wide header shortcut choice: ordered, empty by default. */
internal class HeaderShortcutPreferences(
    private val preferences: SharedPreferences,
) {
    var shortcuts by mutableStateOf(read())
        private set

    /** Adds a shortcut at the end or removes it. */
    fun toggle(shortcut: HeaderShortcut) {
        write(if (shortcut in shortcuts) shortcuts - shortcut else shortcuts + shortcut)
    }

    /** Saves [next] in order and republishes it through the same filter as a cold read. */
    private fun write(next: List<HeaderShortcut>) {
        preferences.edit().putString(KEY, next.joinToString(",") { it.name }).apply()
        shortcuts = read()
    }

    /** Unknown or duplicate saved names are dropped so a corrupt value cannot repeat or invent a button. */
    private fun read(): List<HeaderShortcut> {
        val stored = runCatching { preferences.getString(KEY, null) }.getOrNull().orEmpty()
        return stored
            .split(',')
            .mapNotNull { name -> HeaderShortcut.entries.firstOrNull { it.name == name } }
            .distinct()
    }

    companion object {
        private const val KEY = "conversation_header_shortcuts"
    }
}

private val headerShortcutHolders = WeakHashMap<WhiteNoiseAppState, HeaderShortcutPreferences>()

/** One shared header shortcut choice per app state, so the chat header and its settings list stay in step. */
internal val WhiteNoiseAppState.headerShortcutPreferences: HeaderShortcutPreferences
    get() =
        synchronized(headerShortcutHolders) {
            headerShortcutHolders.getOrPut(this) { HeaderShortcutPreferences(preferences) }
        }

/**
 * Starts each cold shell session in a disjoint generation range while remaining
 * saveable across activity and process-state restoration. The sign bit also
 * prevents collision with legacy zero-based generations already on disk.
 */
internal fun newAttachmentOpenNavigationGeneration(sessionId: UUID = UUID.randomUUID()): Long =
    (sessionId.mostSignificantBits xor sessionId.leastSignificantBits) or Long.MIN_VALUE

/** Null route slots never constitute the same visible conversation. */
internal fun attachmentOpenChatSelectionMatches(
    selectedChatId: String?,
    controllerChatId: String?,
): Boolean = selectedChatId != null && controllerChatId != null && selectedChatId == controllerChatId

/** The exact visible conversation session allowed to dispatch a persisted attachment open. */
internal data class AttachmentOpenDestination(
    val accountRef: String,
    val groupIdHex: String,
    val navigationGeneration: Long,
) {
    fun matches(request: AttachmentTransferRequest): Boolean =
        accountRef == request.accountRef &&
            groupIdHex.equals(request.groupIdHex, ignoreCase = true)
}

/** A transfer identity plus the navigation session in which the user tapped it. */
internal data class AttachmentOpenRequest(
    val transferRequest: AttachmentTransferRequest,
    val navigationGeneration: Long,
) {
    val destination: AttachmentOpenDestination
        get() =
            AttachmentOpenDestination(
                accountRef = transferRequest.accountRef,
                groupIdHex = transferRequest.groupIdHex,
                navigationGeneration = navigationGeneration,
            )
}

internal fun attachmentOpenDestinationVisible(
    selectedDestination: AttachmentOpenDestination?,
    request: AttachmentOpenRequest,
    appInForeground: Boolean,
    activeAccountRef: String?,
    activeGroupIdHex: String?,
): Boolean =
    appInForeground &&
        selectedDestination == request.destination &&
        activeAccountRef == request.transferRequest.accountRef &&
        activeGroupIdHex?.equals(request.transferRequest.groupIdHex, ignoreCase = true) == true

/** Identity of one native draft attachment whose explicit removal is still in flight. */
internal data class DraftAttachmentRemovalKey(
    val accountRef: String,
    val groupIdHex: String,
    val attachmentId: String,
)

/**
 * Process-owned removal intent shared across composer instances. A composer can
 * disappear during native cleanup; a replacement must not restore the same
 * attachment until that cleanup has actually completed.
 */
internal class DraftAttachmentRemovalTombstones {
    private val pending = mutableMapOf<DraftAttachmentRemovalKey, Int>()

    /** Records user intent before asynchronous native cleanup starts. */
    @Synchronized
    fun begin(
        accountRef: String,
        groupIdHex: String,
        attachmentId: String,
    ): DraftAttachmentRemovalKey =
        DraftAttachmentRemovalKey(accountRef, groupIdHex, attachmentId).also { key ->
            pending[key] = pending.getOrDefault(key, 0) + 1
        }

    /** Releases one removal ticket without unblocking any overlapping cleanup for the same attachment. */
    @Synchronized
    fun complete(key: DraftAttachmentRemovalKey) {
        val remaining = pending.getOrDefault(key, 0) - 1
        if (remaining > 0) pending[key] = remaining else pending -= key
    }

    /** Returns attachment ids a new composer instance must exclude from restoration. */
    @Synchronized
    fun attachmentIds(
        accountRef: String,
        groupIdHex: String,
    ): Set<String> =
        pending.keys
            .asSequence()
            .filter { it.accountRef == accountRef && it.groupIdHex == groupIdHex }
            .mapTo(mutableSetOf(), DraftAttachmentRemovalKey::attachmentId)
}

/** Both Android intake paths reject a merge completion after a newer edit or accepted send. */
internal fun CoalescingMessageDraftWriter.hydrateMergedDraft(
    store: DraftStore,
    accountRef: String,
    groupIdHex: String,
    completion: MessageDraftMergeCompletion,
    onHydrated: () -> Unit,
) {
    if (completion.result !is MessageDraftMutationResult.Success) return
    val generation = completion.generation ?: return
    runHydrationIfCurrent(accountRef, groupIdHex, generation) {
        completion.contentForHydration?.let { content ->
            store.hydrate(
                accountRef,
                groupIdHex,
                content,
                completion.draftedAtMs ?: System.currentTimeMillis(),
                replaceExisting = true,
            )
            onHydrated()
        }
    }
}
