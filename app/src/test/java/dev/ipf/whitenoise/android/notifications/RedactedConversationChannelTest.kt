package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** A card without message content follows the Android settings its chat already has, and never adds a channel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RedactedConversationChannelTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val presenter =
        LocalNotificationPresenter(context, groupReconciliation = {}, postPacer = unpacedPostPacer())
    private val childId =
        ConversationNotificationChannels.conversationChannelId(
            NotificationChannelSpec.GROUP_MESSAGES.id,
            checkNotNull(conversationShortcutId("account-a", "group-a")),
        )

    /** Each case starts with the app's own channels and permission to post. */
    @Before
    fun setUp() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        NotificationGroupReconciler.shared(context).close()
        presenter.ensureChannels()
    }

    /** A chat whose Android channel the user turned off stays off when its message cannot be shown. */
    @Test
    fun aChatTurnedOffInAndroidGetsItsOwnChannel() {
        addChatChannel(NotificationManager.IMPORTANCE_NONE)

        assertEquals(childId, postedChannel())
    }

    /** A chat with its own sound or importance keeps it. */
    @Test
    fun aChatWithItsOwnChannelKeepsIt() {
        addChatChannel(NotificationManager.IMPORTANCE_LOW)

        assertEquals(childId, postedChannel())
    }

    /** A chat without a channel uses the shared one, because a new channel would name the chat in Android settings. */
    @Test
    fun aChatWithoutAChannelUsesTheSharedOne() {
        assertEquals(NotificationChannelSpec.GROUP_MESSAGES.id, postedChannel())
    }

    /** Lowering the shared channel also lowers a chat the user never changed. */
    @Test
    fun aLoweredSharedChannelWinsOverAnUntouchedChat() {
        addChatChannel(NotificationManager.IMPORTANCE_HIGH)
        val shared = manager.getNotificationChannel(NotificationChannelSpec.GROUP_MESSAGES.id)
        manager.deleteNotificationChannel(shared.id)
        manager.createNotificationChannel(
            NotificationChannel(shared.id, shared.name, NotificationManager.IMPORTANCE_LOW),
        )

        assertEquals(NotificationChannelSpec.GROUP_MESSAGES.id, postedChannel())
    }

    /** Adds the chat's own channel as Android settings would leave it. */
    private fun addChatChannel(importance: Int) {
        manager.createNotificationChannel(NotificationChannel(childId, CHANNEL_NAME, importance))
    }

    /** Posts a redacted card, checks that no channel was added or renamed, and returns the card's channel. */
    private fun postedChannel(): String {
        val before = manager.notificationChannels.associate { it.id to it.name.toString() }
        runBlocking { presenter.show(update(), redactContent = true, shortNpub = { "sender" }) }
        assertEquals(before, manager.notificationChannels.associate { it.id to it.name.toString() })
        val card = manager.activeNotifications.first { it.tag != null }
        return card.notification.channelId
    }

    private fun update() =
        NotificationUpdateFfi(
            notificationKey = "key",
            conversationKey = "conversation",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = "account-a",
            accountIdHex = "account-a",
            groupIdHex = "group-a",
            groupName = "Private group",
            isDm = false,
            isMention = false,
            messageIdHex = "msg-a",
            sender = NotificationUserFfi("sender", "Private sender", null),
            receiver = NotificationUserFfi("self", "Private self", null),
            previewText = "Private text",
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = 1000L,
            isFromSelf = false,
            sticker = null,
        )

    private companion object {
        const val CHANNEL_NAME = "Chosen by the user"
    }
}
