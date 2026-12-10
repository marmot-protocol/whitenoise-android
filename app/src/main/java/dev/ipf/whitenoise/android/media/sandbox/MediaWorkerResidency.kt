package dev.ipf.whitenoise.android.media.sandbox

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.Collections
import java.util.WeakHashMap

/**
 * Which isolated media processes stay resident while nothing needs them (#4906). Clean spares are warmed only
 * while the UI is shown, and a memory trim retires every worker that holds no request: still-image clean spares
 * and idle domain generations, and parked playback streams. Work in flight is never interrupted.
 *
 * The automatic A/V lane retires its worker after each operation and an animation worker lives only while a
 * visible owner plays it, so neither holds an idle process for a trim to release.
 */
internal object MediaWorkerResidency {
    /** Set by a UI-hidden trim and cleared when any screen starts. While set, pools warm no clean spare. */
    @Volatile var uiHidden: Boolean = false
        private set

    private val pools = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<MediaWorkerPool, Boolean>()))

    /** Starts following screen starts so the first screen shown after a trim can warm spares again. */
    fun attach(application: Application) {
        application.registerActivityLifecycleCallbacks(ScreenStarts)
    }

    fun register(pool: MediaWorkerPool) {
        pools += pool
    }

    fun unregister(pool: MediaWorkerPool) {
        pools -= pool
    }

    /** Retires every idle isolated media worker; [hidden] also stops spare warming until a screen starts again. */
    fun trim(hidden: Boolean) {
        if (hidden) uiHidden = true
        synchronized(pools) { pools.toList() }.forEach(MediaWorkerPool::retireIdle)
        IsolatedAvStream.retireParked()
    }

    /**
     * How long a claim waits on a starting worker before starting another: [shownMs] while the UI is shown, longer
     * while it is hidden, so a cold start slower than the shown grace does not start a second process for one request.
     */
    fun startingGraceMs(shownMs: Long): Long = if (uiHidden) HIDDEN_STARTING_GRACE_MS else shownMs

    /** Covers a measured Pixel 6a cold worker start (about 1.7 s) and leaves a decode's deadline time for another. */
    private const val HIDDEN_STARTING_GRACE_MS = 3_000L

    /** Test seam: the next fixture starts with the UI shown. */
    internal fun showUiForTest() {
        check(dev.ipf.whitenoise.android.BuildConfig.DEBUG)
        uiHidden = false
    }

    /** Clears [uiHidden] whenever any screen starts. */
    private object ScreenStarts : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            uiHidden = false
        }

        override fun onActivityCreated(
            activity: Activity,
            savedInstanceState: Bundle?,
        ) = Unit

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(
            activity: Activity,
            outState: Bundle,
        ) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
    }
}

/**
 * How long a connected clean spare no claim took stays: [MediaWorkerPool.SPARE_IDLE_MS] while the UI is shown. While
 * hidden, a spare whose start straddled the trim goes as soon as a claim waiting on it could have taken it.
 */
internal fun spareIdleMs(): Long {
    val hidden = MediaWorkerResidency.uiHidden
    return if (hidden) HIDDEN_SPARE_IDLE_MS else MediaWorkerPool.SPARE_IDLE_MS
}

/** A waiting claim takes a connected worker within milliseconds; this leaves it ample time. */
private const val HIDDEN_SPARE_IDLE_MS = 1_000L
