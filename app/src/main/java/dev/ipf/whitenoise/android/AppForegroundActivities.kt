package dev.ipf.whitenoise.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import dev.ipf.whitenoise.android.widget.ConversationWidgetTapActivity

/** Activities opening the chat list directly or by handing off to its host. */
private class ExpectedHosts(
    private val onChanged: (Boolean) -> Unit,
    private val expectsFirstList: (Activity) -> Boolean,
) {
    private val activities = mutableSetOf<Activity>()

    /** Read from native event threads. */
    @Volatile
    var any = false
        private set

    /** Tracks [activity] when its launch needs the first chat list. */
    fun activityOpening(activity: Activity) {
        if (expectsFirstList(activity)) update { add(activity) }
    }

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
    private val expectedHosts =
        ExpectedHosts(onConversationHostExpected) { activity ->
            // A widget tap needs the first list before it can launch the conversation host.
            hostsConversation(activity) || activity is ConversationWidgetTapActivity
        }

    /** Whether the chat list is due to open or visible. Read from native event threads. */
    val expectsConversationHost: Boolean get() = expectedHosts.any

    /** Read from WorkManager threads when a transfer decides whether to attempt promotion. */
    @Volatile
    var hasStartedActivity = false
        private set

    /** Publishes after onStart has prepared the activity's state and inbound route. */
    override fun onActivityPostStarted(activity: Activity) {
        expectedHosts.activityOpening(activity)
        if (!tracks(activity) || !started.add(activity)) return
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

    /** Creation starts preparing the first list before the host becomes visible. */
    override fun onActivityCreated(
        activity: Activity,
        savedInstanceState: Bundle?,
    ) {
        expectedHosts.activityOpening(activity)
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
