package dev.ipf.whitenoise.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.res.Configuration
import android.os.Parcel
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationPreviewChannelNamesTest {
    /** Checks the full category table in English and German, including labels shared by both languages. */
    @Test
    fun baseNamesUseTheCurrentLocaleForEveryCategory() {
        val expected =
            mapOf(
                NotificationChannelSpec.DIRECT_MESSAGES to R.string.notification_channel_direct_messages,
                NotificationChannelSpec.GROUP_MESSAGES to R.string.notification_channel_group_messages,
                NotificationChannelSpec.MENTIONS to R.string.notification_channel_mentions,
                NotificationChannelSpec.REACTIONS to R.string.notification_channel_reactions,
                NotificationChannelSpec.AGENT_REPLIES to R.string.notification_channel_agent_replies,
                NotificationChannelSpec.AGENT_COMPLETIONS to R.string.notification_channel_agent_completions,
                NotificationChannelSpec.INVITES to R.string.notification_channel_invites,
                NotificationChannelSpec.GROUP_MEMBERSHIP to R.string.notification_channel_group_membership,
                NotificationChannelSpec.APP_UPDATES to R.string.notification_channel_app_updates,
                NotificationChannelSpec.SIGN_IN_REVIEW to R.string.sign_in_alert_badge_review,
                NotificationChannelSpec.ACCOUNT_SECURITY to R.string.notification_channel_account_security,
                NotificationChannelSpec.USER_EVENT_SUMMARY to R.string.notification_channel_summary,
            )
        assertEquals(NotificationChannelSpec.entries.toSet(), expected.keys)
        val app = RuntimeEnvironment.getApplication()
        for (locale in listOf(Locale.ENGLISH, Locale.GERMAN)) {
            val context = app.createConfigurationContext(Configuration().apply { setLocale(locale) })
            if (locale == Locale.GERMAN) {
                assertEquals("Erwähnungen", NotificationChannels.baseName(context, NotificationChannelSpec.MENTIONS))
            }
            expected.forEach { (spec, resource) ->
                assertEquals(resource, NotificationChannels.baseNameRes(spec))
                assertEquals(context.getString(resource), NotificationChannels.baseName(context, spec))
            }
        }
    }

    /** Reopening a chat must publish the localized name without resetting the existing channel's alerts. */
    @Config(shadows = [DetachedChannelReads::class])
    @Test
    fun reopeningCustomMentionsInGermanRefreshesTheSameAndroidChannel() =
        runBlocking {
            val app = RuntimeEnvironment.getApplication()
            val manager = app.getSystemService(NotificationManager::class.java)
            val english = app.createConfigurationContext(Configuration().apply { setLocale(Locale.ENGLISH) })
            val german = app.createConfigurationContext(Configuration().apply { setLocale(Locale.GERMAN) })
            NotificationChannels.ensureChannels(english)
            val id = prepareMentions(english)
            val original = manager.getNotificationChannel(id)
            val name = original.name.toString()
            val importance = original.importance
            val sound = original.sound
            assertEquals("Garden · Mentions (custom)", name)

            assertEquals(id, prepareMentions(german))
            val refreshed = manager.getNotificationChannel(id)
            assertNotSame(original, refreshed)
            assertEquals("Garden · Erwähnungen (benutzerdefiniert)", refreshed.name.toString())
            assertEquals(importance, refreshed.importance)
            assertEquals(sound, refreshed.sound)
        }

    /** Prepares the same custom Mentions channel using the supplied locale. */
    private suspend fun prepareMentions(context: Context): String =
        checkNotNull(
            AndroidConversationNotificationSettingsPlatform.ensureChannel(
                context = context,
                parent = NotificationChannelSpec.MENTIONS,
                shortcutId = "conversation-language-change",
                conversationTitle = "Garden",
                vibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
                accountRef = null,
                groupIdHex = "ab".repeat(32),
            ),
        )

    /** Upgraded installs can scrub and locate a legacy child without creating the retired parent on fresh installs. */
    @Test
    fun retiredAgentChannelsRemainRedactableAndRecognizable() {
        val context: Context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        NotificationChannels.ensureChannels(context)
        assertNull(manager.getNotificationChannel(LEGACY_AGENT_ACTIVITY_CHANNEL_ID))

        val shortcut = checkNotNull(conversationShortcutId("account", "chat"))
        val id = ConversationNotificationChannels.conversationChannelId(LEGACY_AGENT_ACTIVITY_CHANNEL_ID, shortcut)
        manager.createNotificationChannel(NotificationChannel(id, "Private group", NotificationManager.IMPORTANCE_LOW))

        assertTrue(redactNotificationChannelNames(context))
        val legacyChild = manager.getNotificationChannel(id)
        assertEquals(context.getString(R.string.notifications), legacyChild.name)
        assertEquals(context.getString(R.string.notification_hidden_content), legacyChild.description)
        assertEquals(shortcut, conversationChannelShortcutId(legacyChild))
    }

    @Test
    fun offScrubsExistingAndNewChildNamesWithoutChangingTheirAlertSettings() =
        runBlocking {
            val context: Context = RuntimeEnvironment.getApplication()
            val manager = context.getSystemService(NotificationManager::class.java)
            NotificationChannels.ensureChannels(context)
            NotificationPreviewPreferences.setEnabled(context, true, scrub = { true })
            val shortcut = conversationShortcutId("account", "chat")!!
            val id =
                ConversationNotificationChannels.ensureConversationChannel(
                    context,
                    NotificationChannelSpec.GROUP_MESSAGES.id,
                    shortcut,
                    "Private group",
                )!!
            val original = manager.getNotificationChannel(id)
            assertTrue(original.name.toString().contains("Private group"))
            val sound = original.sound
            val vibration = original.vibrationPattern
            val importance = original.importance
            val scrub = suspend { redactNotificationChannelNames(context) }
            assertTrue(NotificationPreviewPreferences.setEnabled(context, false, scrub = scrub))
            val hidden = manager.getNotificationChannel(id)
            assertEquals(NotificationChannels.baseName(context, NotificationChannelSpec.GROUP_MESSAGES), hidden.name)
            assertEquals(context.getString(R.string.notification_hidden_content), hidden.description)
            assertEquals(sound, hidden.sound)
            assertTrue(vibration.contentEquals(hidden.vibrationPattern))
            assertEquals(importance, hidden.importance)
            val nextId =
                ConversationNotificationChannels.ensureConversationChannel(
                    context,
                    NotificationChannelSpec.MENTIONS.id,
                    shortcut,
                    "Another private title",
                )!!
            val next = manager.getNotificationChannel(nextId)
            assertEquals(NotificationChannels.baseName(context, NotificationChannelSpec.MENTIONS), next.name)
            assertEquals(context.getString(R.string.notification_hidden_content), next.description)
        }
}

/** Returns a detached channel so changing its name only takes effect when the app publishes the update. */
@Implements(NotificationManager::class)
class DetachedChannelReads : ShadowNotificationManager() {
    /** Copies the stored channel across the same parcel boundary used by the platform. */
    @Implementation
    override fun getNotificationChannel(channelId: String): NotificationChannel? {
        val stored = super.getNotificationChannel(channelId) ?: return null
        val parcel = Parcel.obtain()
        return try {
            stored.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            NotificationChannel.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }
}
