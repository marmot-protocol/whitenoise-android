package dev.ipf.whitenoise.android.media.sandbox

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Coalesces adjacent files only while their caller and trusted account/session domain still match. */
internal class AutomaticAvFileQueue {
    private val lock = ReentrantLock()
    private val enqueued = lock.newCondition()
    private val waiting = ArrayDeque<Call>()

    /**
     * Register before waiting for the existing lane. If the wait expires or is interrupted, closing the
     * registration detaches its receiver and discards any late result.
     */
    fun <T> await(
        call: Call,
        block: () -> T?,
    ): T? {
        lock.withLock {
            waiting.addLast(call)
            enqueued.signal()
        }
        try {
            return block()
        } finally {
            lock.withLock {
                waiting.remove(call)
                call.awaiting = false
                call.outcome?.output?.discard()
                call.outcome = null
            }
        }
    }

    /** Claims at most the next request, without skipping an unrelated domain or operation. */
    fun claimNext(call: Call): Call? =
        lock.withLock {
            waiting.remove(call)
            if (waiting.isEmpty()) enqueued.awaitNanos(TimeUnit.MILLISECONDS.toNanos(COLLECT_MS))
            val next =
                waiting.firstOrNull()?.takeIf {
                    val sameOperation = it.request.operation == call.request.operation
                    it.session === call.session && it.domain == call.domain && sameOperation
                }
            if (next != null) {
                waiting.removeFirst()
                next.paired = true
            }
            next
        }

    /** Deliver only to a caller that still owns its registration. */
    fun finish(
        call: Call,
        outcome: Outcome,
    ) = lock.withLock {
        if (call.awaiting) call.outcome = outcome else outcome.output?.discard()
        call.done.countDown()
    }

    /** A claimed follower may finish after its original wait to acquire the lane has expired. */
    fun awaitOutcome(
        call: Call,
        deadline: Long,
    ): Outcome? {
        val claimed =
            lock.withLock {
                if (!call.paired) waiting.remove(call)
                call.paired
            }
        if (!claimed || !call.done.await(deadline, TimeUnit.MILLISECONDS)) return null
        return lock.withLock {
            call.outcome.also { call.outcome = null }
        }
    }

    internal class Call(
        val session: IsolatedAutomaticAvTransport.Session,
        val domain: AutomaticAvDomain,
        val file: File,
        val request: MediaDecodeRequest,
        val refusalKey: String,
    ) {
        var awaiting = true

        // Both reads and writes occur while the caller holds the transport's lane.
        var paired = false
        val done = CountDownLatch(1)
        var outcome: Outcome? = null
    }

    /** A peer that never replied may get one independent attempt after exact retirement. */
    internal data class Outcome(
        val output: AutomaticAvFileOutput?,
        val retry: Boolean = false,
    )

    private companion object {
        const val COLLECT_MS = 6L
    }
}

/** Owns one caller's result until it is returned or discarded on revocation. */
internal data class AutomaticAvFileOutput(
    val probe: MediaProbe? = null,
    val waveform: FloatArray? = null,
) {
    /** Release an unclaimed poster. Waveform scalars require no explicit cleanup. */
    fun discard() {
        probe?.let(::disposeProbe)
    }
}
