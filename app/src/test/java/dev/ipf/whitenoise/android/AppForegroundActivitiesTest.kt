package dev.ipf.whitenoise.android

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the visibility edges published to app lock and account catch-up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppForegroundActivitiesTest {
    /** The camera can replace the main activity on screen without making the process leave its foreground. */
    @Test
    fun cameraHandoffAndReturnKeepOneForegroundSession() {
        val main = Activity()
        val camera = Activity()
        val transitions = mutableListOf<Boolean>()
        val tracker =
            AppForegroundActivities(
                tracks = { it === main || it === camera },
                hostsConversation = { it === main },
                onConversationHostChanged = {},
                onChanged = { _, foreground -> transitions += foreground },
            )

        tracker.onActivityPostStarted(main)
        tracker.onActivityPostStarted(camera)
        tracker.onActivityPostStopped(main)
        assertTrue(tracker.hasStartedActivity)
        assertEquals(listOf(true), transitions)

        tracker.onActivityPostStarted(main)
        tracker.onActivityPostStopped(camera)
        tracker.onActivityPostStopped(main)
        assertFalse(tracker.hasStartedActivity)
        assertEquals(listOf(true, false), transitions)
    }

    /** A chat list is about to draw from its activity's creation until the last such activity stops or is destroyed. */
    @Test
    fun conversationHostIsExpectedUntilTheLastOneStops() {
        val main = Activity()
        val recreated = Activity()
        val camera = Activity()
        val expected = mutableListOf<Boolean>()
        val tracker =
            AppForegroundActivities(
                tracks = { true },
                hostsConversation = { it !== camera },
                onConversationHostChanged = {},
                onChanged = { _, _ -> },
                onConversationHostExpected = { expected += it },
            )

        tracker.onActivityCreated(camera, null)
        tracker.onActivityPostStarted(camera)
        assertFalse(tracker.expectsConversationHost)
        tracker.onActivityCreated(main, null)
        assertTrue(tracker.expectsConversationHost)
        tracker.onActivityPostStarted(main)
        tracker.onActivityPostStopped(main)
        assertFalse("a stopped screen draws nothing", tracker.expectsConversationHost)
        tracker.onActivityPostStarted(main)
        tracker.onActivityCreated(recreated, null)
        tracker.onActivityPostStopped(main)
        tracker.onActivityDestroyed(main)
        assertTrue(tracker.expectsConversationHost)
        tracker.onActivityDestroyed(recreated)
        assertFalse(tracker.expectsConversationHost)
        assertEquals(listOf(true, false, true, false), expected)
    }

    /** Trampoline activities and duplicate teardown callbacks do not manufacture a visibility edge. */
    @Test
    fun untrackedAndDuplicateCallbacksDoNotChangeTheLastVisibleActivity() {
        val main = Activity()
        val trampoline = Activity()
        val transitions = mutableListOf<Boolean>()
        val hostTransitions = mutableListOf<Boolean>()
        val tracker =
            AppForegroundActivities(
                tracks = { it === main },
                hostsConversation = { it === main },
                onConversationHostChanged = { hostTransitions += it },
                onChanged = { _, foreground -> transitions += foreground },
            )

        tracker.onActivityPostStarted(trampoline)
        tracker.onActivityPostStarted(main)
        tracker.onActivityPostStarted(main)
        tracker.onActivityPostStopped(trampoline)
        tracker.onActivityPostStopped(main)
        tracker.onActivityDestroyed(main)
        assertEquals(listOf(true, false), transitions)
        assertEquals(listOf(true, false), hostTransitions)
    }

    /** Task removal publishes background once even if Android delivers the old Activity stop late. */
    @Test
    fun taskRemovalAllowsTheNextTaskToEnterForeground() {
        val oldMain = Activity()
        val newMain = Activity()
        val transitions = mutableListOf<Boolean>()
        val tracker =
            AppForegroundActivities(
                tracks = { it === oldMain || it === newMain },
                hostsConversation = { it === oldMain || it === newMain },
                onConversationHostChanged = {},
                onChanged = { _, foreground -> transitions += foreground },
            )

        tracker.onActivityPostStarted(oldMain)
        tracker.clearRemovedTask()
        assertFalse(tracker.hasStartedActivity)
        assertFalse(tracker.expectsConversationHost)
        assertEquals(listOf(true, false), transitions)
        tracker.onActivityPostStarted(newMain)
        tracker.onActivityPostStopped(oldMain)
        assertTrue(tracker.hasStartedActivity)
        tracker.onActivityPostStopped(newMain)
        assertEquals(listOf(true, false, true, false), transitions)
    }
}
