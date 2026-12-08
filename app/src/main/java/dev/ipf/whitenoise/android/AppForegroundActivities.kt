package dev.ipf.whitenoise.android

import android.app.Activity
import android.app.Application
import android.os.Bundle

/**
 * Tracks started app presentation activities on Main. A child can cover the main activity without
 * taking the app out of the foreground. Repeated callbacks and unrelated activities have no effect.
 */
internal class AppForegroundActivities(
    private val tracks: (Activity) -> Boolean,
    private val onChanged: (Activity, Boolean) -> Unit,
) : Application.ActivityLifecycleCallbacks {
    private val started = mutableSetOf<Activity>()

    /** Read from WorkManager threads when a transfer decides whether to attempt promotion. */
    @Volatile
    var hasStartedActivity = false
        private set

    /** Publishes after onStart has prepared the activity's state and inbound route. */
    override fun onActivityPostStarted(activity: Activity) {
        if (tracks(activity) && started.add(activity) && started.size == 1) {
            hasStartedActivity = true
            onChanged(activity, true)
        }
    }

    /** Ends foreground only after the final tracked activity has stopped. */
    override fun onActivityPostStopped(activity: Activity) {
        activityLeft(activity)
    }

    /** Removes a stopped activity idempotently if Android tears it down. */
    override fun onActivityDestroyed(activity: Activity) {
        activityLeft(activity)
    }

    /** Publishes the last background edge when task removal arrives before Android stops its activities. */
    fun clearRemovedTask() {
        val lastStarted = started.lastOrNull() ?: return
        started.clear()
        hasStartedActivity = false
        onChanged(lastStarted, false)
    }

    /** Publishes the last-activity edge once, after the current activity leaves. */
    private fun activityLeft(activity: Activity) {
        if (started.remove(activity) && started.isEmpty()) {
            hasStartedActivity = false
            onChanged(activity, false)
        }
    }

    /** Creation alone does not make the activity visible. */
    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) = Unit

    /** The post-start callback owns the visibility edge. */
    override fun onActivityStarted(activity: Activity) = Unit

    /** A started activity can remain visible without being resumed in multi-window. */
    override fun onActivityResumed(activity: Activity) = Unit

    /** Pausing does not remove a still-visible activity from the count. */
    override fun onActivityPaused(activity: Activity) = Unit

    /** A saved state does not establish whether the activity is visible. */
    override fun onActivitySaveInstanceState(
        activity: Activity,
        outState: Bundle,
    ) = Unit

    /** The post-stop callback owns the visibility edge. */
    override fun onActivityStopped(activity: Activity) = Unit
}
