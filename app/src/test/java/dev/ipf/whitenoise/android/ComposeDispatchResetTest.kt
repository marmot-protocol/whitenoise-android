package dev.ipf.whitenoise.android

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf

/** Each round ends with a state change still queued. The round that runs second must still get its own changes. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ComposeDispatchResetTest(
    @Suppress("UNUSED_PARAMETER") round: Int,
) {
    /** Checks delivery first, then leaves a change queued for the next round. */
    @Test
    fun aStateChangeArrivesAfterAnEarlierTestLeftOneQueued() {
        // Showing any content starts Compose's process-wide delivery of state changes.
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { it.get().setContent {} }
        val mainLooper = shadowOf(Looper.getMainLooper())
        mainLooper.idle()

        val state = mutableIntStateOf(0)
        Snapshot.notifyObjectsInitialized()
        var arrived = false
        val observer = Snapshot.registerApplyObserver { changed, _ -> if (state in changed) arrived = true }
        try {
            state.intValue = 1
            mainLooper.idle()
            assertTrue("The state change never reached its observers", arrived)
        } finally {
            observer.dispose()
        }

        state.intValue = 2
    }

    companion object {
        /** Two rounds of the same test, run one after the other in one process. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "round {0}")
        fun rounds(): List<Array<Any>> = listOf(arrayOf(1), arrayOf(2))
    }
}
