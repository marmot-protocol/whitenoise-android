package dev.ipf.whitenoise.android

import android.app.Instrumentation
import android.os.Looper
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.test.core.app.ActivityScenario
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowPausedLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Checks each repair in [ComposeDispatchRestoreShadow], which [Instrumentation.onCreate] only reaches through its
 * registration in `robolectric.properties`.
 *
 * Round 1 only uses Compose, because the repair skips processes that have not. Rounds 2 and 4 break Compose's
 * dispatcher themselves and call the repair. Round 2 also leaves a frame callback pending, and round 3 checks what
 * Robolectric's own reset and setup make of it.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ComposeDispatchRestoreShadowTest(
    private val round: Int,
) {
    /** Every round opens an activity first, which fails while the choreographer is blocked. */
    @Test
    fun composeKeepsWorkingAfterAReset() {
        openActivity()

        when (round) {
            1 -> Unit
            2 -> {
                aDispatchDuringAResetDoesNotBlockTheNextActivity()
                requestFrame {}
            }
            3 -> {
                var frameArrived = false
                requestFrame { frameArrived = true }
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Compose got no frame", frameArrived)
            }
            else -> aDroppedTaskRunsWithoutAFrame()
        }
    }

    /** Opens an activity with Compose content, closes it and runs what that left on the main thread. */
    private fun openActivity() {
        ActivityScenario.launch(ComponentActivity::class.java).use { opened -> opened.onActivity { it.setContent {} } }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Asks Compose's main dispatcher for its next frame, which calls [onFrame]. */
    private fun requestFrame(onFrame: () -> Unit) {
        CoroutineScope(AndroidUiDispatcher.Main).launch(start = CoroutineStart.UNDISPATCHED) {
            withFrameNanos { onFrame() }
        }
    }

    /** Blocks the choreographer as a leaked background thread does, repairs it and opens an activity. */
    private fun aDispatchDuringAResetDoesNotBlockTheNextActivity() {
        var taskRan = false
        val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher
        resetLoopersWhileDispatching(dispatcher) { taskRan = true }
        val frameScheduled = Choreographer::class.java.openField("mFrameScheduled")
        assertTrue("The dispatch missed the reset", frameScheduled.getBoolean(dispatcher.choreographer))

        Instrumentation().onCreate(null)
        openActivity()
        assertTrue("The leftover task was lost", taskRan)
    }

    /**
     * Resets as Robolectric does between tests. Another thread dispatches [task] once the choreographer is cleared
     * and before the loopers are.
     *
     * That thread holds the set of loopers from before the reset starts until it has dispatched. The reset waits for
     * the set between those two steps, so the order does not depend on how busy the machine is.
     */
    private fun resetLoopersWhileDispatching(
        dispatcher: AndroidUiDispatcher,
        task: Runnable,
    ) {
        val lastFrameTime = Choreographer::class.java.openField("mLastFrameTimeNanos")
        val loopers = checkNotNull(ShadowPausedLooper::class.java.openField("loopingLoopers").get(null))
        val resettingThread = Thread.currentThread()
        val holdsLoopers = CountDownLatch(1)
        lastFrameTime.setLong(dispatcher.choreographer, 1)
        val dispatching =
            thread(isDaemon = true) {
                synchronized(loopers) {
                    holdsLoopers.countDown()
                    val resetWaits =
                        waitUntil {
                            resettingThread.state == Thread.State.BLOCKED &&
                                lastFrameTime.getLong(dispatcher.choreographer) == Long.MIN_VALUE
                        }
                    if (resetWaits) dispatcher.dispatch(EmptyCoroutineContext, task)
                }
            }
        assertTrue("The dispatching thread never started", holdsLoopers.await(20, TimeUnit.SECONDS))
        ShadowPausedLooper.resetLoopers()
        dispatching.join()
    }

    /** Drops a dispatched task's callback as the reset does. With frames paused, only the reposted one can run it. */
    private fun aDroppedTaskRunsWithoutAFrame() {
        var taskRan = false
        ShadowChoreographer.setPaused(true)
        (AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher)
            .dispatch(EmptyCoroutineContext) { taskRan = true }
        ShadowPausedLooper.resetLoopers()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("The reset kept the callback", taskRan)

        Instrumentation().onCreate(null)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("The dropped task waited for a frame", taskRan)
    }

    /** Finds the private field [name] and opens it for access. */
    private fun Class<*>.openField(name: String) = getDeclaredField(name).apply { isAccessible = true }

    /** Spins until [condition] holds, at most 20 seconds so a changed reset cannot hang the suite. */
    private fun waitUntil(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.onSpinWait()
        }
        return true
    }

    companion object {
        /** Four rounds of the same test, run one after the other in one process. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "round {0}")
        fun rounds(): List<Array<Any>> = listOf(arrayOf(1), arrayOf(2), arrayOf(3), arrayOf(4))
    }
}
