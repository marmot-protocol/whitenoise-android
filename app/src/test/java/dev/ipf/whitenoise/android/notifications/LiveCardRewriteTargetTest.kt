package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.EXTRA_GENERATION
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Characterizes how a silent or replacing post reads the live same-key card before it writes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LiveCardRewriteTargetTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val presenter = LocalNotificationPresenter(context, enrichmentLauncher = {}, groupReconciliation = {})

    /** Starts every case with notification permission, no cards and previews on. */
    @Before
    fun setup() =
        runBlocking {
            Shadows
                .shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            NotificationGroupReconciler.shared(context).close()
            manager.cancelAll()
            context
                .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            assertTrue(NotificationPreviewPreferences.setEnabled(context, true, scrub = { true }))
            presenter.ensureChannels()
        }

    /** A late replacement for a message the card no longer shows is dropped, leaving the newer message. */
    @Test
    fun replacementForAnOlderMessageLeavesTheNewerCard() =
        runBlocking {
            assertTrue(show(message("msg-a", "First")))
            assertTrue(show(message("msg-b", "Second")))

            assertFalse(show(message("msg-a", "Late rewrite"), silentUpdate = true, replaceCurrentMessage = true))

            assertEquals("Second", lastLine())
        }

    /** A silent rewrite of the message the card shows keeps the card's generation and replaces its text. */
    @Test
    fun sameMessageRewriteKeepsTheCardsGeneration() =
        runBlocking {
            assertTrue(show(message("msg-a", "First")))
            val generation = card().extras.getString(EXTRA_GENERATION)
            assertNotNull(generation)

            assertTrue(show(message("msg-a", "Enriched"), silentUpdate = true, replaceCurrentMessage = true))

            assertEquals(generation, card().extras.getString(EXTRA_GENERATION))
            assertEquals("Enriched", lastLine())
        }

    /** A silent rewrite of the message the card shows stays on the channel that card already uses. */
    @Test
    fun sameMessageRewriteKeepsTheCardsChannel() =
        runBlocking {
            assertTrue(show(message("msg-a", "First")))
            moveLiveCardTo(OTHER_CHANNEL)

            assertTrue(show(message("msg-a", "Enriched"), silentUpdate = true))

            assertEquals(OTHER_CHANNEL, card().channelId)
        }

    /** A silent rewrite of an invite stays on the channel its live invite card already uses. */
    @Test
    fun inviteRewriteKeepsTheInviteCardsChannel() =
        runBlocking {
            assertTrue(show(invite()))
            moveLiveCardTo(OTHER_CHANNEL)

            assertTrue(show(invite(), silentUpdate = true))

            assertEquals(OTHER_CHANNEL, card().channelId)
        }

    /** A new message is routed afresh, whatever channel the live card for an earlier message used. */
    @Test
    fun newMessageIgnoresTheLiveCardsChannel() =
        runBlocking {
            assertTrue(show(message("msg-a", "First")))
            moveLiveCardTo(OTHER_CHANNEL)

            assertTrue(show(message("msg-b", "Second")))

            assertNotEquals(OTHER_CHANNEL, card().channelId)
        }

    /** With no live card there is nothing to rewrite, keep or lose. */
    @Test
    fun noLiveCardGivesNoTarget() {
        assertEquals(
            LiveCardRewriteTarget(generation = null, existingChannel = null, replacementHasChanged = false),
            liveCardRewriteTarget(message("msg-a", "First"), card = null, replaceCurrentMessage = true),
        )
    }

    /** A card showing this message yields its generation and channel; a blank generation is not one. */
    @Test
    fun cardShowingThisMessageYieldsItsGenerationAndChannel() {
        val update = message("msg-a", "First")

        assertEquals(
            LiveCardRewriteTarget(generation = "gen-1", existingChannel = OTHER_CHANNEL, replacementHasChanged = false),
            liveCardRewriteTarget(update, liveCard(messageIdHex = "msg-a", generation = "gen-1"), true),
        )
        val blank = liveCard(messageIdHex = "msg-a", generation = " ")
        assertEquals(null, liveCardRewriteTarget(update, blank, replaceCurrentMessage = true).generation)
    }

    /** A card showing another message is lost only to a replacement, and lends neither generation nor channel. */
    @Test
    fun cardShowingAnotherMessageIsLostOnlyToAReplacement() {
        val card = liveCard(messageIdHex = "msg-b", generation = "gen-1")

        assertEquals(
            LiveCardRewriteTarget(generation = null, existingChannel = null, replacementHasChanged = true),
            liveCardRewriteTarget(message("msg-a", "First"), card, replaceCurrentMessage = true),
        )
        val enrichment = liveCardRewriteTarget(message("msg-a", "First"), card, replaceCurrentMessage = false)
        assertFalse(enrichment.replacementHasChanged)
    }

    /** An invite keeps the channel only of a live invite card for the same account and group. */
    @Test
    fun inviteKeepsOnlyItsOwnInviteCardsChannel() {
        val own = liveCard(messageIdHex = null, generation = "gen-1", inviteGroupIdHex = "group-a")
        val other = liveCard(messageIdHex = null, generation = "gen-1", inviteGroupIdHex = "group-b")

        assertEquals(OTHER_CHANNEL, liveCardRewriteTarget(invite(), own, replaceCurrentMessage = false).existingChannel)
        assertEquals(null, liveCardRewriteTarget(invite(), other, replaceCurrentMessage = false).existingChannel)
    }

    /** Posts [update] through the presenter with the given rewrite flags. */
    private suspend fun show(
        update: NotificationUpdateFfi,
        silentUpdate: Boolean = false,
        replaceCurrentMessage: Boolean = false,
    ): Boolean =
        presenter.show(
            update,
            silentUpdate = silentUpdate,
            replaceCurrentMessage = replaceCurrentMessage,
            shortNpub = { it },
        )

    /** Re-posts the live card unchanged except for its channel. */
    private fun moveLiveCardTo(channelId: String) {
        val live = snapshot()
        val moved =
            Notification.Builder
                .recoverBuilder(context, live.notification)
                .setChannelId(channelId)
                .build()
        manager.notify(live.tag, live.id, moved)
        assertEquals(channelId, card().channelId)
    }

    /** Reads the one live user-event card. */
    private fun snapshot(): StatusBarNotification =
        manager.activeNotifications
            .filter { (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 }
            .single()

    /** Reads the one live user-event card's notification. */
    private fun card(): Notification = snapshot().notification

    /** Reads the text of the live card's newest line. */
    private fun lastLine(): String? =
        NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(card())
            ?.messages
            ?.last()
            ?.text
            ?.toString()
}

/** A real channel no message or invite card is routed to. */
private val OTHER_CHANNEL = NotificationChannelSpec.REACTIONS.id

/** Builds a group message update for one conversation. */
private fun message(
    messageIdHex: String,
    text: String,
) = update(NotificationTriggerFfi.NEW_MESSAGE, messageIdHex, text)

/** Builds an invite update for the same conversation. */
private fun invite() = update(NotificationTriggerFfi.GROUP_INVITE, null, null)

/** Builds one notification update for account-a's group-a. */
private fun update(
    trigger: NotificationTriggerFfi,
    messageIdHex: String?,
    text: String?,
) = NotificationUpdateFfi(
    notificationKey = "key",
    conversationKey = "conversation",
    trigger = trigger,
    trafficClass = NotificationTrafficClassFfi.STANDARD,
    accountRef = "account-a",
    accountIdHex = "account-a",
    groupIdHex = "group-a",
    groupName = "Group",
    isDm = false,
    isMention = false,
    messageIdHex = messageIdHex,
    sender = NotificationUserFfi("sender", "Sender", null),
    receiver = NotificationUserFfi("self", "Self", null),
    previewText = text,
    reactionEmoji = null,
    reactedToPreview = null,
    timestampMs = 1000L,
    isFromSelf = false,
    sticker = null,
)

/** Builds a platform card on [OTHER_CHANNEL] with the given stamps, optionally as an invite for [inviteGroupIdHex]. */
private fun liveCard(
    messageIdHex: String?,
    generation: String,
    inviteGroupIdHex: String? = null,
): StatusBarNotification {
    val notification =
        Notification
            .Builder(RuntimeEnvironment.getApplication(), OTHER_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
            .apply {
                extras.putString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX, messageIdHex)
                extras.putString(EXTRA_GENERATION, generation)
                if (inviteGroupIdHex != null) {
                    extras.putString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF, "account-a")
                    extras.putString(LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID, inviteGroupIdHex)
                }
            }
    @Suppress("DEPRECATION")
    return StatusBarNotification("pkg", "pkg", 1, "tag", 0, 0, 0, notification, Process.myUserHandle(), 0L)
}
