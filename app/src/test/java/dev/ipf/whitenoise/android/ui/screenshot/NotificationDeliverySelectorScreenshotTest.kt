package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.PushStorageRecovery
import dev.ipf.whitenoise.android.state.NotificationDeliveryMode
import dev.ipf.whitenoise.android.ui.settings.NotificationDeliverySelector
import dev.ipf.whitenoise.android.ui.settings.PushStorageRecoveryControl
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class NotificationDeliverySelectorScreenshotTest : ShotsComposeV2Test() {
    /** Records the two-choice mode selector with push delivery selected. */
    @Test fun availablePushLight() {
        render(NotificationDeliveryMode.Fcm, NativePushCapability.Available)
        capture("notification_delivery_push_light.png")
    }

    /** Offers only the local choice when push capability is unavailable, in dark large RTL. */
    @Test fun unavailablePushOffersOnlyLocal() {
        render(
            selectedMode = NotificationDeliveryMode.Local,
            capability = NativePushCapability.GooglePlayServicesUnavailable,
            darkTheme = true,
            rtl = true,
            fontScale = 1.4f,
        )
        val app = RuntimeEnvironment.getApplication()
        composeRule.onNodeWithText(app.getString(R.string.notification_delivery_push)).assertDoesNotExist()
        capture("notification_delivery_local_unavailable_dark_large_rtl.png")
    }

    /** Says on the chosen local row that the connection is down, in light. */
    @Test fun localConnectionDownLight() {
        render(NotificationDeliveryMode.Local, NativePushCapability.Available, localStalled = true)
        capture("notification_delivery_local_stalled_light.png")
    }

    /** Keeps the connection-down text readable in dark large RTL. */
    @Test fun localConnectionDownDarkLargeRtl() {
        render(
            selectedMode = NotificationDeliveryMode.Local,
            capability = NativePushCapability.Available,
            darkTheme = true,
            rtl = true,
            fontScale = 1.4f,
            localStalled = true,
        )
        capture("notification_delivery_local_stalled_dark_large_rtl.png")
    }

    /** Keeps transient storage failure readable without exposing sensitive saved values. */
    @Test fun retainedPushStorageUnavailableLight() {
        renderRecovery(PushStorageRecovery.StorageUnavailable)
        capture("notification_push_storage_unavailable_light.png")
    }

    /** Keeps retry disabled while an original legacy source is being checked again. */
    @Test fun retainedPushLegacyRetryBusy() {
        renderRecovery(PushStorageRecovery.LegacyImportPending, busy = true)
        capture("notification_push_import_pending_busy.png")
    }

    /** Renders the real settings action without running storage or native calls from composition. */
    private fun renderRecovery(
        state: PushStorageRecovery,
        busy: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = false) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    PushStorageRecoveryControl(state, busy, onRetry = {})
                }
            }
        }
    }

    /** Shows the selector in one state and theme. */
    private fun render(
        selectedMode: NotificationDeliveryMode,
        capability: NativePushCapability,
        darkTheme: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        localStalled: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme, fontScale = fontScale, layoutDirection = layoutDirection(rtl)) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    NotificationDeliverySelector(
                        selectedMode = selectedMode,
                        capability = capability,
                        enabled = true,
                        onSelect = {},
                        localStalled = localStalled,
                    )
                }
            }
        }
    }

    private fun layoutDirection(rtl: Boolean) = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr

    private fun capture(fileName: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$fileName")
    }

    private companion object {
        const val TAG = "notification-delivery-selector"
    }
}
