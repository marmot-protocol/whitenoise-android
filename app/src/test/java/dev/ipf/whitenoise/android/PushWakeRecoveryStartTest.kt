package dev.ipf.whitenoise.android

import android.app.Activity
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** When a process start runs the interrupted push-wake check, which opens the Keystore-backed push store. */
@RunWith(RobolectricTestRunner::class)
class PushWakeRecoveryStartTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private var checks = 0
    private val start = PushWakeRecoveryStart { checks++ }

    /** Drops this test's lifecycle registration from the shared Application. */
    @After
    fun detach() = application.unregisterActivityLifecycleCallbacks(start)

    /** A push, worker or receiver start has no later signal, so it checks once the Application has started. */
    @Test
    fun aStartWithNoScreenChecksOnceTheApplicationHasStarted() {
        start.attach(application)
        assertEquals("the check must not run inside Application.onCreate", 0, checks)

        runQueuedMainWork()

        assertEquals(1, checks)
    }

    /** A launch into the main screen keeps the push store closed until that screen reports its first frame. */
    @Test
    fun aMainScreenLaunchWaitsForItsFirstFrame() {
        start.attach(application)
        start.onActivityCreated(MainActivity(), null)

        runQueuedMainWork()
        assertEquals(0, checks)

        start.recover()
        assertEquals(1, checks)
    }

    /** Screens that never report a first frame must not strand the check, so they do not hold it back. */
    @Test
    fun anotherScreenDoesNotHoldTheCheckBack() {
        start.attach(application)
        Robolectric.buildActivity(Activity::class.java).create()

        runQueuedMainWork()

        assertEquals(1, checks)
    }

    /** A main screen that is stopped before it draws still gets its interrupted wake looked at. */
    @Test
    fun aMainScreenThatStopsBeforeItsFirstFrameStillChecks() {
        val mainScreen = MainActivity()
        start.attach(application)
        start.onActivityCreated(mainScreen, null)
        runQueuedMainWork()

        start.onActivityStopped(mainScreen)

        assertEquals(1, checks)
    }

    /** Every later signal after the first check is a no-op for the rest of the process. */
    @Test
    fun theCheckRunsOncePerProcess() {
        val mainScreen = MainActivity()
        start.attach(application)
        start.onActivityCreated(mainScreen, null)
        runQueuedMainWork()

        start.recover()
        start.recover()
        start.onActivityStopped(mainScreen)

        assertEquals(1, checks)
    }

    /** Runs what the start posted behind the launch, as the main thread does once the Application is up. */
    private fun runQueuedMainWork() = shadowOf(Looper.getMainLooper()).idle()
}
