package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentBodyRemovalFfi
import dev.ipf.marmotkit.AttachmentBodyRemovalPageFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext

/**
 * One active-account journal lane. Cancellation retires a worker immediately, while the shared lane waits for
 * non-cooperative native/disk work to return before admitting another account. Evictors must check their supplied
 * lifecycle guard before publishing mutations after any suspension or external work.
 */
internal class AttachmentRemovalJournalCoordinator(
    private val scope: CoroutineScope,
    private val cursors: AttachmentRemovalCursorStore,
    private val evict: suspend (AttachmentRemovalOwner, List<AttachmentBodyRemovalFfi>, () -> Boolean) -> Unit,
    private val reconcile: suspend (AttachmentRemovalOwner, () -> Boolean) -> Unit,
    private val ioContext: CoroutineContext = Dispatchers.IO,
    private val onFailure: (AttachmentRemovalOwner, Exception) -> Unit = { _, _ -> },
    private val maxPages: Int = 64,
) {
    private val lock = cursors.lifecycleLock
    private val lane = Mutex()
    private var active: Session? = null
    private var worker: Worker? = null
    private var requested = false
    private var pauses = 0

    /** Binds a native runtime/session token and starts catch-up whenever that session becomes active. */
    fun activate(
        owner: AttachmentRemovalOwner,
        sessionToken: Any,
        readPage: suspend (String?, UInt) -> AttachmentBodyRemovalPageFfi,
    ) = synchronized(lock) {
        if (active?.owner == owner && active?.token == sessionToken) {
            requestLocked()
        } else {
            retireWorker()
            active = Session(owner, sessionToken, readPage)
            requestLocked()
        }
    }

    /** Coalesces triggers for the active owner; an inactive owner catches up on its next activation. */
    fun request(owner: AttachmentRemovalOwner? = null) =
        synchronized(lock) {
            if (active != null && (owner == null || active?.owner == owner)) requestLocked()
        }

    /** Retires the current session before a caller clears its cursor or releases its runtime. */
    fun deactivate() =
        synchronized(lock) {
            active = null
            requested = false
            retireWorker()
        }

    /** Retires only a matched active account and atomically removes its persisted checkpoints. */
    fun removeAccounts(match: AccountResidueMatch) =
        synchronized(lock) {
            active?.owner?.let { owner ->
                if (match.owner(owner.label, owner.accountIdHex)) deactivate()
            }
            cursors.removeAccounts(match)
        }

    /**
     * Temporarily retires journal work during app-data erase. Close the guard in finally on refusal/defer; an
     * accepted platform erase can retain it. Nested guards restore work only after the last guard closes.
     */
    fun pause(): AutoCloseable =
        synchronized(lock) {
            pauses++
            retireWorker()
            var closed = false
            AutoCloseable {
                synchronized(lock) {
                    if (!closed) {
                        closed = true
                        pauses--
                        if (pauses == 0 && active != null) requestLocked()
                    }
                }
            }
        }

    /** Records a final trigger even while the preceding pass is about to finish. Caller holds [lock]. */
    private fun requestLocked() {
        requested = true
        val session = active ?: return
        if (pauses > 0 || worker != null) return
        val next = Worker(session)
        worker = next
        next.job = scope.launch(ioContext, start = CoroutineStart.LAZY) { runWorker(next) }
        next.job.start()
    }

    /** Invalidates the fence before cancellation, including callbacks that swallow coroutine cancellation. */
    private fun retireWorker() {
        val retired = worker
        worker = null
        retired?.job?.cancel()
    }

    /** Serializes entire passes, including stale non-cooperative calls, without blocking activation on their exit. */
    private suspend fun runWorker(running: Worker) {
        try {
            lane.withLock {
                while (beginPass(running)) {
                    val result = drain(running).drain()
                    synchronized(lock) {
                        if (isCurrent(running) && result == AttachmentRemovalDrainResult.MORE) requested = true
                    }
                    yield()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            // Any non-cancellation drain or disk failure defers acknowledgement and reports through onFailure.
            @Suppress("TooGenericExceptionCaught")
            failure: Exception,
        ) {
            if (isCurrent(running)) onFailure(running.session.owner, failure)
        } finally {
            synchronized(lock) {
                if (worker === running) {
                    worker = null
                    if (requested) requestLocked()
                }
            }
        }
    }

    /** Consumes one trigger atomically with the decision to release this worker at the end of catch-up. */
    private fun beginPass(running: Worker): Boolean =
        synchronized(lock) {
            if (!isCurrent(running)) return@synchronized false
            if (!requested) {
                worker = null
                return@synchronized false
            }
            requested = false
            true
        }

    /** Binds every operation and the atomic checkpoint guard to one immutable session. */
    private fun drain(running: Worker): AttachmentRemovalJournalDrain {
        val owner = running.session.owner
        val current = { isCurrent(running) }
        return AttachmentRemovalJournalDrain(
            loadCursor = { cursors.read(owner) },
            readPage = running.session.readPage,
            reconcile = { reconcile(owner, current) },
            evict = { evict(owner, it, current) },
            commit = { cursors.commit(owner, it, current) },
            current = current,
            maxPages = maxPages,
            visited = running.visited,
        )
    }

    /** Checks worker identity as well as session identity so a resumed pause never revives old callbacks. */
    private fun isCurrent(running: Worker): Boolean =
        synchronized(lock) {
            worker === running && active === running.session && pauses == 0 && running.job.isActive
        }

    /** Native reader bound at activation, never looked up from mutable global account state. */
    private class Session(
        val owner: AttachmentRemovalOwner,
        val token: Any,
        val readPage: suspend (String?, UInt) -> AttachmentBodyRemovalPageFfi,
    )

    /** A cancellation generation that cannot become current again after retirement. */
    private class Worker(
        val session: Session,
    ) {
        lateinit var job: Job
        val visited = mutableSetOf<String>()
    }
}
