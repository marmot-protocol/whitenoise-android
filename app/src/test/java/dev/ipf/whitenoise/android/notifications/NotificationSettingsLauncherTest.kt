package dev.ipf.whitenoise.android.notifications

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * `launchNotificationSettingsIntent` catches a missing handler, falls back to the app's details page and shows the
 * unavailable notice, so neither a settings link nor a saved profile override can crash or report a failed save when
 * Android has no such page (#4855). `NotificationSettingsLaunchCoverageTest` keeps every page behind this launcher.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationSettingsLauncherTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** A device without any notification settings page still opens the app's details page, without a notice. */
    @Test
    fun missingNotificationSettingsPagesFallBackToTheAppDetailsPage() {
        val launching =
            RejectingContext(
                context,
                rejected =
                    setOf(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, Settings.ACTION_APP_NOTIFICATION_SETTINGS),
            )

        val launch = launch(launching, channelSettingsIntent())

        assertTrue(launch.opened)
        assertTrue(launch.usedFallback)
        assertEquals(
            listOf(
                Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
                Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            ),
            launching.attempted,
        )
        assertEquals("package:${context.packageName}", launching.started.single().dataString)
        assertNull(ShadowToast.getLatestToast())
    }

    /** The app-level page is not retried as its own fallback; a missing handler goes straight to details. */
    @Test
    fun appLevelPageIsNotRetriedBeforeTheDetailsFallback() {
        val launching = RejectingContext(context, rejected = setOf(Settings.ACTION_APP_NOTIFICATION_SETTINGS))

        val launch = launch(launching, appNotificationSettingsIntent(context))

        assertTrue(launch.opened)
        assertEquals(
            listOf(Settings.ACTION_APP_NOTIFICATION_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS),
            launching.attempted,
        )
    }

    /** When Android has no settings page at all, the launch reports failure and shows the unavailable notice. */
    @Test
    fun noSettingsPageAtAllShowsTheUnavailableNoticeInsteadOfCrashing() {
        val launching =
            RejectingContext(
                context,
                rejected =
                    setOf(
                        Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
                        Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    ),
            )

        val launch = launch(launching, channelSettingsIntent())

        assertFalse(launch.opened)
        assertFalse(launch.usedFallback)
        assertTrue(launching.started.isEmpty())
        assertEquals(
            context.getString(R.string.toast_notification_settings_unavailable),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    private fun launch(
        launching: Context,
        preferred: Intent,
    ): ConversationNotificationSettingsLaunchAttempt {
        val trace = ConversationNotificationSettingsTrace(elapsedRealtime = { 0L }, logger = {})
        return launchNotificationSettingsIntent(launching, preferred, trace.clickReceived(1L), trace)
    }

    private fun channelSettingsIntent(): Intent {
        val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        return intent.putExtra(Settings.EXTRA_CHANNEL_ID, "channel")
    }

    /** Simulates a device whose Settings app lacks handlers for [rejected] actions. */
    private class RejectingContext(
        base: Context,
        private val rejected: Set<String>,
    ) : ContextWrapper(base) {
        val attempted = mutableListOf<String?>()
        val started = mutableListOf<Intent>()

        override fun startActivity(intent: Intent) {
            attempted += intent.action
            if (intent.action in rejected) throw ActivityNotFoundException(intent.action)
            started += Intent(intent)
        }
    }
}
