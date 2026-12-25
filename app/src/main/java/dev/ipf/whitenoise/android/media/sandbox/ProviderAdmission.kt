package dev.ipf.whitenoise.android.media.sandbox

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Lets one provider read run at a time and bounds the reads that were given up but have not returned.
 *
 * A provider can ignore cancellation, so a read past its deadline may keep its thread for as long as the provider
 * stays silent. Such a read moves to one of [abandonedLimit] other places and the next read may start. When those are
 * taken it keeps its admission, so at most [abandonedLimit] + 1 reads are ever inside a provider.
 */
internal class ProviderAdmission(
    abandonedLimit: Int = ABANDONED_LIMIT,
) {
    private val active = Semaphore(1)
    private val abandoned = Semaphore(abandonedLimit)

    /**
     * Waits until the running read ends or is given up after [readDeadlineMs], and returns null when it does neither.
     * The wait is a little longer than that deadline, so two reads that begin together do not tie on it.
     */
    fun acquire(readDeadlineMs: Long): Read? {
        val waitMs = readDeadlineMs + HAND_OVER_MS
        return if (active.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) Read() else null
    }

    /** One admitted read. [end] must be called exactly once, when the provider has returned. */
    inner class Read {
        private var place = active
        private var ended = false

        /** Gives this read up and admits the next one, unless too many given-up reads are still out. */
        @Synchronized
        fun abandon() {
            if (ended || place === abandoned || !abandoned.tryAcquire()) return
            place = abandoned
            active.release()
        }

        /** Returns the place this read holds. */
        @Synchronized
        fun end() {
            if (ended) return
            ended = true
            place.release()
        }
    }

    private companion object {
        /** Each place can cost one blocked thread and one open provider call. */
        const val ABANDONED_LIMIT = 3

        /** Time for a late watchdog to give the running read up. */
        const val HAND_OVER_MS = 1_000L
    }
}
