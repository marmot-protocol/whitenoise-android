package dev.ipf.whitenoise.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import dev.ipf.whitenoise.android.widget.ConversationWidgetTapActivity
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decides when a process start checks for a push wake that an earlier process left unfinished. The check opens the
 * Keystore-backed push store, so a launch into [MainActivity] leaves it until that screen has drawn, while a start
 * with no screen (a push, a worker, a receiver) checks at once because nothing later would. The check runs once per
 * process whichever caller reaches it first.
 *
 * Nothing is decided while the Application starts, and nothing is decided by waiting. Android delivers the launch,
 * service or broadcast that started the process only after `Application.onCreate` returns, so what it then creates
 * or asks for is the only evidence of which kind of start this is:
 * - [MainActivity] holds the check until its first frame, or until it leaves without drawing.
 * - A service, a manifest receiver, or a request to a provider that another app can reach checks at once, unless
 *   the check is held. One that arrives ahead of a launch has already checked, because nothing tells the process
 *   that a screen will follow.
 * - Any other screen checks when it leaves, unless the check is held. The widget tap screen is the exception: it
 *   only hands over to the main screen, so its leaving says nothing.
 */
internal class PushWakeRecoveryStart(
    private val check: () -> Unit,
) : Application.ActivityLifecycleCallbacks {
    private val recovered = AtomicBoolean(false)

    // Main thread only: Android creates components and reports activity lifecycle there, and provider requests are
    // queued for it.
    private var heldForMainScreen = false

    /** Starts watching what Android creates and asks for in this process. */
    fun attach(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
        attached = this
    }

    /** Runs the check unless this process already has. The main screen calls this once its first frame is out. */
    fun recover() {
        if (recovered.compareAndSet(false, true)) check()
    }

    /** Checks for a start that has no first frame to wait for, unless a launch into the main screen holds the check. */
    fun checkUnlessHeld() {
        if (!heldForMainScreen) recover()
    }

    /** Only the main screen reports the first frame that releases the check, so only it may hold. */
    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) {
        if (activity is MainActivity) heldForMainScreen = true
    }

    /** A screen that is stopped has left, whether or not it drew. */
    override fun onActivityStopped(activity: Activity) = screenLeft(activity)

    /** A screen that finishes while it is being created is never stopped, so its teardown is how it leaves. */
    override fun onActivityDestroyed(activity: Activity) = screenLeft(activity)

    /** Releases the check for a screen that left, according to what that screen proved about the start. */
    private fun screenLeft(activity: Activity) {
        when {
            // A configuration change replaces the screen with one that still has to draw.
            activity.isChangingConfigurations -> Unit
            // A main screen that leaves before its first frame still owes the check.
            activity is MainActivity -> recover()
            // The widget tap screen finishes as it hands over, which can be before the main screen exists.
            activity is ConversationWidgetTapActivity -> Unit
            else -> checkUnlessHeld()
        }
    }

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

    companion object {
        // Null in a process whose Application attached none, such as an isolated media worker.
        @Volatile
        private var attached: PushWakeRecoveryStart? = null

        /** Android is creating a service or receiver in this process, reported by [WhiteNoiseComponentFactory]. */
        fun serviceOrReceiverCreated() {
            attached?.checkUnlessHeld()
        }

        /**
         * Another app is asking one of this app's providers, which can start the process and create nothing in
         * it. Providers answer on binder threads, and from before `Application.onCreate` has finished, so the
         * report is queued for the main thread, where it finds the start attached by then.
         */
        fun providerAsked() {
            Handler(Looper.getMainLooper()).post { attached?.checkUnlessHeld() }
        }
    }
}
