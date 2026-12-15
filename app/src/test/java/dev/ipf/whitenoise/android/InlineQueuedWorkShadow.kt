package dev.ipf.whitenoise.android

import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Runs each SharedPreferences disk write on the thread that queues it.
 *
 * Robolectric's reset between tests clears `QueuedWork`'s pending writes without running them. A write queued by
 * a background coroutine that outlives its test is then dropped, and the `apply()` or `commit()` waiting for it
 * never returns, keeping every lock its caller holds. With the write run inline, the reset has nothing to drop.
 * Robolectric's `apply()` and `commit()` already wait for the write, so callers see no other change.
 */
@Implements(className = "android.app.QueuedWork", isInAndroidSdk = false)
object InlineQueuedWorkShadow {
    /** Runs [work] on the calling thread so a test reset never finds it pending. */
    @JvmStatic
    @Implementation
    @Suppress("UnusedParameter") // Platform signature; there is no queue left to delay.
    fun queue(
        work: Runnable,
        shouldDelay: Boolean,
    ) {
        work.run()
    }
}
