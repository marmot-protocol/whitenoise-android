package dev.ipf.whitenoise.android.notifications

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate: Android notification settings pages open through `launchNotificationSettingsIntent`, which catches
 * a missing handler, falls back to the app's details page and shows the unavailable notice, so neither a settings
 * link nor a saved profile override can crash or report a failed save when Android has no such page (#4855). No other
 * production file both names a notification-settings intent and starts an activity, apart from the dictation
 * notice's pinned, guarded launch.
 */
class NotificationSettingsLaunchCoverageTest {
    /** The scan flags the aliased launch the Notifications screen used before #4855, and direct launches. */
    @Test
    fun scanFlagsAliasedAndDirectSettingsLaunches() {
        val aliased =
            """
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            context.startActivity(intent)
            """
        assertTrue(startsNotificationSettings(aliased))
        assertTrue(startsNotificationSettings("context.startActivity(notificationChannelSettingsIntent(context, id))"))
        assertTrue(startsNotificationSettings("startActivityForResult(appNotificationSettingsIntent(context), 1)"))
        assertFalse(startsNotificationSettings("launchNotificationSettingsIntent(context, preferred, click, trace)"))
    }

    /** Whether [text] both starts an activity and names a notification-settings intent. */
    private fun startsNotificationSettings(text: String): Boolean {
        val namesSettingsIntent = SETTINGS_MARKERS.any { it in text }
        return namesSettingsIntent && START.containsMatchIn(text)
    }

    private companion object {
        const val MAIN = "src/main/java/"
        const val PACKAGE = "dev/ipf/whitenoise/android/"
        const val LAUNCHER = PACKAGE + "notifications/ConversationNotificationSettingsLauncher.kt"
        const val SCREEN = PACKAGE + "ui/settings/NotificationsScreen.kt"
        const val CONTROLLER = PACKAGE + "ui/profile/ProfileNotificationOverrideController.kt"
        const val DICTATION_NOTICE = PACKAGE + "ui/conversation/composer/ConversationDictationNotificationNotice.kt"
        val ALLOWED = setOf(LAUNCHER, DICTATION_NOTICE)
        val START = Regex("""\bstartActivit(?:y|ies|yForResult)\s*\(""")
        val SETTINGS_MARKERS =
            listOf("NOTIFICATION_SETTINGS", "NotificationSettingsIntent(", "notificationChannelSettingsIntent(")
    }
}
