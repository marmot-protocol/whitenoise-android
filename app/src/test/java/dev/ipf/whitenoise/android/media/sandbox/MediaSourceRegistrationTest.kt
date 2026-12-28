package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Forces the actual closed-check→lazy-scheduler interleaving without opening a provider or decoder. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class MediaSourceRegistrationTest {
    /** Close Before Timeout Registration Cannot Create A Late Executor. */
    @Test
    fun closeBeforeTimeoutRegistrationCannotCreateALateExecutor() {
        val resources = MediaParentResources()
        val source = MediaSourceAccess(ApplicationProvider.getApplicationContext<Context>(), resources)
        val invoked = AtomicBoolean()
        val result = AtomicReference<Result<Any?>?>()
        val operation =
            Thread {
                result.set(
                    runCatching {
                        source.withProviderDeadline { _, _ ->
                            invoked.set(true)
                            Any()
                        }
                    },
                )
            }
        val timer =
            MediaSourceAccess::class.java
                .getDeclaredField("sourceTimer")
                .apply { isAccessible = true }
                .get(source) as Lazy<*>

        @Suppress("UNCHECKED_CAST")
        val active =
            MediaSourceAccess::class.java
                .getDeclaredField("activeSource")
                .apply { isAccessible = true }
                .get(source) as AtomicReference<*>
        try {
            synchronized(resources) {
                operation.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (active.get() == null && System.nanoTime() < deadline) Thread.sleep(1)
                assertTrue("Both closed checks must have passed before closing", active.get() != null)
                // The operation is blocked in resources.task(), immediately before scheduler registration.
                source.close()
                assertFalse(timer.isInitialized())
            }
            operation.join(2000)
            assertFalse(operation.isAlive)
            assertTrue(checkNotNull(result.get()).isSuccess)
            assertNull(checkNotNull(result.get()).getOrNull())
            assertFalse(invoked.get())
            assertTrue(resources.available())
            source.close()
            assertFalse("A closed AV source must not leave a late scheduler alive", timer.isInitialized())
        } finally {
            operation.interrupt()
            operation.join(2000)
            // R3 fails the final assertion; stop only that synthetic executor for fixture hygiene.
            if (timer.isInitialized()) (timer.value as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }

    /** Still-image sources without a resource tracker also synchronize retirement against lazy watchdog creation. */
    @Test
    fun stillImageCloseBeforeTimeoutRegistrationCannotCreateALateExecutor() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = MediaSourceAccess(context)
        val invoked = AtomicBoolean()
        val result = AtomicReference<Result<Any?>?>()
        val operation =
            Thread {
                result.set(
                    runCatching {
                        source.withProviderDeadline { _, _ ->
                            invoked.set(true)
                            Any()
                        }
                    },
                )
            }
        val timer =
            MediaSourceAccess::class.java
                .getDeclaredField("sourceTimer")
                .apply { isAccessible = true }
                .get(source) as Lazy<*>

        @Suppress("UNCHECKED_CAST")
        val active =
            MediaSourceAccess::class.java
                .getDeclaredField("activeSource")
                .apply { isAccessible = true }
                .get(source) as AtomicReference<*>
        try {
            synchronized(source) {
                operation.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (active.get() == null && System.nanoTime() < deadline) Thread.sleep(1)
                assertTrue("Both closed checks must have passed before closing", active.get() != null)
                // The operation is parked on synchronized(source) immediately before watchdog registration.
                source.close()
                assertFalse(timer.isInitialized())
            }
            operation.join(2000)
            assertFalse(operation.isAlive)
            assertTrue(checkNotNull(result.get()).isSuccess)
            assertNull(checkNotNull(result.get()).getOrNull())
            assertFalse(invoked.get())
            source.close()
            assertFalse("A closed still-image source must not leave a late scheduler alive", timer.isInitialized())
            MediaSourceAccess(context).use { replacement ->
                assertEquals(true, replacement.withProviderDeadline { _, _ -> true })
            }
        } finally {
            operation.interrupt()
            operation.join(2000)
            if (timer.isInitialized()) (timer.value as java.util.concurrent.ExecutorService).shutdownNow()
        }
    }

    /** A provider timeout that is still closing its source when the caller leaves reports once its credit is back. */
    @Test
    fun aTimeoutThatOutlastsItsCallerReportsCleanupAfterReturningItsCredit() {
        val resources = MediaParentResources()
        val availableAtCallback = LinkedBlockingQueue<Boolean>()
        val source =
            MediaSourceAccess(ApplicationProvider.getApplicationContext<Context>(), resources) {
                availableAtCallback.put(resources.available())
            }
        val opened = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Expires the deadline as soon as the provider has opened its source, instead of after the real wait.
        val scheduler =
            object : ScheduledThreadPoolExecutor(1) {
                override fun schedule(
                    command: Runnable,
                    delay: Long,
                    unit: TimeUnit,
                ): ScheduledFuture<*> =
                    super.schedule(
                        Runnable {
                            check(opened.await(5, TimeUnit.SECONDS))
                            command.run()
                        },
                        0,
                        unit,
                    )
            }
        MediaSourceAccess::class.java
            .getDeclaredField("sourceTimer")
            .apply { isAccessible = true }
            .set(source, lazyOf(scheduler))
        try {
            val result =
                source.withProviderDeadline { _, capability ->
                    capability.set(
                        AutoCloseable {
                            closing.countDown()
                            release.await(10, TimeUnit.SECONDS)
                        },
                    )
                    opened.countDown()
                    closing.await(5, TimeUnit.SECONDS)
                }
            assertEquals("The timeout must be closing the source when the caller leaves", true, result)
            assertFalse("The running timeout keeps its credit", resources.available())
            assertNull("Nothing is reported while the timeout runs", availableAtCallback.peek())

            release.countDown()

            assertEquals(
                "The timeout must report its cleanup, with its credit already returned",
                true,
                availableAtCallback.poll(5, TimeUnit.SECONDS),
            )
        } finally {
            release.countDown()
            source.close()
            scheduler.shutdownNow()
        }
    }
}
