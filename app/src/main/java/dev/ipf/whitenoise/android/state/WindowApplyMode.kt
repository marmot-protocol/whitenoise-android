package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * How one authoritative window replaces what the timeline is holding.
 *
 * MDK returns the whole bounded window on every command, not a delta, so the app decides what that
 * means for the rows already on screen.
 */
internal enum class WindowApplyMode {
    /**
     * The window is a new place in history with nothing in common with the rows held: open,
     * reconnect, a far jump, or a whole-window refresh. Every index is cleared first, so nothing
     * from the old position can survive into the new one.
     */
    REPLACE,

    /**
     * The window shares at least one row with what the timeline holds — it slid by a page, came
     * back to the live tail, or a new arrival grew it. Rows the window still holds keep their
     * projected items, rows it slid past are retained (see `ConversationControllerTranscript.kt`),
     * rows it proves gone depart, and the page's rows take ordinals aligned to a shared row, so
     * the reader's list only ever grows or changes the rows that actually changed.
     */
    EXTEND,
}

/** Whether this mode reconciles optimistic sends and admits delayed projections. */
internal val WindowApplyMode.reconcilesOptimistic: Boolean get() = this == WindowApplyMode.REPLACE

/** Immutable controller state needed to prepare one window without touching Compose state. */
internal data class WindowApplySnapshot(
    val heldRecords: List<TimelineMessageRecordFfi>,
    val pendingProjectionIds: Set<String>,
    val heldOrder: Map<String, ULong> = emptyMap(),
)

/** Copies mutable record, bridge and ordinal indexes before suspending on the preparation dispatcher. */
internal fun currentWindowApplySnapshot(
    heldRecords: Collection<TimelineMessageRecordFfi>,
    pendingProjectionIds: Collection<String>,
    heldOrder: Map<String, ULong> = emptyMap(),
) = WindowApplySnapshot(heldRecords.toList(), pendingProjectionIds.toSet(), heldOrder.toMap())

/** The display index key of a projected row, `msg:<id>`. */
private fun preparedProjectedItemId(messageIdHex: String): String = "msg:$messageIdHex"

/** Pure result of interpreting a native window before the main-thread commit. */
internal data class PreparedWindowRow(
    val record: TimelineMessageRecordFfi,
    val actionRecord: AppMessageRecordFfi,
    val projectedItemId: String,
    val needsProjection: Boolean,
    val reconcilesOptimistic: Boolean,
)

/** Cheap main-thread validation of a diff prepared while other projection writers could run. */
internal data class WindowApplyCommitPlan(
    val departedIds: Set<String>,
    val projectIds: Set<String>,
) {
    val touchedIds: Set<String> get() = departedIds + projectIds
}

/** Rechecks mutable indexes before committing an EXTEND prepared from an earlier snapshot. */
internal fun PreparedWindowApply.planCommit(
    snapshot: WindowApplySnapshot,
    liveRecords: Map<String, TimelineMessageRecordFfi>,
    projectedItemIds: Set<String>,
    pendingProjectionIds: Set<String>,
): WindowApplyCommitPlan {
    val snapshotById = snapshot.heldRecords.associateBy(TimelineMessageRecordFfi::messageIdHex)
    // Only rows the page proved gone depart (see `departedRetainedIds`), and only while a concurrent
    // writer has not already removed them; rows the window merely slid past are retained.
    val departedIds = this.departedIds.filterTo(HashSet()) { it in liveRecords }
    val projectIds =
        buildSet {
            rows.forEach { row ->
                val id = row.record.messageIdHex
                // The exact send bridge must place deferred media at its final position.
                if (mode == WindowApplyMode.EXTEND && id in pendingProjectionIds) return@forEach
                if (
                    row.needsProjection ||
                    liveRecords[id] !== snapshotById[id] ||
                    row.projectedItemId !in projectedItemIds
                ) {
                    add(id)
                }
            }
        }
    return WindowApplyCommitPlan(departedIds, projectIds)
}

/** Pure result of interpreting a native window before the main-thread commit. */
internal data class PreparedWindowApply(
    val rows: List<PreparedWindowRow>,
    val mode: WindowApplyMode,
    val departedIds: Set<String>,
    val authoritativeOrder: Map<String, ULong>,
    val profileIds: Set<String>,
)

/** Deterministic work counters plus separately measured preparation and main-commit durations. */
data class WindowApplyPerformanceSample(
    val preparedRowCount: Int,
    val committedProjectionCount: Int,
    val preparationNanos: Long,
    val mainCommitNanos: Long,
)

internal data class TimedPreparedWindowApply(
    val value: PreparedWindowApply,
    val durationNanos: Long,
)

/** Couples the off-main preparation duration with the measured main-thread commit cost. */
internal fun TimedPreparedWindowApply.performanceSample(
    prepared: PreparedWindowApply,
    committedProjectionCount: Int,
    commitStartedAtNanos: Long,
    commitFinishedAtNanos: Long,
) = WindowApplyPerformanceSample(
    preparedRowCount = prepared.rows.size,
    committedProjectionCount = committedProjectionCount,
    preparationNanos = durationNanos,
    mainCommitNanos = (commitFinishedAtNanos - commitStartedAtNanos).coerceAtLeast(0L),
)

/** Runs pure row preparation on the injected dispatcher and times only that work. */
internal suspend fun prepareWindowApplyOn(
    dispatcher: CoroutineDispatcher,
    nanoTime: () -> Long,
    page: TimelinePageFfi,
    snapshot: WindowApplySnapshot,
    replaceWindow: Boolean,
    reconcileNewExtendedRecords: Boolean,
): TimedPreparedWindowApply =
    withContext(dispatcher) {
        val startedAt = nanoTime()
        val prepared =
            tracedPagingSection(ConversationPagingTraceSection.PREPARE) {
                prepareWindowApply(page, snapshot, replaceWindow, reconcileNewExtendedRecords)
            }
        TimedPreparedWindowApply(
            value = prepared,
            durationNanos = (nanoTime() - startedAt).coerceAtLeast(0L),
        )
    }

/**
 * Derives the immutable part of a window application.
 *
 * Callers may run this on a background dispatcher: it only reads [snapshot] and [page], and returns
 * fresh collections for the main-thread commit to consume.
 */
@Suppress("LongMethod") // Keep the pure snapshot-to-diff derivation in one background-safe operation.
internal fun prepareWindowApply(
    page: TimelinePageFfi,
    snapshot: WindowApplySnapshot,
    replaceWindow: Boolean,
    reconcileNewExtendedRecords: Boolean = false,
): PreparedWindowApply {
    val heldBefore = snapshot.heldRecords.associateBy(TimelineMessageRecordFfi::messageIdHex)
    val retainedIds = page.messages.mapTo(linkedSetOf()) { it.messageIdHex }
    val orderShift = if (replaceWindow) null else windowOrderShift(page, snapshot.heldOrder)
    // A window that shares no ordered row with the held ones is a new place in history, whatever
    // the caller asked for; one that does extends the held rows and keeps the ones it dropped.
    val mode = if (orderShift == null) WindowApplyMode.REPLACE else WindowApplyMode.EXTEND
    val authoritativeOrder =
        buildMap {
            page.messages.forEachIndexed { index, record ->
                if (record.usesAuthoritativePageOrder()) {
                    put(record.messageIdHex, shiftedOrder(index, orderShift))
                }
            }
        }
    val departedIds =
        if (mode == WindowApplyMode.EXTEND) {
            departedRetainedIds(page, snapshot.heldOrder, authoritativeOrder, snapshot.pendingProjectionIds)
        } else {
            emptySet()
        }
    val carriedTokens =
        if (mode == WindowApplyMode.EXTEND) {
            heldBefore.markdownTokensFor(retainedIds)
        } else {
            emptyMap()
        }
    val rows =
        page.messages.map { record ->
            val carried = record.withCarriedMarkdownTokens(carriedTokens, heldBefore)
            val current = heldBefore[record.messageIdHex]
            val actionRecord = TimelineProjector.toAppMessageRecord(carried)
            PreparedWindowRow(
                record = carried,
                actionRecord = actionRecord,
                projectedItemId = preparedProjectedItemId(record.messageIdHex),
                needsProjection =
                    mode == WindowApplyMode.REPLACE ||
                        current == null ||
                        !timelineRecordsRenderEqual(current, carried),
                reconcilesOptimistic =
                    mode.reconcilesOptimistic ||
                        (reconcileNewExtendedRecords && record.messageIdHex !in heldBefore),
            )
        }
    val profileIds =
        buildSet {
            rows.forEach { row ->
                add(row.record.sender)
                row.record.replyPreview?.let { add(it.sender) }
                row.record.reactions.userReactions
                    .forEach { add(it.sender) }
            }
        }

    return PreparedWindowApply(
        rows = rows,
        mode = mode,
        departedIds = departedIds,
        authoritativeOrder = authoritativeOrder,
        profileIds = profileIds,
    )
}

/** A page that holds [messageId] again retires its pending removal, without copying the set for every other row. */
internal fun ConversationController.retirePendingTimelineRemoval(messageId: String) {
    if (messageId in pendingTimelineRemovedMessageIds) {
        pendingTimelineRemovedMessageIds = pendingTimelineRemovedMessageIds - messageId
    }
}

/**
 * Re-stamps the display order of rows this page kept.
 *
 * A row whose bubble would render identically skips re-projection, which is what makes an extended
 * window cheap — but its projected item still carries the ordinal from where the window used to sit.
 * Display sorts on that ordinal, so without this the kept rows would be ordered by a stale window
 * and a page would visibly scramble history. Rows carrying a local position override keep it, since
 * an in-flight send owns its own placement until MDK confirms it.
 */
internal fun ConversationController.refreshAuthoritativeOrder(page: TimelinePageFfi) {
    page.messages.forEach { record ->
        val id = record.messageIdHex
        val itemId = "msg:$id"
        val item = timelineItemsById[itemId] ?: return@forEach
        val ordinal =
            authoritativeTimelineOrderByMessageId[id]
                ?.takeUnless { id in localTimelineOrderOverrides || id in localTimelineTimestampOverrides }
        if (item.authoritativeOrder != ordinal) {
            timelineItemsById[itemId] = item.copy(authoritativeOrder = ordinal)
        }
    }
}

/**
 * How far the page's ordinals must move to line up with the rows the timeline already holds, or
 * null when the page must be applied as a replacement: it shares no ordered row, the shared rows
 * disagree on the shift (a row was inserted or removed inside the span, so the rows after it
 * moved), or a new row at an edge would land on an ordinal a row outside the page still holds.
 * Any of those would stamp page rows over retained rows, so the retained ordinals are only trusted
 * when every shared row sits exactly where the shift puts it.
 */
internal fun windowOrderShift(
    page: TimelinePageFfi,
    heldOrder: Map<String, ULong>,
): Long? {
    val indexed = page.messages.withIndex()
    val shared = indexed.filter { (_, record) -> record.messageIdHex in heldOrder }
    val shift =
        shared.firstOrNull()?.let { (index, record) -> heldOrder.getValue(record.messageIdHex).toLong() - index }
            ?: return null
    val aligned = shared.all { (index, record) -> heldOrder.getValue(record.messageIdHex).toLong() - index == shift }
    val pageIds = page.messages.mapTo(HashSet(page.messages.size)) { it.messageIdHex }
    val retainedOrdinals = heldOrder.entries.filter { it.key !in pageIds }.mapTo(HashSet()) { it.value.toLong() }
    val collides =
        indexed.any { (index, record) -> record.messageIdHex !in heldOrder && index + shift in retainedOrdinals }
    return shift.takeIf { aligned && !collides }
}

/** A page row's ordinal: aligned to the held rows when extending, counted from the base when replacing. */
internal fun shiftedOrder(
    index: Int,
    shift: Long?,
): ULong =
    if (shift == null) {
        AUTHORITATIVE_ORDER_BASE + index.toULong()
    } else {
        (index.toLong() + shift).coerceAtLeast(0L).toULong()
    }

/** The optimistic row a first text send created, carried into admission, reconciliation and failure handling. */
internal class OptimisticTextSendRow(
    val key: String,
    val tempId: String,
    val record: AppMessageRecordFfi,
    val order: ULong,
    val chatListPreviewReserved: Boolean,
)

/** One largest-first attachment list, across the account or within one chat, and the user's selection. */
internal data class StoredAttachmentsUiState(
    val items: List<StoredAttachment> = emptyList(),
    val complete: Boolean = false,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val selected: Set<String> = emptySet(),
) {
    /** The selected attachments, in list order. */
    val selection: List<StoredAttachment> get() = items.filter { it.key in selected }

    /** Total bytes of the selection, shown while selecting. */
    val selectedBytes: Long get() = selection.sumOf { it.bytes }

    /** True once the user has selected anything. */
    val selecting: Boolean get() = selected.isNotEmpty()
}

/**
 * Pages one attachment list for a screen on the Main dispatcher. [groupIdHex] null lists the whole account.
 * Selection keeps only keys still listed, so a removal or reload never leaves a ghost selected.
 */
internal class StoredAttachmentsController(
    private val access: ManageStorageAccess?,
    private val scope: CoroutineScope,
    private val groupIdHex: String?,
) : Closeable {
    private val mutable = MutableStateFlow(StoredAttachmentsUiState())
    val state = mutable.asStateFlow()
    private var closed = false
    private var cursor: StorageCursor? = null
    private var job: Job? = null

    private val current: Boolean get() = !closed && access?.isCurrent() == true

    /** Starts the list over from its largest attachment. */
    fun reload() {
        if (!current) return
        job?.cancel()
        replaceCursor(null)
        mutable.value = state.value.copy(items = emptyList(), complete = false, failed = false)
        job = scope.launch { loadPage() }
    }

    /** Loads the next page when one exists and none is loading. */
    fun loadMore() {
        val value = state.value
        val idle = !value.loading && !value.complete
        if (!current || !idle || cursor == null) return
        job = scope.launch { loadPage() }
    }

    /** Adds or removes one attachment from the selection. */
    fun toggle(key: String) {
        val selected = state.value.selected
        mutable.value = state.value.copy(selected = if (key in selected) selected - key else selected + key)
    }

    /** Selects every loaded attachment, or clears the selection when [all] is false. */
    fun selectAll(all: Boolean) {
        val keys = if (all) state.value.items.mapTo(HashSet()) { it.key } else emptySet()
        mutable.value = state.value.copy(selected = keys)
    }

    /** Loads the page after the cursor, appending new rows and keeping only selected keys still listed. */
    private suspend fun loadPage() {
        if (!current) return
        mutable.value = state.value.copy(loading = true)
        val page = runCatchingAction { requireNotNull(access).attachments(groupIdHex, cursor) }
        if (!current) {
            page?.next?.close()
            return
        }
        // A failed page keeps its cursor, so Try again resumes from the same place.
        if (page != null) replaceCursor(page.next)
        val known = state.value.items.mapTo(HashSet()) { it.key }
        val items = state.value.items + page?.items.orEmpty().filter { known.add(it.key) }
        mutable.value =
            state.value.copy(
                items = items,
                complete = page != null && page.next == null,
                loading = false,
                failed = page == null,
                selected = state.value.selected intersect items.mapTo(HashSet()) { it.key },
            )
    }

    /** Closes the held cursor and keeps [next] in its place. */
    private fun replaceCursor(next: StorageCursor?) {
        cursor?.close()
        cursor = next
    }

    /** Releases the cursor and stops loading. */
    override fun close() {
        closed = true
        job?.cancel()
        replaceCursor(null)
    }
}

/** A self-pruning set of mutexes keyed by an application-owned identifier. */
internal class KeyedMutexPool {
    private class Entry {
        val mutex = Mutex()
        var users = 0
    }

    /** The entries the current coroutine holds, so [releasedWhile] can tell its own hold from someone else's. */
    private class Held(
        val entries: Set<Entry>,
    ) : AbstractCoroutineContextElement(Held) {
        companion object Key : CoroutineContext.Key<Held>
    }

    private val entries = mutableMapOf<String, Entry>()
    private val entriesLock = Any()

    /** Runs [block] while holding the mutex for [key]. */
    suspend fun <T> withLock(
        key: String,
        block: suspend () -> T,
    ): T {
        val entry = synchronized(entriesLock) { entries.getOrPut(key) { Entry() }.also { it.users += 1 } }
        try {
            val held = currentCoroutineContext()[Held]?.entries.orEmpty()
            return entry.mutex.withLock { withHeld(Held(held + entry), block) }
        } finally {
            synchronized(entriesLock) {
                entry.users -= 1
                if (entry.users == 0 && !entry.mutex.isLocked && entries[key] === entry) entries.remove(key)
            }
        }
    }

    /** Runs [block] holding [key], taking it only when the calling coroutine does not hold it already. */
    suspend fun <T> withLockUnlessHeld(
        key: String,
        block: suspend () -> T,
    ): T {
        val entry = synchronized(entriesLock) { entries[key] }
        val held = currentCoroutineContext()[Held]?.entries.orEmpty()
        return if (entry != null && entry in held) block() else withLock(key, block)
    }

    /**
     * Runs [block] with [key] released when the calling coroutine holds it, and holds it again before returning, even
     * when [block] is cancelled. Others may take the lock meanwhile, so state read under it before [block] can be
     * stale afterwards. A key the caller does not hold is left alone, and inside [block] this key no longer counts as
     * held, so nothing nested can release a lock another caller has taken meanwhile.
     */
    suspend fun <T> releasedWhile(
        key: String,
        block: suspend () -> T,
    ): T {
        val entry = synchronized(entriesLock) { entries[key] }
        val held = currentCoroutineContext()[Held]?.entries.orEmpty()
        if (entry == null || entry !in held) return block()
        entry.mutex.unlock()
        try {
            return withHeld(Held(held - entry), block)
        } finally {
            withContext(NonCancellable) { entry.mutex.lock() }
        }
    }

    /**
     * Runs [block] with [held] in its context but no child job of its own, so a block that finishes after its caller
     * was cancelled still hands its result back, exactly as an unmarked lock body would.
     */
    private suspend fun <T> withHeld(
        held: Held,
        block: suspend () -> T,
    ): T =
        suspendCoroutineUninterceptedOrReturn { caller ->
            block.startCoroutineUninterceptedOrReturn(HeldContinuation(caller, held))
        }

    /** Resumes [caller] directly, with [held] added to the context the block sees. */
    private class HeldContinuation<T>(
        private val caller: Continuation<T>,
        held: Held,
    ) : Continuation<T> {
        override val context: CoroutineContext = caller.context + held

        /** Hands the block's outcome straight to the caller. */
        override fun resumeWith(result: Result<T>) = caller.resumeWith(result)
    }

    /** Forgets every entry nobody holds or waits for. */
    fun pruneIdle() {
        synchronized(entriesLock) {
            entries.entries.removeAll { (_, entry) -> entry.users == 0 && !entry.mutex.isLocked }
        }
    }
}
