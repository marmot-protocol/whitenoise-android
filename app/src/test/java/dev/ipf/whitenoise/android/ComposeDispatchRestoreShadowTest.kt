package dev.ipf.whitenoise.android

import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPausedLooper
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext

/** Round 1 leaves a thread that dispatches to Compose during Robolectric's reset. Round 2 must open an activity. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ComposeDispatchRestoreShadowTest(
    private val round: Int,
) {
    /** The activity gets its layout, and in round 2 the leftover task runs too. */
    @Test
    fun anActivityOpensAfterADispatchDuringTheReset() {
        ActivityScenario.launch(ComponentActivity::class.java).use { opened -> opened.onActivity { it.setContent {} } }
        shadowOf(Looper.getMainLooper()).idle()

        if (round == 1) dispatchDuringTheNextSetup() else assertTrue("The leftover task was lost", leftoverTaskRan)
    }

    /**
     * Dispatches once Robolectric has cleared the choreographer for the next test and before it clears the loopers.
     *
     * Robolectric resets both at the end of this test and again before the next one. The queued message shows when
     * the first reset is over. Holding the set of loopers then stops the second one between its two steps.
     */
    private fun dispatchDuringTheNextSetup() {
        val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher
        val choreographer = dispatcher.choreographer
        val lastFrameTime = Choreographer::class.java.openField("mLastFrameTimeNanos")
        val loopers = checkNotNull(ShadowPausedLooper::class.java.openField("loopingLoopers").get(null))
        val queue = Looper.getMainLooper().queue
        Handler(Looper.getMainLooper()).post {}
        thread(isDaemon = true) {
            waitUntil { queue.isIdle }
            lastFrameTime.setLong(choreographer, 1)
            synchronized(loopers) {
                waitUntil { lastFrameTime.getLong(choreographer) == Long.MIN_VALUE }
                dispatcher.dispatch(EmptyCoroutineContext) { leftoverTaskRan = true }
            }
        }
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

        /** Two rounds of the same test, run one after the other in one process. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "round {0}")
        fun rounds(): List<Array<Any>> = listOf(arrayOf(1), arrayOf(2))
    }
}
