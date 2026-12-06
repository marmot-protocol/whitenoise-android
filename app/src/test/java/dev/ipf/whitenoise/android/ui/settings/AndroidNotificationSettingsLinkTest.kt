package dev.ipf.whitenoise.android.ui.settings

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.Settings
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** The Notifications screen's Android settings link survives a device with no handler for Android's page (#4855). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1200dp-mdpi")
class AndroidNotificationSettingsLinkTest {
    @get:Rule val composeRule = createComposeRule()

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    /** Restores Robolectric's default of starting any activity. */
    @After
    fun startAnyActivity() {
        shadowOf(app).checkActivities(false)
    }

    /** Without an app notification page, the link opens the app's details page instead of crashing. */
    @Test
    fun missingAppNotificationPageFallsBackToAppDetails() {
        val details =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", app.packageName, null))
        val handler =
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        packageName = "com.android.settings"
                        name = "AppDetails"
                    }
            }
        shadowOf(app.packageManager).addResolveInfoForIntent(details, handler)

        openAndroidNotificationSettings()

        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(app).nextStartedActivity?.action)
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    /** With no settings page at all, the link reports that settings are unavailable instead of crashing. */
    @Test
    fun noSettingsPageShowsTheUnavailableNotice() {
        openAndroidNotificationSettings()

        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(
            app.getString(R.string.toast_notification_settings_unavailable),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    /** Taps Android notification settings on the real screen while only resolvable activities can start. */
    private fun openAndroidNotificationSettings() {
        val state =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "missing-account",
            )
        composeRule.setContent { WhiteNoiseTheme { NotificationsScreen(appState = state, onBack = {}) } }
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag(LINK))
        shadowOf(app).checkActivities(true)
        composeRule.onNodeWithTag(LINK).performClick()
        composeRule.waitForIdle()
    }

    private companion object {
        const val LINK = "notifications.android-settings"
    }
}
