package dev.ipf.whitenoise.android.media.sandbox

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Lets one provider read run at a time and bounds the reads that are past their deadline but have not returned.
 *
 * A provider can ignore cancellation, so a read past its deadline may keep its thread for as long as the provider
 * stays silent. The next read then starts anyway, while at most [abandonedLimit] such reads are out. With the running
 * one, at most [abandonedLimit] + 1 reads are ever inside a provider. The waiting read decides this itself, so it does
 * not depend on a timer that a silent provider could also hold up.
 */
internal class ProviderAdmission(
    private val abandonedLimit: Int = ABANDONED_LIMIT,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var running: Read? = null
    private var abandoned = 0

    /**
     * Admits a read that may take [readDeadlineMs]. Waits while an earlier read runs, a little longer than that
     * deadline so that two reads that begin together do not tie on it, and returns null when no place came free.
     */
    fun acquire(readDeadlineMs: Long): Read? =
        lock.withLock {
            val readNanos = TimeUnit.MILLISECONDS.toNanos(readDeadlineMs)
            var waitNanos = readNanos + TimeUnit.MILLISECONDS.toNanos(HAND_OVER_MS)
            while (!placeIsFree() && waitNanos > 0L) {
                val step = running?.remainingNanos()?.takeIf { it > 0L } ?: waitNanos
                val slice = minOf(step, waitNanos)
                waitNanos -= slice - changed.awaitNanos(slice)
            }
            if (placeIsFree()) admit(readNanos) else null
        }

    /** Whether a read may start now, by itself or by leaving an overdue one behind. */
    private fun placeIsFree(): Boolean {
        val overdue = (running ?: return true).remainingNanos() <= 0L
        return overdue && abandoned < abandonedLimit
    }

    /** Makes a new read the running one and leaves the overdue one, if there is one, behind. */
    private fun admit(readNanos: Long): Read {
        if (running != null) abandoned++
        return Read(System.nanoTime() + readNanos).also { running = it }
    }

    /** One admitted read. [end] must be called when the provider has returned. */
    inner class Read internal constructor(
        private val deadlineNanos: Long,
    ) {
        private var ended = false

        /** The time this read has left, zero or less when it is overdue. */
        internal fun remainingNanos(): Long = deadlineNanos - System.nanoTime()

        /** Returns the place this read holds, once. */
        fun end() =
            lock.withLock {
                if (!ended) {
                    ended = true
                    if (running === this) running = null else abandoned--
                    changed.signalAll()
                }
            }
    }

    private companion object {
        /** Each place can cost one blocked thread and one open provider call. */
        const val ABANDONED_LIMIT = 3

        /** Slack for a read that starts waiting at the same moment as the running one began. */
        const val HAND_OVER_MS = 1_000L
    }
}
