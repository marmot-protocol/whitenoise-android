package dev.ipf.whitenoise.android.media

import androidx.annotation.VisibleForTesting
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Counts deleted messages whose files are not cleaned up yet. Links to handed-out attachments do not say which
 * message they came from without a disk read, so a share back waits for all of them. A restart ends every link.
 */
internal object DeletedMessageCleanups {
    private val pending = AtomicInteger()

    val isPending: Boolean get() = pending.get() > 0

    /** Call as soon as the deletion is committed, and [end] exactly once when its cleanup finishes or is cancelled. */
    fun begin() {
        pending.incrementAndGet()
    }

    fun end() {
        pending.decrementAndGet()
    }

    /** One cleanup whose beginning and end can fall on different threads or paths. Each counts once. */
    class Cleanup {
        private val open = AtomicBoolean()

        fun begin() {
            if (open.compareAndSet(false, true)) DeletedMessageCleanups.begin()
        }

        fun end() {
            if (open.compareAndSet(true, false)) DeletedMessageCleanups.end()
        }
    }

    /** Drops counts left by an earlier test whose main looper was reset before its cleanup ended. */
    @VisibleForTesting
    internal fun clearForTesting() = pending.set(0)
}
