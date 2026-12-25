package dev.ipf.whitenoise.android

import android.os.Handler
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPausedLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Each round must open an activity and get the Compose work that the round before left behind.
 *
 * Round 1 leaves a thread that dispatches to Compose during Robolectric's reset. Round 2 leaves a pending frame
 * callback. It needs its own round: while one is pending, a dispatch does not touch the choreographer, so round 1
 * would no longer block it.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ComposeDispatchRestoreShadowTest(
    private val round: Int,
) {
    /** The activity gets its layout, round 2 also gets the leftover task, and round 3 gets a new frame. */
    @Test
    fun composeWorksAfterWhatTheRoundBeforeLeftBehind() {
        ActivityScenario.launch(ComponentActivity::class.java).use { opened -> opened.onActivity { it.setContent {} } }
        shadowOf(Looper.getMainLooper()).idle()

        when (round) {
            1 -> dispatchDuringTheNextSetup()
            2 -> {
                assertTrue("The leftover task was lost", leftoverTaskRan)
                requestFrame {}
            }
            else -> {
                var frameArrived = false
                requestFrame { frameArrived = true }
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Compose got no frame", frameArrived)
            }
        }
    }

    /** Asks Compose's main dispatcher for its next frame, which calls [onFrame]. */
    private fun requestFrame(onFrame: () -> Unit) {
        CoroutineScope(AndroidUiDispatcher.Main).launch(start = CoroutineStart.UNDISPATCHED) {
            withFrameNanos { onFrame() }
        }
    }

    /**
     * Dispatches once Robolectric has cleared the choreographer for the next test and before it clears the loopers.
     *
     * Robolectric resets both at the end of this test and again before the next one. The queued message shows when
     * the first reset is over. Holding the set of loopers then stops the second one between its two steps.
     * This test waits for the thread to start, so that a busy machine cannot start it after both resets.
     */
    private fun dispatchDuringTheNextSetup() {
        val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher
        val choreographer = dispatcher.choreographer
        val lastFrameTime = Choreographer::class.java.openField("mLastFrameTimeNanos")
        val loopers = checkNotNull(ShadowPausedLooper::class.java.openField("loopingLoopers").get(null))
        val queue = Looper.getMainLooper().queue
        Handler(Looper.getMainLooper()).post {}
        val started = CountDownLatch(1)
        thread(isDaemon = true) {
            started.countDown()
            waitUntil { queue.isIdle }
            lastFrameTime.setLong(choreographer, 1)
            synchronized(loopers) {
                waitUntil { lastFrameTime.getLong(choreographer) == Long.MIN_VALUE }
                dispatcher.dispatch(EmptyCoroutineContext) { leftoverTaskRan = true }
            }
        }
        assertTrue("The dispatching thread never started", started.await(20, TimeUnit.SECONDS))
    }

    /** Finds the private field [name] and opens it for access. */
    private fun Class<*>.openField(name: String) = getDeclaredField(name).apply { isAccessible = true }

    /** Spins until [condition] holds, at most 20 seconds so a changed reset cannot hang the suite. */
    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000
        while (!condition() && System.nanoTime() < deadline) Thread.onSpinWait()
    }

    companion object {
        /** Set by the task that round 1 leaves behind. */
        @Volatile
        private var leftoverTaskRan = false

        /** Three rounds of the same test, run one after the other in one process. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "round {0}")
        fun rounds(): List<Array<Any>> = listOf(arrayOf(1), arrayOf(2), arrayOf(3))
    }
}
