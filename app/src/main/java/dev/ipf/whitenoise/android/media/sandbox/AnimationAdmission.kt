package dev.ipf.whitenoise.android.media.sandbox

import dev.ipf.whitenoise.android.media.AnimationAdmissionBusyException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** What inline playback sees of admission, so a busy worker is never mistaken for a failed decode. */
internal interface InlineAnimationAdmission {
    /** Bumps whenever a lease, waiter or group demand changes, including confirmed death of a closed worker. */
    val availabilityGeneration: StateFlow<Long>

    /** Counts inline refusals and inline startups retired by higher-priority demand. */
    val inlineDeferrals: Long

    /** Whether an inline request would be admitted now. */
    fun inlineOpen(): Boolean
}

/** One physical worker; interactive > group thumbnail > opportunistic inline playback. */
internal class AnimationAdmission(
    private val nanoTime: () -> Long = System::nanoTime,
) : InlineAnimationAdmission {
    internal enum class Purpose { Interactive, GroupThumbnail, Inline }

    private val permit = Semaphore(1, true)
    private val lock = Object()
    private var interactiveWaiters = 0
    private var current: Lease? = null
    private val pendingGroups = ArrayDeque<GroupDemand>()
    private val availability = MutableStateFlow(0L)
    private var deferrals = 0L

    override val availabilityGeneration: StateFlow<Long> = availability.asStateFlow()

    override val inlineDeferrals: Long get() = synchronized(lock) { deferrals }

    override fun inlineOpen(): Boolean =
        synchronized(lock) {
            interactiveWaiters == 0 && pendingGroups.isEmpty() && permit.availablePermits() > 0
        }

    /** Higher-priority demand displacing an inline lease defers that row, callers hold the lock. */
    private fun displaceInline(): Lease? = current?.takeIf { it.purpose == Purpose.Inline }?.also { deferrals++ }

    /** A mounted source owner's FIFO demand survives finite IO waits and coroutine parking. */
    inner class GroupDemand internal constructor() : java.io.Closeable {
        private var closed = false
        private var coolingDown = false
        private var queued = false

        /**
         * Appends the demand to the FIFO tail unless it is closed, cooling down or already queued, and retires an
         * inline lease outside the lock so group thumbnails pre-empt opportunistic playback.
         */
        internal fun enqueue() {
            val retire =
                synchronized(lock) {
                    if (closed || coolingDown || queued) return@synchronized null
                    queued = true
                    pendingGroups.addLast(this)
                    changed()
                    displaceInline()
                }
            retire?.retire()
        }

        /** Fault backoff must not reserve the worker ahead of healthy pending groups. */
        fun beginBackoff() =
            synchronized(lock) {
                if (closed) return@synchronized
                coolingDown = true
                unqueue()
                changed()
            }

        /** Ends fault backoff and requeues the demand at the FIFO tail, unless it was closed meanwhile. */
        fun endBackoff() {
            synchronized(lock) {
                if (closed) return
                coolingDown = false
            }
            enqueue()
        }

        /** Drops the demand from the queue without signalling, callers hold the lock and notify as needed. */
        private fun unqueue() {
            pendingGroups.remove(this)
            queued = false
        }

        /** Dequeues the demand only when it is the eligible head, so the caller may turn it into a lease. */
        internal fun takeIfHead(): Boolean {
            if (closed || coolingDown || pendingGroups.firstOrNull() !== this) return false
            unqueue()
            return true
        }

        /** An expired startup acquired no capability; preserve its original FIFO position. */
        internal fun restoreHead() {
            if (!closed && !coolingDown && !queued) {
                queued = true
                pendingGroups.addFirst(this)
            }
        }

        /** Whether this open, healthy demand is first in the FIFO queue, callers hold the admission lock. */
        internal fun isHead(): Boolean = !closed && !coolingDown && pendingGroups.firstOrNull() === this

        /** Permanently withdraws the demand and wakes waiters, later enqueue or backoff calls become no-ops. */
        override fun close() =
            synchronized(lock) {
                if (!closed) {
                    closed = true
                    unqueue()
                    changed()
                }
            }
    }

    /** A new ticket already queued at the FIFO tail, its owner must [GroupDemand.close] it when unmounted. */
    fun groupDemand(): GroupDemand = GroupDemand().also { it.enqueue() }

    /** Bumps the availability generation and wakes monitor waiters, callers must hold [lock]. */
    private fun changed() {
        availability.value++
        lock.notifyAll()
    }

    /** Inline callers never queue; only higher-priority demand can retire their lease. */
    fun acquire(
        decorative: Boolean,
        timeoutMillis: Long,
    ): Lease? = acquireUntil(decorative, nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis))

    /**
     * Inline callers succeed only when the permit is free and no interactive or group demand waits. Interactive
     * callers register as waiters, retire any non-interactive lease, and wait on the fair permit until the deadline.
     */
    private fun acquireUntil(
        decorative: Boolean,
        deadlineNanos: Long,
    ): Lease? {
        if (decorative) {
            return synchronized(lock) {
                if (interactiveWaiters != 0 || pendingGroups.isNotEmpty() || !permit.tryAcquire()) {
                    deferrals++
                    null
                } else {
                    Lease(Purpose.Inline, deadlineNanos).also { current = it }
                }
            }
        }
        val retire =
            synchronized(lock) {
                interactiveWaiters++
                displaceInline() ?: current?.takeIf { it.purpose != Purpose.Interactive }
            }
        return try {
            retire?.retire()
            if (permit.tryAcquire((deadlineNanos - nanoTime()).coerceAtLeast(0L), TimeUnit.NANOSECONDS)) {
                synchronized(lock) { Lease(Purpose.Interactive, deadlineNanos).also { current = it } }
            } else {
                null
            }
        } finally {
            synchronized(lock) {
                interactiveWaiters--
                changed()
            }
        }
    }

    /** Compatibility for finite callers; mounted group owners pass their persistent ticket instead. */
    fun awaitDecorative(timeoutMillis: Long = MediaDecodePolicy.DEADLINE_MS): Lease {
        val demand = groupDemand()
        return try {
            awaitDecorativeUntil(nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis), demand)
        } finally {
            demand.close()
        }
    }

    /**
     * Blocks on the admission monitor until [demand] is the FIFO head with no interactive waiter and a free permit,
     * then grants a group-thumbnail lease. Throws [AnimationAdmissionBusyException] at the absolute deadline so the
     * owner can suspend on the availability generation rather than keep a thread blocked.
     */
    private fun awaitDecorativeUntil(
        deadlineNanos: Long,
        demand: GroupDemand,
    ): Lease {
        demand.enqueue()
        return synchronized(lock) {
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("group playback cancelled")
                // Preserve a ready FIFO head even when the wake coincides with its blocking deadline.
                if (demand.isHead() && interactiveWaiters == 0 && permit.tryAcquire()) {
                    check(demand.takeIfHead())
                    return@synchronized Lease(Purpose.GroupThumbnail, deadlineNanos, demand).also { current = it }
                }
                val remaining = deadlineNanos - nanoTime()
                if (remaining <= 0L) {
                    throw AnimationAdmissionBusyException(
                        availability,
                        availability.value,
                        demand.isHead() && interactiveWaiters == 0 && permit.availablePermits() > 0,
                    )
                }
                TimeUnit.NANOSECONDS.timedWait(lock, remaining)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    /** Startup preemption has one monotonic budget, not one fresh deadline per OPEN. */
    fun <T : Any> decode(
        decorative: Boolean,
        waitForDecorativeAdmission: Boolean,
        timeoutMillis: Long,
        demand: GroupDemand? = null,
        open: (Lease) -> T?,
    ): T? {
        val waitingGroup = decorative && waitForDecorativeAdmission
        val ownedDemand = if (waitingGroup && demand == null) groupDemand() else null
        val ticket = demand ?: ownedDemand
        val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var result: T? = null
        var retry = true
        try {
            while (retry) {
                val lease = startupLease(decorative, deadline, if (waitingGroup) ticket else null) ?: break
                if (Thread.currentThread().isInterrupted) {
                    lease.release() // Cancellation before OPEN owns no worker capability.
                    throw InterruptedException("group playback cancelled before OPEN")
                }
                result = open(lease)
                retry = result == null && waitingGroup && lease.wasPreempted()
                if (retry) {
                    // Requeue at the tail without refreshing the total startup deadline.
                    checkNotNull(ticket).enqueue()
                    retry = !expireStartup(deadline, ticket)
                }
            }
            return result
        } finally {
            ownedDemand?.close()
        }
    }

    /** Both sides of acquisition share the original total budget; an unused grant never reaches OPEN. */
    private fun startupLease(
        decorative: Boolean,
        deadline: Long,
        ticket: GroupDemand?,
    ): Lease? {
        if (expireStartup(deadline, ticket)) return null
        val lease = if (ticket != null) awaitDecorativeUntil(deadline, ticket) else acquireUntil(decorative, deadline)
        return if (lease == null || expireStartup(deadline, ticket, lease)) null else lease
    }

    /** An expired total startup budget can never issue OPEN, even after a ready acquisition. */
    private fun expireStartup(
        deadline: Long,
        ticket: GroupDemand?,
        unused: Lease? = null,
    ): Boolean {
        if (nanoTime() - deadline < 0L) return false
        if (ticket == null) {
            unused?.release()
            return true
        }
        if (unused == null) ticket.enqueue()
        synchronized(lock) {
            if (unused != null) {
                ticket.restoreHead()
                unused.release() // No binding or OPEN was issued from this grant.
            }
            throw AnimationAdmissionBusyException(
                availability,
                availability.value,
                ticket.isHead() && interactiveWaiters == 0 && permit.availablePermits() > 0,
            )
        }
    }

    inner class Lease internal constructor(
        internal val purpose: Purpose,
        internal val deadlineNanos: Long,
        private val demand: GroupDemand? = null,
    ) {
        /** Same absolute admission deadline; session startup never receives a fresh duration. */
        internal fun remainingNanos(): Long = (deadlineNanos - nanoTime()).coerceAtLeast(0L)

        internal val decorative: Boolean get() = purpose != Purpose.Interactive
        private var retirementRequested = false
        private var retirement: (() -> Unit)? = null
        private var released = false

        internal fun wasPreempted(): Boolean = synchronized(lock) { retirementRequested }

        fun onRetire(callback: () -> Unit) {
            val requested =
                synchronized(lock) {
                    retirement = callback
                    retirementRequested
                }
            if (requested) callback()
        }

        internal fun retire() {
            val callback =
                synchronized(lock) {
                    if (retirementRequested) return
                    retirementRequested = true
                    retirement
                }
            // Requeue before the physical retirement callback can acknowledge death.
            demand?.enqueue()
            callback?.invoke()
        }

        /** Only confirmed worker death, or a proved no-bind path, may release physical capacity. */
        fun release() =
            synchronized(lock) {
                if (!released) {
                    released = true
                    if (current === this) current = null
                    permit.release()
                    changed()
                }
            }
    }
}

/**
 * The process's single worker admission. Only [IsolatedAnimationSession] acquires or releases it; other callers
 * only observe [AnimationAdmission.availabilityGeneration], which also changes on confirmed death of a closed worker.
 */
internal val processAnimationAdmission = AnimationAdmission()
