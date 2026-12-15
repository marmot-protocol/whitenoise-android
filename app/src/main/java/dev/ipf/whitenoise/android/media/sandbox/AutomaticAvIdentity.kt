package dev.ipf.whitenoise.android.media.sandbox

import android.os.IBinder
import android.os.Parcel
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Input-free READY precedes automatic AV descriptor handoff; pixel-v2 replies are unchanged. */
internal object AutomaticAvIdentity {
    const val MESSAGE = 12
    const val CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 1
    const val DESCRIPTOR = "dev.ipf.whitenoise.media.av.identity.v1"
    const val MAX_BYTES = 256
    const val POLL_MS = 100L
    const val QUICK_POLLS = 80
    const val HELD_POLL_MS = 1000L
    private const val AUTOMATIC_FAST_POLLS = 4
    private const val AUTOMATIC_FAST_POLL_MS = 10L

    /** Check promptly at the start of automatic retirement while preserving the regular poll times. */
    fun automaticObservationDelay(attempt: Int): Long =
        when {
            attempt < AUTOMATIC_FAST_POLLS -> AUTOMATIC_FAST_POLL_MS
            attempt == AUTOMATIC_FAST_POLLS -> POLL_MS - AUTOMATIC_FAST_POLLS * AUTOMATIC_FAST_POLL_MS
            else -> observationDelay(attempt - AUTOMATIC_FAST_POLLS)
        }

    /** Returns the bounded backoff used by process-absence observation rather than an admission timeout. */
    fun observationDelay(attempt: Int): Long = if (attempt < QUICK_POLLS) POLL_MS else HELD_POLL_MS
}

/** Sends the input-free identity callback before any automatic media descriptor is exposed. */
internal fun sendAutomaticAvIdentity(
    callback: IBinder,
    request: Int,
): Boolean {
    if (request <= 0) return false
    val data = Parcel.obtain()
    val response = Parcel.obtain()
    return try {
        data.writeInterfaceToken(AutomaticAvIdentity.DESCRIPTOR)
        data.writeInt(request)
        callback.transact(AutomaticAvIdentity.CALLBACK, data, response, 0) &&
            !response.hasFileDescriptors() &&
            response.dataAvail() == Int.SIZE_BYTES &&
            response.readInt() == 1
    } finally {
        response.recycle()
        data.recycle()
    }
}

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
