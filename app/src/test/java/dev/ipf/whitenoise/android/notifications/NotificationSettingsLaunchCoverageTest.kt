package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertEquals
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
    /** The shared launcher starts activities only through its catching helper. */
    @Test
    fun sharedLauncherCatchesEveryStart() {
        val launcher = appModuleSource(MAIN + LAUNCHER)
        assertEquals(1, START.findAll(launcher).count())
        assertTrue(launcher.contains("runCatching { startActivity(intent) }.isSuccess"))
    }

    /** The Notifications screen's links and a saved profile override open their pages through the shared launcher. */
    @Test
    fun appAndProfileSettingsLinksUseTheSharedLauncher() {
        val screen = appModuleSource(MAIN + SCREEN).functionBody("openAppNotificationSettings")
        assertTrue(screen.contains("launchNotificationSettingsIntent("))
        val controller = appModuleSource(MAIN + CONTROLLER)
        assertTrue(controller.functionBody("openSavedChannelSettings").contains("launchNotificationSettingsIntent("))
        assertTrue(controller.functionBody("change").contains("openSavedChannelSettings("))
    }

    /** No other production file starts an activity alongside a notification-settings intent. */
    @Test
    fun noOtherProductionFileStartsANotificationSettingsPage() {
        val root = appModuleFile(MAIN)
        val sources =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { file ->
                    val path = file.toRelativeString(root).replace('\\', '/')
                    path to file.readText()
                }
        assertTrue("the scan reached the guarded callers", SCREEN in sources && CONTROLLER in sources)
        val violations = sources.filter { (path, text) -> path !in ALLOWED && startsNotificationSettings(text) }.keys
        assertEquals(emptySet<String>(), violations)
    }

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

    /** The dictation notice's one launch stays inside its runCatching guard. */
    @Test
    fun dictationNoticeLaunchStaysGuarded() {
        val notice = appModuleSource(MAIN + DICTATION_NOTICE)
        assertEquals(1, START.findAll(notice).count())
        val guard = notice.indexOf("runCatching {")
        assertTrue("the dictation notice keeps its guard", guard >= 0)
        val guarded = notice.kotlinBlockFrom(notice.indexOf('{', guard), "dictation notice settings guard")
        assertTrue(guarded.contains("startActivity("))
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
