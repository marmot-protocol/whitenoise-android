package dev.ipf.whitenoise.android.media.sandbox

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Pairs a file with the request admitted right behind it while their caller and trusted domain still match. */
internal class AutomaticAvFileQueue(
    private val lane: AutomaticAvLane,
) {
    private val lock = ReentrantLock()

    /**
     * Owns the caller's registration while it waits in the lane or for its partner. When the wait expires or is
     * interrupted, closing the registration detaches its receiver and discards any late result.
     */
    fun <T> await(
        call: Call,
        block: () -> T?,
    ): T? =
        try {
            block()
        } finally {
            lock.withLock {
                call.awaiting = false
                call.outcome?.output?.discard()
                call.outcome = null
            }
        }

    /**
     * Claims the request the lane would admit next, and only when it is a file of the same session, domain and
     * operation. Anything else at the head of the line, an unclassified probe included, ends the search: a
     * matching file behind it keeps its place.
     */
    fun claimNext(call: Call): Call? =
        lane.claimNext(COLLECT_MS) { next ->
            val follower = next as? Call
            if (follower == null || !call.mayShareWith(follower)) {
                false
            } else {
                follower.paired = true
                true
            }
        } as? Call

    /** Deliver only to a caller that still owns its registration. */
    fun finish(
        call: Call,
        outcome: Outcome,
    ) = lock.withLock {
        if (call.awaiting) call.outcome = outcome else outcome.output?.discard()
        call.done.countDown()
    }

    /** A claimed follower never takes a turn of its own, so its partner's exchange is its only result. */
    fun awaitOutcome(
        call: Call,
        deadline: Long,
    ): Outcome? {
        if (!call.paired || !call.done.await(deadline, TimeUnit.MILLISECONDS)) return null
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

        // Set by the lane's holder under the lane's lock, before this caller's wait in line returns.
        @Volatile var paired = false

        // Set and read on the caller's own thread: its reply arrived, but the shared worker's retirement did not.
        var stranded = false
        val done = CountDownLatch(1)
        var outcome: Outcome? = null

        /** One worker may see both files only when the same principal already holds both. */
        fun mayShareWith(other: Call): Boolean {
            val sameOwner = other.session === session && other.domain == domain
            return sameOwner && other.request.operation == request.operation
        }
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
