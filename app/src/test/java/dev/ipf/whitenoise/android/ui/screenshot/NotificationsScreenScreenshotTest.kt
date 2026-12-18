package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.notifications.NotificationPreviewMode
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.ui.settings.NotificationPreviewControl
import dev.ipf.whitenoise.android.ui.settings.NotificationPreviewControlState
import dev.ipf.whitenoise.android.ui.settings.NotificationsScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** The Notifications screen without an account: delivery and background rows disabled, categories listed. */
@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class NotificationsScreenScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val pushTokenKey = PushTokenKeyRule()

    @get:Rule val composeRule = createComposeRule()

    private var previews = NotificationPreviewMode.FULL
    private val app = ApplicationProvider.getApplicationContext<Context>()

    @Test fun notificationsLight() = capture("notifications_light")

    /** RTL at 200 %: wrapping subtitles and mirrored switches. */
    @Test fun notificationsRtlLargeFont() = capture("notifications_rtl_large_font", ShotsLook.LargeRtl)

    /** Opted-out previews are shown as the selected choice without an account. */
    @Test fun notificationsPreviewsHidden() {
        previews = NotificationPreviewMode.NONE
        capture(null)
        composeRule.onNodeWithTag("notification-preview.${previews.storedValue}").assertIsSelected()
    }

    /** The stored name-only preference is shown as the selected choice. */
    @Test fun notificationsPreviewsNameOnly() {
        previews = NotificationPreviewMode.NAME_ONLY
        capture(null)
        composeRule.onNodeWithTag("notification-preview.${previews.storedValue}").assertIsSelected()
    }

    /** A failed save exposes one retry row next to the same privacy choice. */
    @Test fun notificationPreviewsRetry() {
        composeRule.setThemedContent {
            SettingsScaffold(title = "Notifications", onBack = {}) {
                SettingsList {
                    item {
                        NotificationPreviewControl(
                            state = NotificationPreviewControlState(mode = NotificationPreviewMode.NONE, failed = true),
                            onChange = {},
                            onRetry = {},
                        )
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/notification_previews_retry.png")
    }

    private fun capture(
        name: String?,
        look: ShotsLook = ShotsLook.Light,
    ) {
        check(runBlocking { NotificationPreviewPreferences.setMode(app, previews, scrub = { true }) })
        val appState = ShotsSettingsFixtures.settingsAppState(context = app)
        composeRule.setScaledContent(look) { NotificationsScreen(appState = appState, onBack = {}) }
        if (name != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
