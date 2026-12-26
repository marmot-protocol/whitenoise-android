package dev.ipf.whitenoise.android.state

import android.Manifest
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Taking White Noise's notification permission away while the app is open stops a running Keep connected (#6381). */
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
}
