package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.appModuleFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Invariant: a message card is always Android's conversation template. Android treats a card as a conversation, with
 * its picture, its sender rows and its place among conversations, only in that template, and a card in an app layout
 * loses all of them. Quick reactions that need a picture, such as a custom emoji, are therefore chips Android draws
 * on the template, never a layout of the app's own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationConversationTemplateCoverageTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    /** Starts from an empty shade with permission to post. */
    @Before
    fun setUp() {
        manager.cancelAll()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Leaves no card behind for the next test. */
    @After
    fun tearDown() {
        manager.cancelAll()
    }

    /** A group card and a direct card keep the conversation template when a custom emoji is a quick reaction. */
    @Test
    fun cardsWithCustomEmojiReactionsKeepTheConversationTemplate() {
        val presenter =
            LocalNotificationPresenter(
                context,
                groupReconciliation = {},
                quickReactionChoices = { listOf(":marmot:", "👍") },
                // Chip artwork decodes for real; the shipped 250 ms budget can lapse on a loaded runner.
                emojiArtworkTimeoutMs = 5_000L,
            ).also(LocalNotificationPresenter::ensureChannels)

        listOf(false, true).forEach { direct ->
            manager.cancelAll()
            runBlocking { presenter.show(update(direct), previewTextOverride = "Hello", shortNpub = { "npub1test" }) }
            val card = manager.activeNotifications.single().notification

            assertEquals(
                "direct=$direct",
                Notification.MessagingStyle::class.java.name,
                card.extras.getString(Notification.EXTRA_TEMPLATE),
            )
            assertNull("direct=$direct collapsed layout", card.contentView)
            assertNull("direct=$direct expanded layout", card.bigContentView)
            assertNull("direct=$direct heads-up layout", card.headsUpContentView)
            assertTrue("direct=$direct draws its reactions as chips", card.actions.any { it.isContextual })
        }
    }

    /** Only the received-reaction card builds a layout of its own, so no message card can be given one. */
    @Test
    fun onlyTheReceivedReactionCardBuildsItsOwnLayout() {
        val sources = appModuleFile("src/main/java/dev/ipf/whitenoise/android/notifications").walkTopDown()
        val ownLayout =
            sources.filter { source ->
                val text = source.takeIf { it.extension == "kt" }?.readText().orEmpty()
                "DecoratedCustomViewStyle" in text || "RemoteViews(" in text
            }

        assertEquals(listOf("NotificationReactionPresentation.kt"), ownLayout.map { it.name }.toList())
    }

    /** A new message from Alice, in a group or in a direct chat. */
    private fun update(direct: Boolean) =
        NotificationUpdateFfi(
            notificationKey = "key-$direct",
            conversationKey = "conversation-$direct",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = "account-a",
            accountIdHex = "account-a",
            groupIdHex = "group-$direct",
            groupName = "General".takeUnless { direct },
            isDm = direct,
            isMention = false,
            messageIdHex = "message-$direct",
            sender = NotificationUserFfi(accountIdHex = "a".repeat(64), displayName = "Alice", pictureUrl = null),
            receiver = NotificationUserFfi(accountIdHex = "self", displayName = "Me", pictureUrl = null),
            previewText = "Hello",
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = 1234,
            isFromSelf = false,
            sticker = null,
        )
}
