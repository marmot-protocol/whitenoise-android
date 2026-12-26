package dev.ipf.whitenoise.android.media.sandbox

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.HandlerThread
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** The lane of posters, durations and waveforms after Android stopped a worker that was still starting. */
@RunWith(RobolectricTestRunner::class)
@Config(
    application = android.app.Application::class,
    shadows = [BorrowedDescriptorStatShadow::class, ScriptedKernelShadow::class],
)
class AutomaticAvStartTimeoutTest {
    private val context = SilentBindings(ApplicationProvider.getApplicationContext())
    private val transport = IsolatedAutomaticAvTransport(context)
    private val file = File.createTempFile("start-timeout-", ".bin").apply { writeBytes(byteArrayOf(1)) }

    /** Starts from an empty kernel. */
    @Before
    fun setUp() = ScriptedKernelShadow.alive.clear()

    /** Stops the lane's threads, which a worker still held at the end keeps alive by design. */
    @After
    fun tearDown() {
        transport.close()
        callbacks().quitSafely()
        file.delete()
    }

    /** The lane opens again for one new worker, but only once Android's record and the kernel both say so. */
    @Test
    fun aVisibleStartTimeoutRecordFreesTheLaneForANewWorker() {
        val (instance, connection) = start()
        connection.onBindingDied(COMPONENT)
        assertHeld()

        ScriptedKernelShadow.alive += WORKER_PID
        fileExitRecord(context, instance, WORKER_PID)
        assertHeld()

        ScriptedKernelShadow.alive -= WORKER_PID
        assertTrue("The lane stays blocked after its worker is gone", released())
        assertEquals(listOf(connection), context.unbound)
        assertNotEquals(instance, start().first)
    }

    /** Neither an account reset nor another worker's record frees the lane, and the binding is kept until then. */
    @Test
    fun anAccountResetLeavesTheLaneHeldUntilTheRecordOfThisWorker() {
        val (instance, connection) = start()
        transport.activateSession()
        fileExitRecord(context, "x$instance", WORKER_PID)
        fileExitRecord(context, instance, WORKER_PID, description = "error during init")
        assertHeld()
        assertTrue("A worker that may still connect stays bound", context.unbound.isEmpty())

        fileExitRecord(context, instance, WORKER_PID)
        assertTrue(released())
        assertEquals(listOf(connection), context.unbound)
    }

    /** Requests a duration as production does and returns what Android was asked to bind. */
    private fun start(): Pair<String, ServiceConnection> {
        probe()
        return checkNotNull(context.bindings.poll(5, TimeUnit.SECONDS)) { "No worker was started" }
    }

    /** Starts one request off the main thread. */
    private fun probe(): FutureTask<MediaProbe?> {
        val request = FutureTask { transport.probe(file, 1, false) }
        Thread(request).start()
        return request
    }

    /** Requires the worker to keep the lane through a minute of checks and a new request to start nothing. */
    private fun assertHeld() {
        assertFalse("The lane was freed without proof", released())
        assertNull(probe().get(5, TimeUnit.SECONDS))
        assertNull("No second worker may start beside the first", context.bindings.poll())
    }

    /** Runs the lane's own release checks for up to a minute of device time and says if one freed the lane. */
    private fun released(): Boolean {
        repeat(CHECKED_SECONDS) {
            if (synchronized(field("bindingLock")!!) { field("worker") == null }) return true
            shadowOf(callbacks().looper).idleFor(Duration.ofSeconds(1))
        }
        return false
    }

    /** The thread on which the transport receives binding callbacks and repeats its checks. */
    @Suppress("UNCHECKED_CAST")
    private fun callbacks() = (field("callbackThread") as Lazy<HandlerThread>).value

    /** Reads a private field of the transport. */
    private fun field(name: String): Any? =
        IsolatedAutomaticAvTransport::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(transport)

    private companion object {
        const val WORKER_PID = 50_001
        const val CHECKED_SECONDS = 60
        val COMPONENT = ComponentName("dev.ipf.whitenoise", "MediaAvDecodeService")
    }
}
