package dev.ipf.whitenoise.android

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** Which activities that show the chat list are opening or visible: created or started, and not stopped since. */
private class ExpectedHosts(
    private val onChanged: (Boolean) -> Unit,
) {
    private val activities = mutableSetOf<Activity>()

    /** Read from native event threads. */
    @Volatile
    var any = false
        private set

    /** Applies [change] to the activities, and publishes each edge of [any] once. */
    fun update(change: MutableSet<Activity>.() -> Unit) {
        activities.change()
        val expected = activities.isNotEmpty()
        if (expected == any) return
        any = expected
        onChanged(expected)
    }
}

/**
 * Tracks started app presentation activities on Main. A child can cover the main activity without
 * taking the app out of the foreground. Repeated callbacks and unrelated activities have no effect.
 */
internal class AppForegroundActivities(
    private val tracks: (Activity) -> Boolean,
    private val hostsConversation: (Activity) -> Boolean,
    private val onConversationHostChanged: (Boolean) -> Unit,
    private val onChanged: (Activity, Boolean) -> Unit,
    onConversationHostExpected: (Boolean) -> Unit = {},
) : Application.ActivityLifecycleCallbacks {
    private val started = mutableSetOf<Activity>()
    private val expectedHosts = ExpectedHosts(onConversationHostExpected)

    /** Whether an activity that shows the chat list is opening or visible. Read from native event threads. */
    val expectsConversationHost: Boolean get() = expectedHosts.any

    /** Read from WorkManager threads when a transfer decides whether to attempt promotion. */
    @Volatile
    var hasStartedActivity = false
        private set

    /** Publishes after onStart has prepared the activity's state and inbound route. */
    override fun onActivityPostStarted(activity: Activity) {
        if (!tracks(activity) || !started.add(activity)) return
        if (hostsConversation(activity)) expectedHosts.update { add(activity) }
        if (hostsConversation(activity) && started.count(hostsConversation) == 1) {
            onConversationHostChanged(true)
        }
        if (started.size == 1) {
            hasStartedActivity = true
            onChanged(activity, true)
        }
    }

    /** Updates conversation visibility and ends app foreground after the final tracked activity stops. */
    override fun onActivityPostStopped(activity: Activity) {
        activityLeft(activity)
    }

    /** Removes a stopped activity idempotently if Android tears it down. */
    override fun onActivityDestroyed(activity: Activity) {
        activityLeft(activity)
    }

    /** Publishes the last background edge when task removal arrives before Android stops its activities. */
    fun clearRemovedTask() {
        expectedHosts.update { clear() }
        val lastStarted = started.lastOrNull() ?: return
        val hadConversationHost = started.any(hostsConversation)
        started.clear()
        hasStartedActivity = false
        if (hadConversationHost) onConversationHostChanged(false)
        onChanged(lastStarted, false)
    }

    /** Publishes each visibility edge once as its last matching activity leaves. */
    private fun activityLeft(activity: Activity) {
        expectedHosts.update { remove(activity) }
        if (!started.remove(activity)) return
        if (hostsConversation(activity) && started.none(hostsConversation)) {
            onConversationHostChanged(false)
        }
        if (started.isEmpty()) {
            hasStartedActivity = false
            onChanged(activity, false)
        }
    }

    /** Creation alone does not make the activity visible, but its chat list will be drawn. */
    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) {
        if (hostsConversation(activity)) expectedHosts.update { add(activity) }
    }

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
