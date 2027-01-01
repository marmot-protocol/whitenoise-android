package dev.ipf.whitenoise.android.ui.screenshot

import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import dev.ipf.whitenoise.android.notifications.NotificationBatteryPolicy
import dev.ipf.whitenoise.android.notifications.PushStorageRecovery
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import org.robolectric.Shadows.shadowOf

private const val DELIVERY_STATUS_TIMEOUT_MILLIS = 5_000L

/**
 * Waits until the Delivery screen shows its final status. The battery row and the push storage card both start with a
 * placeholder and change after a background read, so a capture without this wait depends on which finishes first.
 */
internal fun ComposeTestRule.awaitDeliveryStatus(appState: WhiteNoiseAppState) {
    waitUntil(DELIVERY_STATUS_TIMEOUT_MILLIS) {
        // The reads publish on the main looper, which waitUntil does not idle by itself.
        shadowOf(Looper.getMainLooper()).idle()
        appState.pushStorageRecovery == PushStorageRecovery.Ready &&
            appState.notificationBatteryPolicy == NotificationBatteryPolicy.Optimized
    }
    waitForIdle()
}
