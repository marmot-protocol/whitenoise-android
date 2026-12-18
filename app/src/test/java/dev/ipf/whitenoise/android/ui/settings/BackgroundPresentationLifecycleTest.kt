package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnosticStatus
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.notifications.testProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackgroundPresentationLifecycleTest {
    @get:Rule val compose = createComposeRule()

    /** An open Diagnostics screen pauses sampling on STOP and reads current status immediately on START. */
    @Test
    fun diagnosticsStatusStopsSamplingAndRefreshesWhenStarted() {
        val screen = StartedScreen()
        var latest = PerformanceDiagnosticStatus(true, true, 45_000L, 0, 0)
        var displayed = PerformanceDiagnosticStatus.Unavailable
        var reads = 0
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides screen) {
                val status =
                    rememberDiagnosticsPerformanceStatus {
                        reads += 1
                        latest
                    }
                val currentStatus = status.value
                SideEffect { displayed = currentStatus }
            }
        }
        compose.mainClock.autoAdvance = false
        val firstReads = compose.runOnIdle { reads }
        compose.mainClock.advanceTimeBy(2_000L)
        val stoppedReads =
            compose.runOnIdle {
                assertTrue("active diagnostics samples while STARTED", reads > firstReads)
                assertEquals(latest, displayed)
                screen.lifecycle.currentState = Lifecycle.State.CREATED
                latest = latest.copy(remainingMillis = 12_000L)
                reads
            }
        compose.mainClock.advanceTimeBy(5_000L)
        compose.runOnIdle {
            assertEquals(stoppedReads, reads)
            screen.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertEquals(latest, displayed) }
    }

    /** The real profile composable releases its ticker on STOP and renders an expiry that passed while stopped. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun notificationProfileUnsubscribesWhenStoppedAndReconcilesOnStart() {
        val screen = StartedScreen()
        val scheduler = TestCoroutineScheduler()
        val displayScope = CoroutineScope(StandardTestDispatcher(scheduler))
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("profile-lifecycle", Context.MODE_PRIVATE)
        preferences.edit().putString("state.v1", "{\"profiles\":[]}").commit()
        val now = 1_800_000_000_000L
        var displayed: String? = null
        var reads = 0
        val store =
            NotificationProfilePreferences(
                context = context,
                preferences = preferences,
                clock = {
                    reads += 1
                    now + scheduler.currentTime
                },
                displayScope = displayScope,
            )
        try {
            assertTrue(store.save(testProfile("work")))
            assertTrue(store.turnOn("work", now + 120_000L))
            compose.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides screen) {
                    val currentProfile = rememberActiveNotificationProfile(store)?.profile?.id
                    SideEffect { displayed = currentProfile }
                }
            }
            compose.runOnIdle { scheduler.runCurrent() }
            compose.runOnIdle {
                assertEquals("work", displayed)
                screen.lifecycle.currentState = Lifecycle.State.CREATED
            }
            compose.runOnIdle {
                scheduler.runCurrent()
                val stoppedReads = reads
                scheduler.advanceTimeBy(180_000L)
                scheduler.runCurrent()
                assertEquals(stoppedReads, reads)
                assertEquals("work", displayed)
                screen.lifecycle.currentState = Lifecycle.State.RESUMED
            }
            compose.runOnIdle { scheduler.runCurrent() }
            compose.runOnIdle { assertNull(displayed) }
        } finally {
            displayScope.cancel()
        }
    }

    /** Lets the composition survive the same START and STOP events as a retained screen. */
    private class StartedScreen : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    }
}
