package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.NotificationManager
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Taking White Noise's notifications away while the app is open stops a running Keep connected, and the choice
 * stays for them to return (#6381). Below Android 13 the app's switch in system settings is the only refusal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class KeepConnectedNotificationsRefusalTest : NotificationDeliveryModeTestBase() {
    /** Losing the notification permission stops Keep connected once, starts nothing and keeps the person's choice. */
    @Test
    fun permissionLossStopsKeepConnectedAndKeepsTheChoice() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                fixture.appState.setAppInForeground(true)
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) {
                        while (platform.stops.get() == 0) yield()
                    }
                }
                assertFalse(fixture.appState.localNotificationPermissionGranted)
                assertEquals("permission loss stops the kept connection once", 1, platform.stops.get())
                assertTrue("the choice stays for notifications to return", fixture.appState.backgroundConnectionEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(platform.starts.isEmpty())
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Below Android 13, switching the app's notifications off stops Keep connected until they are back on. */
    @Test
    @Config(sdk = [31])
    fun theAppsNotificationSwitchStopsKeepConnectedBelowAndroid13UntilItIsBackOn() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                switchNotifications(on = false)
                fixture.appState.setAppInForeground(true)
                fixture.awaitLastConnectionEvent(platform, CONNECTION_STOP, "switching notifications off stops it")
                assertTrue("the choice stays for notifications to return", fixture.appState.backgroundConnectionEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))

                val whileOff = platform.connectionEvents.size
                fixture.appState.setAppInForeground(false)
                fixture.appState.setAppInForeground(true)
                fixture.runWithMainLooperPumping { delay(SETTLE_MS) }
                val reopened = platform.connectionEvents.drop(whileOff)
                assertFalse("opening the app while off starts nothing: $reopened", CONNECTION_START in reopened)

                switchNotifications(on = true)
                fixture.appState.setAppInForeground(false)
                fixture.appState.setAppInForeground(true)
                fixture.awaitLastConnectionEvent(platform, CONNECTION_START, "switching them back on resumes it")
                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Below Android 13, Local cannot be chosen while the app's notifications are switched off. */
    @Test
    @Config(sdk = [31])
    fun localIsRefusedWhileTheAppsNotificationsAreOffBelowAndroid13() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                switchNotifications(on = false)
                fixture.appState.setAppInForeground(true)
                // The stop shows the app has read the switch. The choice below must hold without it too.
                fixture.runWithMainLooperPumping {
                    withTimeoutOrNull(2_000L) { while (platform.stops.get() == 0) yield() }
                }
                val startsBefore = platform.starts.size
                val chosen =
                    fixture.runWithMainLooperPumping {
                        withTimeoutOrNull(2_000L) {
                            fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local)
                        }
                    }
                assertEquals("Local must be refused while the app's notifications are off", false, chosen)
                assertEquals("a refused Local starts nothing", startsBefore, platform.starts.size)
                assertTrue("the earlier choice stays", BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Turns the app's notifications back on, since the shadow keeps the switch in a static field across tests. */
    @After
    fun restoreTheNotificationSwitch() = switchNotifications(on = true)

    /** Switches the app's notifications on or off in system settings, which below Android 13 is the only control. */
    private fun switchNotifications(on: Boolean) {
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(on)
    }

    /** Waits until [platform]'s latest start or stop is [expected], failing with [why] after two seconds. */
    private suspend fun NotificationBootstrapTestFixture.awaitLastConnectionEvent(
        platform: RecordingNativePushFallbackPlatform,
        expected: String,
        why: String,
    ) {
        val reached =
            runWithMainLooperPumping {
                withTimeoutOrNull(2_000L) {
                    while (platform.connectionEvents.lastOrNull() != expected) yield()
                    delay(SETTLE_MS)
                    platform.connectionEvents.lastOrNull() == expected
                }
            }
        assertEquals("$why: ${platform.connectionEvents}", true, reached)
    }

    private companion object {
        /** Time for overtaken reads and reconciliations to finish before the last event is trusted. */
        const val SETTLE_MS = 500L
    }
}
