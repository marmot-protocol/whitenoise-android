package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationChannelBadgePolicyTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    @Test
    fun frameworkChannelsOnlyAllowBadgesForUnreadMessageAttention() {
        deleteOrdinaryChannels()

        NotificationChannels.ensureChannels(context)

        NotificationChannelSpec.entries.forEach { spec ->
            assertEquals(
                "${spec.name} launcher badge policy",
                spec.launcherBadgeByDefault,
                manager.getNotificationChannel(spec.id).canShowBadge(),
            )
        }
    }

    /** Lockscreen previews must use the redacted public version on every framework channel. */
    @Test
    fun frameworkChannelsStayPrivateOnTheLockscreen() {
        deleteOrdinaryChannels()

        NotificationChannels.ensureChannels(context)

        NotificationChannelSpec.entries.forEach { spec ->
            assertEquals(
                "${spec.name} lockscreen visibility",
                Notification.VISIBILITY_PRIVATE,
                manager.getNotificationChannel(spec.id).lockscreenVisibility,
            )
        }
    }

    @Test
    fun summaryKeepsTheGroupIconWithoutSoundVibrationBadgeOrConversationSettings() {
        deleteOrdinaryChannels()
        NotificationChannels.ensureChannels(context)
        val summary = manager.getNotificationChannel(NotificationChannelSpec.USER_EVENT_SUMMARY.id)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, summary.importance)
        assertEquals(null, summary.sound)
        assertFalse(summary.shouldVibrate())
        assertFalse(summary.canShowBadge())
        listOf(false, true).forEach { isDm ->
            assertFalse(
                ConversationNotificationChannels
                    .relevantParents(isDm)
                    .contains(NotificationChannelSpec.USER_EVENT_SUMMARY),
            )
        }
    }

    /** Agent completions starts at default importance with no sound, vibration or badge; the user picks a sound. */
    @Test
    fun agentCompletionsAllowSoundWithoutEnablingItByDefault() {
        deleteOrdinaryChannels()
        NotificationChannels.ensureChannels(context)
        val completion = manager.getNotificationChannel("agent_completions_v1")
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, completion.importance)
        assertEquals(null, completion.sound)
        assertFalse(completion.shouldVibrate())
        assertFalse(completion.canShowBadge())
    }

    @Test
    fun conversationChildrenInheritTheirParentBadgePolicy() {
        deleteOrdinaryChannels()
        NotificationChannels.ensureChannels(context)
        val shortcutId = "badge-policy-conversation"

        // Only the ordinary-message child is created eagerly, the other event
        // children are provisioned lazily — go through the single-parent entry
        // point so every child exercises the real clone-from-parent path.
        ConversationNotificationChannels.relevantParents(isDm = false).forEach { parent ->
            val childId =
                ConversationNotificationChannels.ensureConversationChannel(
                    context = context,
                    parentChannelId = parent.id,
                    conversationShortcutId = shortcutId,
                )
            assertNotNull("${parent.name} child channel id", childId)
            assertEquals(
                "${parent.name} child launcher badge policy",
                parent.launcherBadgeByDefault,
                manager.getNotificationChannel(childId).canShowBadge(),
            )
        }
    }

    @Test
    fun reEnsuringChannelsPreservesExistingBadgeAndAlertChoices() {
        deleteOrdinaryChannels()
        val customSound = Uri.parse("content://test/user-notification-sound")
        val audioAttributes =
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .build()
        val userCustomizedUpdates =
            NotificationChannel(
                NotificationChannelSpec.APP_UPDATES.id,
                "Existing updates",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(true)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 321L)
                setSound(customSound, audioAttributes)
            }
        val userCustomizedMessages =
            NotificationChannel(
                NotificationChannelSpec.DIRECT_MESSAGES.id,
                "Existing messages",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
            }
        manager.createNotificationChannel(userCustomizedUpdates)
        manager.createNotificationChannel(userCustomizedMessages)

        NotificationChannels.ensureChannels(context)

        val updates = manager.getNotificationChannel(NotificationChannelSpec.APP_UPDATES.id)
        assertTrue(updates.canShowBadge())
        assertTrue(updates.shouldVibrate())
        assertEquals(listOf(0L, 321L), updates.vibrationPattern!!.toList())
        assertEquals(customSound, updates.sound)
        val messages = manager.getNotificationChannel(NotificationChannelSpec.DIRECT_MESSAGES.id)
        assertFalse(messages.canShowBadge())
        assertFalse(messages.shouldVibrate())
    }

    /** Building the persistent notification recreates its badge-disabled channel when missing. */
    @Test
    fun persistentBackgroundConnectionChannelNeverAllowsLauncherBadges() {
        BackgroundConnectionNotification.build(context)
        manager.deleteNotificationChannel(BackgroundConnectionNotification.CHANNEL_ID)

        BackgroundConnectionNotification.build(context)

        val channel = manager.getNotificationChannel(BackgroundConnectionNotification.CHANNEL_ID)
        assertNotNull(channel)
        assertFalse(channel.canShowBadge())
    }

    private fun deleteOrdinaryChannels() {
        NotificationChannelSpec.entries.forEach { manager.deleteNotificationChannel(it.id) }
    }
}
