package dev.ipf.whitenoise.android.media.sandbox

import android.os.HandlerThread
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Once its process is gone and unbound, a retiring preview worker is released as soon as the last source closes.
 * The test clock never advances, so the delayed checks that a device would run cannot release the worker here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, shadows = [BorrowedDescriptorStatShadow::class])
internal class AutomaticAvSourceCleanupTest : AutomaticMediaBindingTestBase() {
    private val context = BindingFixture(ApplicationProvider.getApplicationContext(), reply = false)
    private val transport =
        IsolatedAutomaticAvTransport(context, "automatic_av", processWitnessFactory = context::processWitness)
    private val file = java.io.File.createTempFile("av-source-cleanup-", ".bin")
    private val finishCleanup = CountDownLatch(1)
    private val calls = mutableListOf<AutomaticCall>()

    /** Gives the probes one readable byte. */
    @Before
    fun writeSource() = file.writeBytes(byteArrayOf(1))

    /** Ends every caller and worker a failed assertion left behind. */
    @After
    fun closeTransport() {
        finishCleanup.countDown()
        calls.forEach { it.interruptAndJoin() }
        context.dieAll()
        transport.close()
        file.delete()
    }

    /** The account changes while a worker runs, and closing the old account's source outlasts that worker. */
    @Test
    fun aSourceCleanupThatEndsLastReleasesTheRetiringWorker() {
        val timer = sourceTimer()
        timer.execute { finishCleanup.await(10, TimeUnit.SECONDS) }
        val probe = startProbe()
        val retiring = context.next()
        assertTrue(retiring.remote.decoded.await(2, TimeUnit.SECONDS))

        transport.activateSession()
        endWorker(retiring)
        probe.join()
        drainWorkerThreads()
        assertNotNull("The source cleanup still holds the lane", heldWorker())
        finishCleanup.countDown()

        assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS))
        assertNull("The last cleanup must release the worker", heldWorker())
    }

    /** The next operation holds the last source, on its own thread, while the worker before it goes away. */
    @Test
    fun anOperationThatEndsLastReleasesTheRetiringWorker() {
        val probe = startProbe()
        val retiring = context.next()
        assertTrue(retiring.remote.decoded.await(2, TimeUnit.SECONDS))
        probe.interruptAndJoin()
        val reading = CountDownLatch(1)
        val next =
            startAutomatic {
                transport.serialized { ticket ->
                    ticket.session.sources.withInput(byteArrayOf(1)) {
                        reading.countDown()
                        finishCleanup.await(10, TimeUnit.SECONDS)
                    }
                }
            }.also { calls += it }
        assertTrue(reading.await(2, TimeUnit.SECONDS))

        endWorker(retiring)
        assertNotNull("The open source still holds the lane", heldWorker())
        finishCleanup.countDown()
        next.join()

        assertNull("The last cleanup must release the worker", heldWorker())
    }

    /** A cleanup that ends late finds a newer worker in use, which must keep running and deliver its result. */
    @Test
    fun aLateSourceCleanupLeavesAWorkerInUseAlone() {
        val timer = sourceTimer()
        val sources = checkNotNull(transport.activeSession()).sources
        val probe = startProbe()
        val active = context.next()
        assertTrue(active.remote.decoded.await(2, TimeUnit.SECONDS))
        val held = heldWorker()

        sources.close()
        assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS))

        assertSame(held, heldWorker())
        drainWorkerThreads()
        assertEquals("The worker must not be told to retire", 1L, active.remote.retired.count)
        assertTrue("The worker must stay bound", context.unbound.isEmpty())
        deliverAutomaticReply(active, success = true)
        probe.join()
        assertTrue(probe.result.get() is MediaProbe)
    }

    /** Starts one preview that reads the local file. */
    private fun startProbe() = startAutomatic { transport.probe(file, 1, false) }.also { calls += it }

    /** Ends the retiring [worker] and returns once every check that its end starts has run. */
    private fun endWorker(worker: Bound) {
        assertTrue(worker.remote.retired.await(2, TimeUnit.SECONDS))
        drainWorkerThreads()
        worker.remote.die()
        drainWorkerThreads()
        assertEquals("The worker must already be unbound", 1, context.unbound.size)
    }

    /** Runs what is already queued on the retirement thread and then on the callback thread, at the same clock. */
    private fun drainWorkerThreads() {
        val retirement = transport.lazyField<ExecutorService>("retirementThread")
        if (retirement.isInitialized()) retirement.value.submit {}.get(2, TimeUnit.SECONDS)
        val callbacks = transport.lazyField<HandlerThread>("callbackThread")
        if (callbacks.isInitialized()) shadowOf(callbacks.value.looper).idle()
    }

    /** Opens the current session's source timer the way a provider read does, and returns its one thread. */
    private fun sourceTimer(): ExecutorService {
        val sources = checkNotNull(transport.activeSession()).sources
        sources.withProviderDeadline { _, _ -> true }
        return sources.lazyField<ExecutorService>("sourceTimer").value
    }

    /** The worker that occupies the lane now, if any. */
    private fun heldWorker(): Any? {
        val lock = checkNotNull(transport.field("bindingLock"))
        return synchronized(lock) { transport.field("worker") }
    }

    /** Reads one private lazy field of this fixture owner. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.lazyField(name: String): Lazy<T> = field(name) as Lazy<T>

    /** Reads one private field of this fixture owner. */
    private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
}
