package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.NotificationTrafficClassFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device evidence that an agent's final answer on the soundless Agent completions channel is posted as a normal
 * card and does not use up the account's alert: a person's message right after it still rings.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class AgentCompletionAlertDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val listenerProvisioner = NotificationTimingListenerProvisioner(instrumentation)
    private val agentChat = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, AGENT_GROUP_HEX)
    private val personChat = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, PERSON_GROUP_HEX)

    /** Provisions emulator notification access while preserving permission state on physical devices. */
    @Before
    fun provisionNotificationAccess() {
        listenerProvisioner.provisionWithEmulatorPermission(LISTENER_CONNECT_TIMEOUT_MS)
    }

    /** Removes both fixture cards, the recorded completion and only the listener grant this fixture added. */
    @After
    fun cleanUp() {
        NotificationManagerCompat.from(context).cancel(agentChat.tag, agentChat.id)
        NotificationManagerCompat.from(context).cancel(personChat.tag, personChat.id)
        AgentCompletionRegistry.clearForTest()
        listenerProvisioner.release()
    }

    /** A completion posts on Agent completions without being built silent, and the next message still alerts. */
    @Test
    fun aSoundlessCompletionLeavesThePersonsNextMessageAudible() {
        val presenter =
            LocalNotificationPresenter(
                context = context,
                shortcutPublisher = { },
                alertBudget = NotificationAlertBudget(NotificationCatchUpWindow(tailMs = CATCH_UP_TAIL_MS)),
            )
        presenter.ensureChannels()
        val channel =
            context
                .getSystemService(NotificationManager::class.java)
                .getNotificationChannel(NotificationChannelSpec.AGENT_COMPLETIONS.id)
        assertNotNull("Agent completions channel exists", channel)
        val soundless = channel!!.sound == null && !channel.shouldVibrate()
        assertTrue("this fixture needs the default soundless channel", soundless)

        AgentCompletionRegistry.remember(ACCOUNT_REF, AGENT_GROUP_HEX, "agent-answer")
        val completionAlertOnce = postAndObserve(presenter, agentChat, update(AGENT_GROUP_HEX, "agent-answer"))
        val completion = activeCard(agentChat)
        assertEquals(NotificationChannelSpec.AGENT_COMPLETIONS.id, completion.channelId)
        assertEquals("not built silent", Notification.GROUP_ALERT_CHILDREN, completion.groupAlertBehavior)
        assertFalse("the completion is a first post", completionAlertOnce)

        val personAlertOnce = postAndObserve(presenter, personChat, update(PERSON_GROUP_HEX, "person-message"))
        assertFalse("the person's next message still rings", personAlertOnce)
    }

    /** The posted card for [target] as the notification manager holds it. */
    private fun activeCard(target: NotificationDismissalKey): Notification {
        val active =
            context
                .getSystemService(NotificationManager::class.java)
                .activeNotifications
                .firstOrNull { it.tag == target.tag && it.id == target.id }
        assertNotNull("card ${target.tag} is posted", active)
        return active!!.notification
    }

    /** Posts [update] to [target], returns the alert-once flag the listener saw and drains any silent rewrite. */
    private fun postAndObserve(
        presenter: LocalNotificationPresenter,
        target: NotificationDismissalKey,
        update: NotificationUpdateFfi,
    ): Boolean {
        NotificationTimingDeviceEvents.arm(context.packageName, target.tag, target.id)
        val posted = runBlocking { presenter.show(update = update, shortNpub = { "npub1agent" }) }
        assertTrue("the card for ${update.messageIdHex} must be written", posted)
        val first = NotificationTimingDeviceEvents.awaitPost(LISTENER_POST_TIMEOUT_MS)
        assertNotNull("listener did not report the card for ${update.messageIdHex}", first)
        var extra = NotificationTimingDeviceEvents.awaitPost(NO_ADDITIONAL_POST_WINDOW_MS)
        while (extra != null) {
            assertTrue("a rewrite must never ring again", extra.onlyAlertOnce)
            extra = NotificationTimingDeviceEvents.awaitPost(NO_ADDITIONAL_POST_WINDOW_MS)
        }
        assertNull(extra)
        return first!!.onlyAlertOnce
    }

    /** One synthetic direct message in [groupIdHex], keyed by [messageIdHex]. */
    private fun update(
        groupIdHex: String,
        messageIdHex: String,
    ): NotificationUpdateFfi =
        NotificationUpdateFfi(
            notificationKey = "agent-completion-device-$messageIdHex",
            conversationKey = "agent-completion-$groupIdHex",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            trafficClass = NotificationTrafficClassFfi.STANDARD,
            accountRef = ACCOUNT_REF,
            accountIdHex = ACCOUNT_REF,
            groupIdHex = groupIdHex,
            groupName = "Direct chat",
            isDm = true,
            isMention = false,
            messageIdHex = messageIdHex,
            sender = NotificationUserFfi(accountIdHex = "from-$groupIdHex", displayName = "Sender", pictureUrl = null),
            receiver = NotificationUserFfi(accountIdHex = ACCOUNT_REF, displayName = "Receiver", pictureUrl = null),
            previewText = "Agent completion probe $messageIdHex",
            reactionEmoji = null,
            reactedToPreview = null,
            timestampMs = System.currentTimeMillis(),
            isFromSelf = false,
            sticker = null,
        )

    private companion object {
        const val ACCOUNT_REF = "agent-completion-account"
        const val AGENT_GROUP_HEX = "agent-completion-agent-chat"
        const val PERSON_GROUP_HEX = "agent-completion-person-chat"
        const val CATCH_UP_TAIL_MS = 300L
        const val LISTENER_CONNECT_TIMEOUT_MS = 15_000L
        const val LISTENER_POST_TIMEOUT_MS = 5_000L
        const val NO_ADDITIONAL_POST_WINDOW_MS = 500L
    }
}
