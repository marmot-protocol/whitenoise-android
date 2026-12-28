package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.annotation.MainThread
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Shared serialization, typed native handle ownership, range restoration, and terminal disposal for
 * [AccountAttachmentPager] and [GroupAttachmentPager]. Subclasses own their Compose state, batching,
 * [keepBaselineOnAdditions], and [heldRowChanges] policies.
 */
internal abstract class AttachmentHistoryPager<C : AutoCloseable, V : AutoCloseable, E, K : Any>(
    private val isCurrent: () -> Boolean,
    private val slotKey: (E) -> K,
    private val changeSince: (current: V, previous: V) -> AttachmentHistoryChangeFfi,
    private val readPage: suspend (C?) -> AttachmentPageOutcome<C, V, E>,
    private val readVersion: suspend () -> V,
    initialRestoreCount: Int = 0,
    initialRestoreThrough: K? = null,
    initialRestoreLimit: Int? = null,
) : AutoCloseable {
    /** Retains the prior baseline across an additions refresh so a racing deletion stops tail-seeking. */
    protected open val keepBaselineOnAdditions: Boolean = false

    /** Changes that can be reread while keeping the previously published rows on screen. */
    protected open val heldRowChanges: Set<AttachmentHistoryChangeFfi> = emptySet()

    /** Optional per-entry admission filter applied inside [readNext] while cleanup owns the page handles. */
    protected open val admitsEntry: (E) -> Boolean = { true }

    private val mutex = Mutex()
    private var baseline: V? = null
    private var cursor: C? = null
    private var closed = false
    private var busy = false
    private var holding = false
    private val keepRowsOnRestart: Boolean
        get() = holding && AttachmentHistoryChangeFfi.RESTART_REQUIRED in heldRowChanges
    private var restoreThrough = initialRestoreThrough
    private var restoreCount = initialRestoreCount.coerceAtLeast(0)
    private var restoreLimit = initialRestoreLimit
    private var retryProbe = false
    private val hasPendingRestore: Boolean
        get() = restoreThrough != null || restoreCount > 0

    /** Changes when the screen must discard projections of the previously published rows. */
    protected var projectionGeneration = 0
        private set

    /** Working pagination state; assigning publishes immediately unless [holding] is active. */
    protected var work = AttachmentPageState<E>(resuming = initialRestoreCount > 0)
        set(next) {
            field = next
            if (!holding) publishState()
        }

    /** Probes for changes and completes any interrupted restoration. */
    suspend fun refresh() =
        operation {
            val previous = baseline
            if (previous == null || !work.initialized) {
                restoreRange()
            } else {
                retryProbe = true
                val change = readVersion().use { changeSince(it, previous) }
                checkCurrent()
                retryProbe = false
                if (change != AttachmentHistoryChangeFfi.UNCHANGED) {
                    val additions = change == AttachmentHistoryChangeFfi.ADDITIONS
                    if (!hasPendingRestore) {
                        restoreThrough = if (additions) work.entries.lastOrNull()?.let(slotKey) else null
                        restoreCount = work.entries.size
                        restoreLimit = null
                    } else if (!additions) {
                        restoreThrough = null
                    }
                    holding = change in heldRowChanges
                    clearCollection(keepBaseline = keepBaselineOnAdditions && additions, additions = additions)
                }
                if (change != AttachmentHistoryChangeFfi.UNCHANGED || hasPendingRestore) restoreRange()
            }
        }

    /** Reads one step, or resumes a failed probe or interrupted range restoration. */
    suspend fun loadMore(): Unit =
        if (retryProbe) {
            refresh()
        } else {
            operation {
                if (hasPendingRestore) {
                    restoreRange()
                } else if (!work.initialized || work.hasMore) {
                    readStep()
                }
            }
        }

    /** Releases all handles exactly once, after any in-flight borrower has returned. */
    override fun close() {
        closed = true
        holding = false
        work = AttachmentPageState()
        if (!busy) clearCollection()
    }

    /** Rejects completed native reads after cancellation, navigation, or an account/runtime switch. */
    protected suspend fun checkCurrent() {
        currentCoroutineContext().ensureActive()
        if (closed || !isCurrent()) throw CancellationException("Attachment library owner ended")
    }

    /**
     * Projects loaded slots only while their native baseline still admits them. The screen owner reads and
     * disposes pager state on Main. After suspension, compare the retained version only if it is still the live
     * baseline. [project] must have no side effects because its result can be discarded and rebuilt from a fresh read.
     */
    @MainThread
    protected suspend fun <T : Any> projectLoadedSlots(
        slots: Set<K>,
        project: suspend (List<E>) -> T,
    ): T? {
        checkCurrent()
        val previous = baseline?.takeIf { !busy && work.initialized && work.nextExpiry == null } ?: return null

        fun hasCurrentBaseline() = !busy && baseline === previous

        suspend fun confirmBaseline(): Boolean {
            checkCurrent()
            if (!hasCurrentBaseline()) return false

            return readVersion().use { current ->
                checkCurrent()
                if (!hasCurrentBaseline()) return@use false
                when (changeSince(current, previous)) {
                    AttachmentHistoryChangeFfi.UNCHANGED, AttachmentHistoryChangeFfi.ADDITIONS -> true
                    AttachmentHistoryChangeFfi.RESTART_REQUIRED -> false
                }
            }
        }

        val entries = work.entries
        val selected = withContext(Dispatchers.Default) { entries.filter { slotKey(it) in slots } }
        checkCurrent()

        return if (selected.size == slots.size && hasCurrentBaseline()) {
            val projected = project(selected)
            projected.takeIf { confirmBaseline() }
        } else {
            null
        }
    }

    /** Reads one logical step; subclasses may batch multiple [readNext] calls. */
    protected open suspend fun readStep() = readNext()

    /** Applies one native page outcome without retaining stale rows across a destructive change. */
    @Suppress("ThrowsCount") // Each typed native refusal maps to its own failure.
    protected suspend fun readNext(restartAllowed: Boolean = true) {
        val restart: suspend () -> Unit = {
            checkCurrent()
            restoreThrough = null
            clearCollection()
            if (!restartAllowed) throw IOException("Attachment history changed during refresh")
            readNext(restartAllowed = false)
        }
        val read = readPage(cursor)
        when (read) {
            is AttachmentPageOutcome.Page -> Unit
            AttachmentPageOutcome.RestartRequired -> return restart()
            AttachmentPageOutcome.CursorMismatch -> {
                clearCollection()
                throw IOException("Attachment cursor owner changed")
            }
            AttachmentPageOutcome.InvalidQuery -> throw InvalidAttachmentQueryException()
            AttachmentPageOutcome.InvalidLimit -> throw IOException("Attachment page limit rejected")
        }
        var adopted = false
        try {
            checkCurrent()
            val previous = baseline
            val destructive =
                previous != null &&
                    changeSince(read.version, previous) == AttachmentHistoryChangeFfi.RESTART_REQUIRED
            if (destructive && work.initialized) {
                restart()
            } else {
                check(read.hasMore == (read.nextCursor != null)) { "Invalid attachment page continuation" }
                cursor?.close()
                cursor = read.nextCursor
                if (destructive) {
                    restoreThrough = null
                    projectionGeneration++
                    holding = keepRowsOnRestart
                }
                if (!work.initialized) {
                    baseline?.close()
                    baseline = read.version
                }
                adopted = true
                work =
                    work.copy(
                        entries = (work.entries + read.entries.filter(admitsEntry)).distinctBy(slotKey),
                        initialized = true,
                        hasMore = read.hasMore,
                        nextExpiry = listOfNotNull(work.nextExpiry, read.nextExpiry).minOrNull(),
                    )
            }
        } finally {
            if (!adopted) read.nextCursor?.close()
            if (baseline !== read.version) read.version.close()
        }
    }

    /** Publishes [work] to the subclass's Compose state. */
    protected abstract fun publishState()

    /** Rereads the prior range up to its tail, the restore budget, or the end of local history. */
    private suspend fun restoreRange() {
        do {
            readStep()
            val target = restoreThrough
            val restored =
                if (target != null) {
                    work.entries.any { slotKey(it) == target } || restoreLimit?.let { work.entries.size >= it } == true
                } else {
                    work.entries.size >= restoreCount
                }
            if (restored || !work.hasMore) {
                restoreThrough = null
                restoreCount = 0
                restoreLimit = null
            }
        } while (hasPendingRestore)
        holding = false
        work = work.copy(resuming = false)
    }

    /** Keeps cancellation distinct from retryable reads and releases handles on terminal disposal. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun operation(block: suspend () -> Unit) =
        mutex.withLock {
            if (closed || !isCurrent()) return@withLock
            val fail = { failure: AccountAttachmentFailure ->
                if (holding) projectionGeneration++
                holding = false
                if (!closed && isCurrent()) work = work.copy(loading = false, failure = failure, resuming = false)
            }
            busy = true
            work = work.copy(loading = true, failure = null)
            try {
                block()
                checkCurrent()
                work = work.copy(loading = false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: InvalidAttachmentQueryException) {
                fail(AccountAttachmentFailure.QUERY)
            } catch (_: Exception) {
                fail(AccountAttachmentFailure.READ)
            } finally {
                busy = false
                if (holding) {
                    projectionGeneration++
                    holding = false
                    publishState()
                }
                if (closed) clearCollection()
            }
        }

    /** Drops rows and cursor, optionally retaining a baseline witness until the replacement head arrives. */
    private fun clearCollection(
        keepBaseline: Boolean = false,
        additions: Boolean = false,
    ) {
        cursor?.close()
        cursor = null
        if (!keepBaseline) {
            baseline?.close()
            baseline = null
        }
        if (!additions) {
            projectionGeneration++
            holding = keepRowsOnRestart
        }
        work = AttachmentPageState(batches = work.batches, resuming = work.resuming)
    }
}

/** Working pagination snapshot shared by [AccountAttachmentPager] and [GroupAttachmentPager]. */
internal data class AttachmentPageState<E>(
    val entries: List<E> = emptyList(),
    val loading: Boolean = true,
    val failure: AccountAttachmentFailure? = null,
    val hasMore: Boolean = false,
    val initialized: Boolean = false,
    val nextExpiry: ULong? = null,
    val resuming: Boolean = false,
    val emptyBatches: Int = 0,
    val batches: Int = 0,
)

/** Normalized native page read shared by account and group attachment pagers. */
internal sealed interface AttachmentPageOutcome<out C : AutoCloseable, out V : AutoCloseable, out E> {
    class Page<C : AutoCloseable, V : AutoCloseable, E>(
        val entries: List<E>,
        val version: V,
        val nextCursor: C?,
        val hasMore: Boolean,
        val nextExpiry: ULong? = null,
    ) : AttachmentPageOutcome<C, V, E>

    data object RestartRequired : AttachmentPageOutcome<Nothing, Nothing, Nothing>

    data object CursorMismatch : AttachmentPageOutcome<Nothing, Nothing, Nothing>

    data object InvalidQuery : AttachmentPageOutcome<Nothing, Nothing, Nothing>

    data object InvalidLimit : AttachmentPageOutcome<Nothing, Nothing, Nothing>
}

/** MDK refused the query's IDs or dates; distinct from a read failure because a retry cannot help. */
private class InvalidAttachmentQueryException : IOException("Attachment query rejected")
