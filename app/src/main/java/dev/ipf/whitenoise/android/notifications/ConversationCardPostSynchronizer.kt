package dev.ipf.whitenoise.android.notifications

import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.state.StalenessGuard
import java.util.UUID

internal enum class ConversationCardOp {
    SHOW_NOTIFY,
    SHOW_ENRICH,
    REFRESH_CONTACT_NAME,
    DISMISS_CANCEL,
    MARK_REPLY_HANDLED,
    MARK_REPLY_FAILED,
    MARK_READ_BLOCKED,
    CANCEL_IF_SAME_GENERATION,
}

internal enum class ConversationCardBarrier {
    AFTER_REGISTER,
    AFTER_READ,
    BEFORE_WRITE,
    AFTER_WRITE,
    BEFORE_PLATFORM_WRITE,
}

internal data class ConversationCardShowToken(
    val notificationTag: String,
    val notificationId: Int,
    val conversationScope: ConversationCardScope,
    val dismissalGeneration: Long,
    val sweepGeneration: Long,
    val showGeneration: Long,
    val notificationGeneration: NotificationCardGeneration,
)

/** Account and conversation identity used to invalidate opaque in-flight cards. */
internal data class ConversationCardScope(
    val accountRef: String,
    val groupIdHex: String,
)

@VisibleForTesting
internal interface ConversationCardTestHook {
    fun onAwaitingLock(
        op: ConversationCardOp,
        notificationTag: String,
        notificationId: Int,
    ) {}

    fun onLockAcquired(
        op: ConversationCardOp,
        notificationTag: String,
        notificationId: Int,
    ) {}

    fun onBarrier(
        op: ConversationCardOp,
        barrier: ConversationCardBarrier,
        notificationTag: String,
        notificationId: Int,
    ) {}

    fun onLockReleased(
        op: ConversationCardOp,
        notificationTag: String,
        notificationId: Int,
    ) {}
}

private data class NotificationCardKey(
    val tag: String,
    val id: Int,
)

// Serializes read/modify/notify and compare/cancel on a single conversation
// message card (tag, id) across every LocalNotificationPresenter instance.
// Striped locks avoid unbounded per-conversation state.
internal object ConversationCardPostSynchronizer {
    /** Starts the tag a message still waiting to be posted registers under. No posted card uses it. */
    const val WAIT_TAG_PREFIX = "candidate:"
    private const val STRIPE_COUNT = 64
    private val stripes = Array(STRIPE_COUNT) { Any() }

    // This registry contains only currently preparing posts and their bounded
    // detached enrichment. Completion always removes the final registration,
    // so dismissal ordering adds no durable cache.
    private val inFlightShowsLock = Any()
    private val inFlightShows = mutableMapOf<NotificationCardKey, InFlightShowState>()

    /** Advances with each sweep of expired messages, so a card it turned down can be told from an unwanted one. */
    @Volatile
    var sweepGeneration: Long = 0L
        private set

    @VisibleForTesting
    @Volatile
    var testHook: ConversationCardTestHook? = null

    /** Registers one card post under the current dismissal and newest-show lifetimes. */
    suspend fun <T> withRegisteredShow(
        notificationTag: String,
        notificationId: Int,
        conversationScope: ConversationCardScope,
        block: suspend (ConversationCardShowToken) -> T,
    ): T {
        val key = NotificationCardKey(notificationTag, notificationId)
        val token =
            synchronized(inFlightShowsLock) {
                val state = inFlightShows.getOrPut(key) { InFlightShowState() }
                state.increment(conversationScope)
                ConversationCardShowToken(
                    notificationTag = notificationTag,
                    notificationId = notificationId,
                    conversationScope = conversationScope,
                    dismissalGeneration = state.dismissals.capture(),
                    sweepGeneration = state.sweeps.capture(),
                    showGeneration = state.shows.advance(),
                    notificationGeneration = NotificationCardGenerations.register(),
                )
            }
        return try {
            block(token)
        } finally {
            releaseShow(token)
        }
    }

    /** Keeps a generation registered while its detached rich-card update runs. */
    fun retainShow(token: ConversationCardShowToken): Boolean =
        synchronized(inFlightShowsLock) {
            val state = inFlightShows[NotificationCardKey(token.notificationTag, token.notificationId)]
            val current =
                state != null &&
                    state.isUndismissed(token) &&
                    state.shows.isCurrent(token.showGeneration)
            (current && NotificationCardGenerations.retain(token.notificationGeneration)).also { retained ->
                if (retained) requireNotNull(state).increment(token.conversationScope)
            }
        }

    /** Releases one registered post and retires its key after all detached work completes. */
    fun releaseShow(token: ConversationCardShowToken) {
        NotificationCardGenerations.release(token.notificationGeneration)
        val key = NotificationCardKey(token.notificationTag, token.notificationId)
        synchronized(inFlightShowsLock) {
            val state = inFlightShows[key] ?: return
            state.activeShows -= 1
            val remainingForScope = state.activeScopes.getOrDefault(token.conversationScope, 0) - 1
            if (remainingForScope > 0) {
                state.activeScopes[token.conversationScope] = remainingForScope
            } else {
                state.activeScopes.remove(token.conversationScope)
            }
            if (state.activeShows == 0) inFlightShows.remove(key)
        }
    }

    /** Checks both dismissal and newest-show ownership for rich-card publication. */
    fun isShowCurrent(token: ConversationCardShowToken): Boolean =
        synchronized(inFlightShowsLock) {
            inFlightShows[NotificationCardKey(token.notificationTag, token.notificationId)]
                ?.let { state ->
                    state.isUndismissed(token) &&
                        state.shows.isCurrent(token.showGeneration) &&
                        !token.notificationGeneration.dismissed.get()
                } == true
        }

    /** Initial posts preserve every message; only a dismissal may invalidate them. */
    fun isShowNotDismissed(token: ConversationCardShowToken): Boolean =
        synchronized(inFlightShowsLock) {
            inFlightShows[NotificationCardKey(token.notificationTag, token.notificationId)]
                ?.isUndismissed(token) == true &&
                !token.notificationGeneration.dismissed.get()
        }

    /**
     * Whether only a sweep of expired messages invalidated [token]. That refuses a write not made yet, because its
     * content may predate the sweep, but says nothing about whether the message itself is still wanted.
     */
    fun isShowOnlySwept(token: ConversationCardShowToken): Boolean =
        synchronized(inFlightShowsLock) {
            val state = inFlightShows[NotificationCardKey(token.notificationTag, token.notificationId)]
            state != null &&
                !state.sweeps.isCurrent(token.sweepGeneration) &&
                state.dismissals.isCurrent(token.dismissalGeneration) &&
                !token.notificationGeneration.dismissed.get()
        }

    /**
     * Invalidates every registered post that predates a conversation-card dismissal. When [swept] is true, marks active
     * registrations as swept and advances [sweepGeneration] so a newer unread message that registered before the sweep
     * cancelled the expired card retries with fresh content instead of being dropped.
     */
    fun markDismissed(
        notificationTag: String,
        notificationId: Int,
        swept: Boolean = false,
    ) {
        synchronized(inFlightShowsLock) {
            if (swept) sweepGeneration += 1L
            val state = inFlightShows[NotificationCardKey(notificationTag, notificationId)] ?: return
            (if (swept) state.sweeps else state.dismissals).advance()
        }
    }

    /**
     * Invalidates every registered card for one account/conversation, including opaque invite keys. It also ends the
     * wait of a message not posted yet, unless [endsWaits] is false because the chat was not opened, read or removed.
     * When [checkedBySweep] is true, in-flight message cards are marked as swept rather than dismissed so the sweep
     * can check their messages afterwards; fallback cleanup passes false so unchecked in-flight writes are cancelled.
     */
    fun markConversationDismissed(
        scope: ConversationCardScope,
        endsWaits: Boolean = true,
        checkedBySweep: Boolean = !endsWaits,
    ) {
        synchronized(inFlightShowsLock) {
            if (!endsWaits) sweepGeneration += 1L
            inFlightShows.forEach { (key, state) ->
                val keepsWaiting = !endsWaits && key.tag.startsWith(WAIT_TAG_PREFIX)
                if (!keepsWaiting && state.activeScopes.containsKey(scope)) {
                    (if (checkedBySweep) state.sweeps else state.dismissals).advance()
                }
            }
        }
    }

    /** Serializes one conversation-card mutation on its deterministic key stripe. */
    inline fun <T> withLock(
        notificationTag: String,
        notificationId: Int,
        op: ConversationCardOp,
        block: () -> T,
    ): T {
        testHook?.onAwaitingLock(op, notificationTag, notificationId)
        return synchronized(stripeFor(notificationTag, notificationId)) {
            testHook?.onLockAcquired(op, notificationTag, notificationId)
            try {
                block()
            } finally {
                testHook?.onLockReleased(op, notificationTag, notificationId)
            }
        }
    }

    fun awaitTestBarrier(
        op: ConversationCardOp,
        barrier: ConversationCardBarrier,
        notificationTag: String,
        notificationId: Int,
    ) {
        testHook?.onBarrier(op, barrier, notificationTag, notificationId)
    }

    /** Maps one notification card to its stable mutation-serialization stripe. */
    private fun stripeFor(
        tag: String,
        id: Int,
    ): Any = stripes[((31 * tag.hashCode() + id) and Int.MAX_VALUE) % STRIPE_COUNT]

    private data class InFlightShowState(
        var activeShows: Int = 0,
        val activeScopes: MutableMap<ConversationCardScope, Int> = mutableMapOf(),
        val dismissals: StalenessGuard = StalenessGuard(),
        val sweeps: StalenessGuard = StalenessGuard(),
        val shows: StalenessGuard = StalenessGuard(),
    ) {
        /** Counts one more active show, overall and for [scope]. */
        fun increment(scope: ConversationCardScope) {
            activeShows += 1
            activeScopes[scope] = activeScopes.getOrDefault(scope, 0) + 1
        }

        /** Whether neither a dismissal nor a sweep has invalidated [token]. */
        fun isUndismissed(token: ConversationCardShowToken): Boolean =
            dismissals.isCurrent(token.dismissalGeneration) && sweeps.isCurrent(token.sweepGeneration)
    }
}

/** Bounded record of app writes that may not be visible in the platform tray snapshot yet. */
internal object ConversationCardPostedRegistry {
    private const val CAPACITY = 256
    private val lock = Any()
    private val postedCards = linkedMapOf<NotificationCardKey, PostedCard>()
    private var untrackedPreviousProcessAllowed = true
    private val processRevisionPrefix = UUID.randomUUID().toString() + ":"

    /** Starts an independent test process; platform-only fixture cleanup must not retain retirement history. */
    @VisibleForTesting
    internal fun resetForTests() {
        synchronized(lock) {
            postedCards.clear()
            untrackedPreviousProcessAllowed = true
        }
    }

    /** Opaque identity for one accepted Android payload, independent of dismissal generation and age. */
    fun newPayloadRevision(): String = processRevisionPrefix + UUID.randomUUID()

    /** A copied payload may rewrite only the exact accepted revision, or a shed rewrite's superseded tray revision. */
    fun isCurrentPayload(
        tag: String,
        id: Int,
        revision: String?,
        allowSuperseded: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            val snapshot = postedCards[NotificationCardKey(tag, id)]?.payload
            snapshot?.let { it.revision == revision || (allowSuperseded && it.supersedesRevision == revision) }
                ?: allowsUntrackedCardRevision(untrackedPreviousProcessAllowed, processRevisionPrefix, revision)
        }

    /**
     * Stale history can contribute only identities retained in the last accepted payload. This is Android write
     * metadata, not an unread/deletion authority or a second content store. Missing/evicted current-process
     * revisions fail closed. Untouched prior-process cards remain eligible until capacity eviction makes their
     * retirement history unverifiable; after that, untracked history is conservatively dropped for this process.
     */
    fun canCarryEntry(
        tag: String,
        id: Int,
        revision: String?,
        entryId: String?,
        allowStorageVerifiedPriorProcess: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            val snapshot = postedCards[NotificationCardKey(tag, id)]?.payload
            when {
                snapshot == null ->
                    allowsUntrackedCardRevision(
                        untrackedPreviousProcessAllowed || allowStorageVerifiedPriorProcess,
                        processRevisionPrefix,
                        revision,
                    )
                snapshot.revision == revision -> true
                else -> entryId != null && entryId in snapshot.entryIds
            }
        }

    /** Called under the platform mutation lock before accepting a new write; pending cancellation owns its slot. */
    fun canAcceptPost(
        tag: String,
        id: Int,
    ): Boolean =
        synchronized(lock) {
            NotificationCardKey(tag, id) in postedCards ||
                postedCards.size < CAPACITY ||
                postedCards.values.any { !it.cancellationPending }
        }

    /** Records an app-side write at its dismissal age so an immediate cleanup can still find it. */
    fun markPosted(
        notificationTag: String,
        notificationId: Int,
        recordedAtMs: Long = System.currentTimeMillis(),
        generationId: String? = null,
        payload: PayloadSnapshot? = null,
    ) {
        val key = NotificationCardKey(notificationTag, notificationId)
        synchronized(lock) {
            check(canAcceptPost(notificationTag, notificationId)) { "Notification cancellation capacity exhausted" }
            postedCards.remove(key)
            postedCards[key] =
                PostedCard(recordedAtMs, generationId, payload?.copy(entryIds = payload.entryIds.toSet()))
            if (trimPostedCardRecords(postedCards, CAPACITY)) untrackedPreviousProcessAllowed = false
        }
    }

    /**
     * Whether the app's accepted write for this card is newer than [cutoffMs]: a replacement registered after a
     * dismissal began, which an older tray snapshot of the same key must not authorize cancelling (#3711).
     */
    fun hasPostedAfter(
        notificationTag: String,
        notificationId: Int,
        cutoffMs: Long,
    ): Boolean =
        synchronized(lock) {
            val record = postedCards[NotificationCardKey(notificationTag, notificationId)]
            record != null && record.posted && record.writtenAtMs > cutoffMs
        }

    /** Consumes a posted write but retains bounded retirement metadata; newer dismissal ages stay untouched. */
    fun clearPosted(
        notificationTag: String,
        notificationId: Int,
        cutoffMs: Long? = null,
    ): Boolean {
        val key = NotificationCardKey(notificationTag, notificationId)
        return synchronized(lock) {
            val record = postedCards[key]?.takeIf { it.posted } ?: return@synchronized false
            (cutoffMs == null || record.writtenAtMs <= cutoffMs).also { cleared ->
                if (cleared) {
                    postedCards[key] =
                        record.copy(
                            posted = false,
                            cancellationPending = false,
                            payload = PayloadSnapshot(newPayloadRevision(), emptySet()),
                        )
                }
            }
        }
    }

    /**
     * Retires copied content before attempting cancellation without consuming the obligation to cancel. A visible
     * legacy card also gets a pending record, so a failed cancel remains retryable after Android omits it.
     */
    fun prepareCancellation(
        tag: String,
        id: Int,
        platformHasCard: Boolean,
    ): Boolean =
        synchronized(lock) {
            val key = NotificationCardKey(tag, id)
            val record = postedCards[key]
            if (record?.posted != true && !platformHasCard) return@synchronized false
            check(canAcceptPost(tag, id)) { "Notification cancellation capacity exhausted" }
            postedCards[key] =
                (record ?: PostedCard(System.currentTimeMillis(), null, null)).copy(
                    posted = true,
                    cancellationPending = true,
                    payload = PayloadSnapshot(newPayloadRevision(), emptySet()),
                )
            if (trimPostedCardRecords(postedCards, CAPACITY)) untrackedPreviousProcessAllowed = false
            true
        }

    /**
     * Retires removed entries from [expectedRevision] before a paced rewrite or fallback runs, so a concurrent newer
     * message reading a stale tray card cannot carry expired entries forward onto a replacement card.
     */
    @Suppress("LongParameterList")
    fun retireDisallowedEntries(
        tag: String,
        id: Int,
        expectedRevision: String?,
        keptEntryIds: Set<String>,
        generationId: String?,
        recordedAtMs: Long,
    ): Boolean {
        val key = NotificationCardKey(tag, id)
        return synchronized(lock) {
            val record = postedCards[key]
            val current = record?.payload
            val matchesExpected =
                current == null ||
                    current.revision == expectedRevision ||
                    (expectedRevision != null && current.supersedesRevision == expectedRevision)
            if (!matchesExpected) return@synchronized true
            val retired =
                PayloadSnapshot(
                    revision = newPayloadRevision(),
                    entryIds = keptEntryIds.toSet(),
                    supersedesRevision = expectedRevision,
                )
            if (record != null) {
                postedCards[key] = record.copy(payload = retired)
                true
            } else if (canAcceptPost(tag, id)) {
                postedCards[key] = PostedCard(recordedAtMs, generationId, retired, posted = true)
                if (trimPostedCardRecords(postedCards, CAPACITY)) untrackedPreviousProcessAllowed = false
                true
            } else {
                false
            }
        }
    }

    /** Detects an accepted app write newer than the asynchronously visible tray snapshot. */
    fun latestGeneration(
        tag: String,
        id: Int,
    ): String? =
        synchronized(lock) {
            postedCards[NotificationCardKey(tag, id)]?.takeIf { it.posted }?.generationId
        }

    /** Metadata describing the accepted Android payload; not a second source of message state. */
    data class PayloadSnapshot(
        val revision: String,
        val entryIds: Set<String>,
        val supersedesRevision: String? = null,
    )
}

private data class PostedCard(
    val writtenAtMs: Long,
    val generationId: String?,
    val payload: ConversationCardPostedRegistry.PayloadSnapshot?,
    val posted: Boolean = true,
    val cancellationPending: Boolean = false,
)

/** Evicting a retirement record cannot make its unknown old-process payload eligible again. */
private fun trimPostedCardRecords(
    postedCards: LinkedHashMap<NotificationCardKey, PostedCard>,
    capacity: Int,
): Boolean {
    var evicted = false
    while (postedCards.size > capacity) {
        val oldest =
            postedCards.entries.firstOrNull { !it.value.posted && !it.value.cancellationPending }?.key
                ?: postedCards.entries.first { !it.value.cancellationPending }.key
        postedCards.remove(oldest)
        evicted = true
    }
    return evicted
}

/** Whether an untracked card may be revised: only when allowed, and never for a revision this process wrote. */
private fun allowsUntrackedCardRevision(
    untrackedPreviousProcessAllowed: Boolean,
    processRevisionPrefix: String,
    revision: String?,
): Boolean = untrackedPreviousProcessAllowed && revision?.startsWith(processRevisionPrefix) != true
