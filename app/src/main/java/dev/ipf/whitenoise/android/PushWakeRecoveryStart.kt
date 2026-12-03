package dev.ipf.whitenoise.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decides when a process start checks for a push wake that an earlier process left unfinished. The check opens the
 * Keystore-backed push store, so a launch into [MainActivity] leaves it until that screen has drawn, while a start
 * with no screen (a push, a worker, a receiver) checks at once because nothing later would. The check runs once per
 * process whichever caller reaches it first.
 */
internal class PushWakeRecoveryStart(
    private val check: () -> Unit,
) : Application.ActivityLifecycleCallbacks {
    private val recovered = AtomicBoolean(false)

    // Main thread only: lifecycle callbacks and the posted check both run there.
    private var claimedByMainScreen = false

    /**
     * Watches for the main screen and queues the no-screen check. Android queues a launch on the main thread while the
     * Application is still starting, so the posted check runs behind that launch and finds the claim. A launch that
     * arrives later only loses the deferral, never the check.
     */
    fun attach(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
        Handler(Looper.getMainLooper()).post { if (!claimedByMainScreen) recover() }
    }

    /** Runs the check unless this process already has. The main screen calls this once its first frame is out. */
    fun recover() {
        if (recovered.compareAndSet(false, true)) check()
    }

    /** Only the main screen reports a first frame, so only it may hold the check back. */
    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) {
        if (activity is MainActivity) claimedByMainScreen = true
    }

    /** A main screen that leaves before its first frame still owes the check. */
    override fun onActivityStopped(activity: Activity) = recover()

    /** Not a signal for the check. */
    override fun onActivityStarted(activity: Activity) = Unit

    /** Not a signal for the check. */
    override fun onActivityResumed(activity: Activity) = Unit

    /** Not a signal for the check. */
    override fun onActivityPaused(activity: Activity) = Unit

    /** Not a signal for the check. */
    override fun onActivitySaveInstanceState(
        activity: Activity,
        outState: Bundle,
    ) = Unit

    /** Not a signal for the check. */
    override fun onActivityDestroyed(activity: Activity) = Unit
}
