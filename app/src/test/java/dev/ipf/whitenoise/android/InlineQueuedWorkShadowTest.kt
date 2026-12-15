package dev.ipf.whitenoise.android

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowQueuedWork
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A preference write queued just before Robolectric's between-test reset still runs. A dropped write leaves the
 * `apply()` or `commit()` that queued it waiting forever, with any lock its caller holds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InlineQueuedWorkShadowTest {
    /** A delayed write queued before [ShadowQueuedWork.reset] has already run when the reset returns. */
    @Test
    fun writeQueuedBeforeTheTestResetStillRuns() {
        val written = CountDownLatch(1)
        // apply() queues its write with a delay, which leaves it pending when the reset lands.
        queue({ written.countDown() }, shouldDelay = true)
        ShadowQueuedWork.reset()
        assertTrue("the reset dropped a queued preference write", written.await(2, TimeUnit.SECONDS))
    }

    /** Calls the hidden `QueuedWork.queue` the way `SharedPreferencesImpl` does. */
    private fun queue(
        work: Runnable,
        shouldDelay: Boolean,
    ) {
        Class
            .forName("android.app.QueuedWork")
            .getMethod("queue", Runnable::class.java, Boolean::class.javaPrimitiveType)
            .invoke(null, work, shouldDelay)
    }
}
