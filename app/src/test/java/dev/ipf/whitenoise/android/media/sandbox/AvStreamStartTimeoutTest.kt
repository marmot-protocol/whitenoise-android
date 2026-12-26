package dev.ipf.whitenoise.android.media.sandbox

import android.app.ApplicationExitInfo
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Binder
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Process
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
import org.robolectric.shadows.ShadowBinder
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Playback and transcription after Android stopped a worker that was still starting. The production stream runs against
 * scripted Android facts: its bindings, its exit records and the kernel's answer about a PID.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    application = android.app.Application::class,
    shadows = [BorrowedDescriptorStatShadow::class, ScriptedKernelShadow::class],
)
class AvStreamStartTimeoutTest {
    private val context = SilentBindings(ApplicationProvider.getApplicationContext())
    private val file = File.createTempFile("start-timeout-", ".bin").apply { writeBytes(byteArrayOf(1)) }
    private val streams = mutableListOf<Pair<AvStreamLane, IsolatedAvStream>>()

    /** Starts from an empty kernel and lets a refused opener fail at once instead of after the production wait. */
    @Before
    fun setUp() {
        ScriptedKernelShadow.alive.clear()
        AvStreamReserveTiming.deadlineMs = 0
    }

    /** Ends the lanes a test left held on purpose, as only an app restart would. */
    @After
    fun tearDown() {
        AvStreamReserveTiming.deadlineMs = AvStreamProtocol.CALL_DEADLINE_MS
        for ((lane, stream) in streams) {
            admissions().release(lane, stream)
            (field(stream, "callbacks") as HandlerThread).quitSafely()
            (field(stream, "rpc") as ExecutorService).shutdown()
            (field(stream, "retirement") as ExecutorService).shutdown()
        }
        file.delete()
    }

    /** The lane opens again for one new worker, but only once Android's record and the kernel both say so. */
    @Test
    fun aVisibleStartTimeoutRecordFreesTheLaneForANewWorker() {
        for (lane in AvStreamLane.entries) {
            val first = start(lane)
            first.connection.onBindingDied(COMPONENT)
            assertHeld(lane, first)
            assertEquals("The dead binding is unbound once", 1, context.unbound.count { it === first.connection })

            ScriptedKernelShadow.alive += WORKER_PID
            fileExitRecord(context, first.instance, WORKER_PID)
            assertHeld(lane, first)

            ScriptedKernelShadow.alive -= WORKER_PID
            assertTrue("$lane stays blocked after its worker is gone", released(first.stream))

            val second = start(lane)
            assertNotEquals(first.instance, second.instance)
            assertTrue("Android would refuse ${second.instance}", second.instance.matches(Regex("[A-Za-z0-9_.]+")))
        }
    }

    /** Android may not tell the binding about a worker that attached at the last moment, so the record is enough. */
    @Test
    fun aRecordedKillAlsoEndsABindingThatAndroidNeverReportedDead() {
        val first = start(AvStreamLane.Analysis)
        first.attempt.cancel(true)
        assertHeld(AvStreamLane.Analysis, first)
        assertTrue("A worker that may still connect stays bound", context.unbound.isEmpty())

        fileExitRecord(context, first.instance, WORKER_PID)
        assertTrue(released(first.stream))
        assertEquals(listOf(first.connection), context.unbound)
    }

    /** No exit record other than this worker's own start timeout says that this worker can no longer start. */
    @Test
    fun recordsOfOtherWorkersOrOtherExitsKeepTheLaneHeld() {
        val earlier = start(AvStreamLane.Analysis)
        earlier.connection.onBindingDied(COMPONENT)
        fileExitRecord(context, earlier.instance, WORKER_PID)
        assertTrue(released(earlier.stream))

        val otherLane = start(AvStreamLane.Playback)
        fileExitRecord(context, otherLane.instance, WORKER_PID + 1)

        val held = start(AvStreamLane.Analysis)
        held.connection.onBindingDied(COMPONENT)
        val generation = held.instance.substringAfterLast('_')
        fileExitRecord(context, "av_analysis_$generation", WORKER_PID + 2) // The name an earlier app process could use.
        fileExitRecord(context, "x${held.instance}", WORKER_PID + 3)
        fileExitRecord(context, held.instance, WORKER_PID + 4, description = "error during init")
        fileExitRecord(context, held.instance, WORKER_PID + 5, description = null)
        fileExitRecord(context, held.instance, WORKER_PID + 6, reason = ApplicationExitInfo.REASON_OTHER)
        assertHeld(AvStreamLane.Analysis, held)
    }

    /** Android may refuse to answer, which is no evidence and must not end the thread that keeps checking. */
    @Test
    fun anUnreadableRecordKeepsTheLaneHeldUntilItCanBeRead() {
        val first = start(AvStreamLane.Playback)
        first.connection.onBindingDied(COMPONENT)
        fileExitRecord(context, first.instance, WORKER_PID)
        context.failLookup = true
        assertHeld(AvStreamLane.Playback, first)

        context.failLookup = false
        assertTrue(released(first.stream))
    }

    /** A service that Android started twice under one name has two processes, and both have to be gone. */
    @Test
    fun everyRecordedProcessOfTheWorkerMustBeGone() {
        val first = start(AvStreamLane.Analysis)
        first.connection.onBindingDied(COMPONENT)
        ScriptedKernelShadow.alive += WORKER_PID
        fileExitRecord(context, first.instance, WORKER_PID, description = "error during init")
        fileExitRecord(context, first.instance, WORKER_PID + 1)
        assertHeld(AvStreamLane.Analysis, first)
        ScriptedKernelShadow.alive -= WORKER_PID
        assertTrue(released(first.stream))
    }

    /** The late worker is alive, so nothing may start beside it, and its own exit frees the lane as before. */
    @Test
    fun aWorkerThatConnectsLateIsNeverJoinedByASecondOne() {
        val first = start(AvStreamLane.Analysis)
        first.attempt.cancel(true)
        assertHeld(AvStreamLane.Analysis, first)

        ScriptedKernelShadow.alive += WORKER_PID
        val worker = LateWorker(Process.myUid() + 1, WORKER_PID)
        first.connection.onServiceConnected(COMPONENT, worker)
        assertTrue("The late worker is asked to exit", worker.retired.await(5, TimeUnit.SECONDS))
        assertHeld(AvStreamLane.Analysis, first)

        ScriptedKernelShadow.alive -= WORKER_PID
        assertTrue(released(first.stream))
    }

    /** Switching accounts closes the stream, yet its unconfirmed process still counts for the next account. */
    @Test
    fun anAccountResetDoesNotFreeTheLane() {
        val first = start(AvStreamLane.Analysis)
        IsolatedAvStream.retireActive()
        first.attempt.cancel(true)
        first.connection.onBindingDied(COMPONENT)
        assertHeld(AvStreamLane.Analysis, first)
        IsolatedAvStream.retireActive()
        assertHeld(AvStreamLane.Analysis, first)

        fileExitRecord(context, first.instance, WORKER_PID)
        assertTrue(released(first.stream))
    }

    /** While Android may still hold the binding it could start the service again, whatever happened to this process. */
    @Test
    fun aFailedUnbindKeepsTheLaneHeldDespiteTheRecord() {
        context.failUnbind = true
        val first = start(AvStreamLane.Analysis)
        first.connection.onBindingDied(COMPONENT)
        fileExitRecord(context, first.instance, WORKER_PID)
        assertHeld(AvStreamLane.Analysis, first)
    }

    /** One opened worker: its stream, the pending open and what Android was asked to bind. */
    private class Started(
        val stream: IsolatedAvStream,
        val attempt: FutureTask<IsolatedAvStream>,
        val instance: String,
        val connection: ServiceConnection,
    )

    /** Opens [lane] as production does and returns once the open waits for a worker that never answers. */
    private fun start(lane: AvStreamLane): Started {
        val attempt = open(lane)
        val (instance, connection) =
            checkNotNull(context.bindings.poll(5, TimeUnit.SECONDS)) { "$lane started no worker" }
        val stream = checkNotNull(admissions().current(lane, admissions().epoch()))
        streams += lane to stream
        return Started(stream, attempt, instance, connection)
    }

    /** Starts one open off the main thread. */
    private fun open(lane: AvStreamLane): FutureTask<IsolatedAvStream> =
        FutureTask { IsolatedAvStream.openFile(context, file, false, true, 1, lane) }.also { Thread(it).start() }

    /** Requires [started] to keep [lane] through a minute of checks and to turn a new opener away unbound. */
    private fun assertHeld(
        lane: AvStreamLane,
        started: Started,
    ) {
        assertFalse("$lane was freed without proof", released(started.stream))
        val refused = open(lane)
        val failure = runCatching { refused.get(5, TimeUnit.SECONDS) }.exceptionOrNull()
        assertTrue("$failure", (failure as? ExecutionException)?.cause is MediaAdmissionFailure)
        assertNull("No second worker may start beside the first", context.bindings.poll())
    }

    /** Runs the stream's own release checks for up to a minute of device time and says if one freed the lane. */
    private fun released(stream: IsolatedAvStream): Boolean {
        val callbacks = field(stream, "callbacks") as HandlerThread
        val released = field(stream, "released") as CountDownLatch
        repeat(CHECKED_SECONDS) {
            if (released.count == 0L) return true
            // The thread quits as soon as a check frees the lane, which can overtake the rest of this step.
            runCatching { shadowOf(callbacks.looper).idleFor(Duration.ofSeconds(1)) }
        }
        return released.await(100, TimeUnit.MILLISECONDS)
    }

    /** The process-wide lane ledger that the streams under test share with production. */
    @Suppress("UNCHECKED_CAST")
    private fun admissions() = field(null, "admissions") as AvStreamAdmissions<IsolatedAvStream>

    /** Reads a private field of [owner], or of the companion object when there is none. */
    private fun field(
        owner: IsolatedAvStream?,
        name: String,
    ): Any? =
        IsolatedAvStream::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(owner)

    /** A worker that connects after its stream was closed and answers only the identity request. */
    private class LateWorker(
        private val uid: Int,
        private val pid: Int,
    ) : Binder() {
        val retired = CountDownLatch(1)

        /** Identifies this worker from its own UID and PID, and notes the request to exit. */
        override fun onTransact(
            code: Int,
            data: Parcel,
            reply: Parcel?,
            flags: Int,
        ): Boolean {
            if (code == AvStreamProtocol.RETIRE) retired.countDown()
            if (code != AvStreamProtocol.IDENTIFY) return true
            data.enforceInterface(AvStreamProtocol.DESCRIPTOR)
            val (token, _) = AvStreamProtocol.readTuple(data)
            identify(checkNotNull(data.readStrongBinder()), token)
            return true
        }

        /** Sends the identity callback as the isolated process would. */
        private fun identify(
            callback: IBinder,
            token: String,
        ) {
            val identity =
                ShadowBinder.CallingIdentity
                    .newBuilder()
                    .setUid(uid)
                    .setPid(pid)
                    .setUserHandle(Process.myUserHandle())
                    .build()
            val previous = ShadowBinder.setCallingIdentityForCurrentThread(identity)
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(AvStreamProtocol.READY_DESCRIPTOR)
                data.writeString(token)
                for (value in listOf(1, 0, 0)) data.writeInt(value) // Isolated, no network, no app runtime.
                check(callback.transact(AvStreamProtocol.IDENTITY, data, reply, 0))
            } finally {
                ShadowBinder.setCallingIdentityForCurrentThread(previous)
                reply.recycle()
                data.recycle()
            }
        }
    }

    private companion object {
        const val WORKER_PID = 40_001
        const val CHECKED_SECONDS = 60
        val COMPONENT = ComponentName("dev.ipf.whitenoise", "MediaAvPlaybackService")
    }
}
