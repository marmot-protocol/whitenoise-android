package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val CANCELLATION_ACK_DEADLINE_MILLIS = 5_000L

/** A native admission whose acquisition a Cancel stopped before it ran; nothing reached MDK. */
internal class AttachmentAdmissionCancelledException : CancellationException("stopped before native admission")

/** Orders platform-originated Retry and Cancel commands without storing native transfer or retry state. */
@Suppress("TooGenericExceptionCaught") // Any native/platform exception must release the action lane and report failure.
internal class AttachmentUserActions(
    private val scope: CoroutineScope,
) {
    private class Lane {
        val lifetime = StalenessGuard()
        var tail: Deferred<*>? = null
        var retry: Deferred<Result<Boolean>>? = null
        var retryToken = 0L

        /** Only the current, unsettled Retry can share its native admission. */
        fun pendingRetry(): Deferred<Result<Boolean>>? =
            retry?.takeUnless {
                it.isCompleted || !lifetime.isCurrent(retryToken)
            }
    }

    private val lock = Any()
    private val lanes = mutableMapOf<String, Lane>()

    // Each Cancel takes the next stamp and records it for its attachment, which never forgets it: a later ticket is
    // always larger, so only work begun before the Cancel is dropped. Read without [lock], so the owner registry can
    // check a ticket under its own lock while a Retry callback holds this one (#4901).
    private val cancelStamp = AtomicLong()
    private val cancelledAt = ConcurrentHashMap<String, Long>()
    private val pending = MutableStateFlow<Set<String>>(emptySet())
    val pendingRetries = pending.asStateFlow()

    /** Coalesces pending taps, admitting native retry before durable work or viewer delivery. */
    fun retry(
        key: String,
        admit: suspend () -> Unit,
        onAccepted: () -> Unit,
        onFailure: (Throwable) -> Unit,
    ): Boolean = startRetry(key, admit, onAccepted, onFailure, ticket = null) != null

    /** Waits for the same admission used by a reader before a library tap starts materialization. */
    suspend fun retryAndAwait(
        key: String,
        ticket: Long,
        admit: suspend () -> Unit,
        onAccepted: () -> Unit,
    ): Boolean {
        val admission = startRetry(key, admit, onAccepted, {}, ticket) ?: return false
        val result = admission.await()
        return admissible(key, ticket) && result.getOrThrow()
    }

    /** Starts one native admission or shares its result with a library tap waiting to join it. */
    private fun startRetry(
        key: String,
        admit: suspend () -> Unit,
        onAccepted: () -> Unit,
        onFailure: (Throwable) -> Unit,
        ticket: Long?,
    ): Deferred<Result<Boolean>>? =
        synchronized(lock) {
            if (ticket != null && !admissible(key, ticket)) return null
            val lane = lanes.getOrPut(key, ::Lane)
            val existing = lane.pendingRetry()
            if (existing != null) {
                return existing.takeIf { ticket != null }
            }
            val token = lane.lifetime.advance()
            val previous = lane.tail

            fun isCurrent() = lane.lifetime.isCurrent(token) && (ticket == null || admissible(key, ticket))

            lateinit var owner: Deferred<Result<Boolean>>
            owner =
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        previous?.join()
                        if (!synchronized(lock) { isCurrent() }) return@async Result.success(false)
                        admit()
                        val accepted =
                            synchronized(lock) { isCurrent() && lane.lifetime.runIfCurrent(token, onAccepted) }
                        Result.success(accepted)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        val current =
                            synchronized(lock) {
                                isCurrent() && lane.lifetime.runIfCurrent(token) { onFailure(failure) }
                            }
                        if (current) Result.failure(failure) else Result.success(false)
                    } finally {
                        retire(key, lane, owner)
                    }
                }
            lane.tail = owner
            lane.retry = owner
            lane.retryToken = token
            pending.value += key
            owner.start()
            owner
        }

    /**
     * A ticket for download work starting now: a native admission made under it is dropped once a later Cancel of the
     * same attachment has run, wherever that admission reaches the lane (#4901).
     */
    fun ticket(): Long = cancelStamp.get()

    /**
     * Runs [demand], one native admission for download work started under [ticket] on behalf of the acquisition
     * [owner], as an action of [key]'s lane, and returns its result. A Cancel made while it runs waits for it, so
     * native cancellation always follows the admission. An admission a later Cancel of [key] superseded never runs
     * and throws [AttachmentTransferCancelledByUserException]; one whose [owner] ended on its own throws
     * [AttachmentAdmissionCancelledException], so a caller can tell the two apart (#4901).
     */
    suspend fun <T> admit(
        key: String,
        ticket: Long,
        owner: Job,
        demand: suspend () -> T,
    ): T =
        synchronized(lock) {
            requireAdmissible(key, ticket, owner)
            val lane = lanes.getOrPut(key, ::Lane)
            val previous = lane.tail
            lateinit var action: Deferred<T>
            action =
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        previous?.join()
                        synchronized(lock) { requireAdmissible(key, ticket, owner) }
                        demand()
                    } finally {
                        retire(key, lane, action)
                    }
                }
            lane.tail = action
            action.start()
            action
        }.await()

    /** Throws when a Cancel of [key] came after [ticket], or [owner] ended; called with [lock] held. */
    private fun requireAdmissible(
        key: String,
        ticket: Long,
        owner: Job,
    ) {
        if (!admissible(key, ticket)) throw AttachmentTransferCancelledByUserException()
        if (!owner.isActive) throw AttachmentAdmissionCancelledException()
    }

    /**
     * Records a user Cancel of [key]: download work ticketed before it is refused from here on. Called before the
     * Cancel stops any owner, so a superseded request cannot slip a new owner in after the stop (#4901).
     */
    fun fence(key: String) {
        cancelledAt.merge(key, cancelStamp.incrementAndGet(), ::maxOf)
    }

    /** Whether download work started under [ticket] may still act for [key], no Cancel of it having come since. */
    fun admissible(
        key: String,
        ticket: Long,
    ): Boolean = (cancelledAt[key] ?: 0L) <= ticket

    /** Fences pending handoffs immediately and executes native cancellation after any admitted retry. */
    fun cancel(
        key: String,
        action: suspend () -> Boolean,
        onResult: (Boolean) -> Unit = {},
    ): Deferred<Boolean> =
        synchronized(lock) {
            val lane = lanes.getOrPut(key, ::Lane)
            val token = lane.lifetime.advance()
            val previous = lane.tail
            pending.value -= key
            lateinit var owner: Deferred<Boolean>
            owner =
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        previous?.join()
                        val confirmed = action()
                        synchronized(lock) { lane.lifetime.runIfCurrent(token) { onResult(confirmed) } }
                        confirmed
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        synchronized(lock) { lane.lifetime.runIfCurrent(token) { onResult(false) } }
                        false
                    } finally {
                        retire(key, lane, owner)
                    }
                }
            lane.tail = owner
            scope.launch {
                delay(CANCELLATION_ACK_DEADLINE_MILLIS)
                synchronized(lock) {
                    if (!owner.isCompleted) lane.lifetime.runIfCurrent(token) { onResult(false) }
                }
            }
            owner.start()
            owner
        }

    /** Removes only the completed tail; older completions cannot retire a newer action. */
    private fun retire(
        key: String,
        lane: Lane,
        owner: Deferred<*>,
    ) {
        synchronized(lock) {
            if (lane.retry === owner) {
                lane.retry = null
                pending.value -= key
            }
            if (lane.tail === owner) lanes.remove(key, lane)
        }
    }
}
