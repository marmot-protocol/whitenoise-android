package dev.ipf.whitenoise.android.notifications

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationBatteryPolicyTest {
    /** Android background restriction takes precedence over optimization exemption state. */
    @Test
    fun restrictedPolicyWins() {
        assertEquals(NotificationBatteryPolicy.Restricted, notificationBatteryPolicy(true, true))
        assertEquals(NotificationBatteryPolicy.Restricted, notificationBatteryPolicy(true, false))
    }

    /** Exemption and ordinary optimization are distinct when background restriction is absent. */
    @Test
    fun availablePolicyStatesRemainDistinct() {
        assertEquals(NotificationBatteryPolicy.Unrestricted, notificationBatteryPolicy(false, true))
        assertEquals(NotificationBatteryPolicy.Optimized, notificationBatteryPolicy(false, false))
        assertEquals(NotificationBatteryPolicy.Unknown, notificationBatteryPolicy(false, null))
    }

    /** A rejected dedicated battery surface falls back to app details, and neither asks for an exemption. */
    @Test
    fun rejectedBatterySurfaceFallsBackToAppDetails() {
        val context = RecordingSettingsContext(mutableListOf(SecurityException(), null))

        assertTrue(openNotificationBatterySettings(context))
        assertEquals(
            listOf("android.settings.APP_BATTERY_SETTINGS", Settings.ACTION_APPLICATION_DETAILS_SETTINGS),
            context.started.map(Intent::getAction),
        )
    }

    /** A device that rejects both settings intents reports failure without throwing. */
    @Test
    fun rejectedBatteryAndAppDetailsSurfacesReportFailure() {
        val context =
            RecordingSettingsContext(
                mutableListOf(
                    ActivityNotFoundException(),
                    SecurityException(),
                ),
            )

        assertFalse(openNotificationBatterySettings(context))
        assertEquals(2, context.started.size)
    }

    /** Controllable context for settings-resolution failures without platform UI. */
    private class RecordingSettingsContext(
        private val failures: MutableList<Throwable?>,
    ) : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        val started = mutableListOf<Intent>()

        /** Records every attempted surface and throws the configured platform failure. */
        override fun startActivity(intent: Intent) {
            started += intent
            failures.removeFirstOrNull()?.let { throw it }
        }
    }
}
