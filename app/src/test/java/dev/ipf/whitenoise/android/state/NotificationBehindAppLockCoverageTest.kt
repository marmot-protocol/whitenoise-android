package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.hardware.biometrics.BiometricManager
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.EXTRA_CONTENT_REDACTED
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.wasBuiltSilent
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager

/**
 * #6351: App Lock hides what a notification says while it covers the app, and never stops notifications. Each case
 * turns the real lock on and delivers a message through the production path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationBehindAppLockCoverageTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    /** Allows notifications and gives the device a screen lock, which App Lock needs. */
    @Before
    fun allowNotificationsAndAppLock() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val biometrics = context.getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(biometrics).setCanAuthenticate(true)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    /** Leaves no card behind. */
    @After
    fun removeCards() = context.getSystemService(NotificationManager::class.java).cancelAll()

    /** Leaving the lock screen without unlocking notifies as leaving the unlocked app does, and stays locked. */
    @Test
    fun leavingWithoutUnlockingKeepsNotifications() =
        withLockedApp { fixture ->
            fixture.onMain { fixture.appState.setAppInForeground(false) }
            deliver(fixture)
            assertEquals(PREVIEW, fixture.text())
            assertFalse(checkNotNull(fixture.card()).extras.getBoolean(EXTRA_CONTENT_REDACTED))
            assertTrue("returning still asks to unlock", fixture.appState.appLock.screenVisible)
            assertFalse("replies and reactions still need it", fixture.appState.appLock.notificationActionsAllowed)
        }

    /** A cancelled unlock changes nothing about that. */
    @Test
    fun leavingAfterACancelledUnlockKeepsNotifications() =
        withLockedApp { fixture ->
            fixture.onMain {
                fixture.appState.appLock.markUnlockFailed()
                fixture.appState.setAppInForeground(false)
            }
            deliver(fixture)
            assertEquals(PREVIEW, fixture.text())
        }

    /** With the lock screen in front, a message is announced without its text, even for the chat behind it. */
    @Test
    fun aMessageBehindTheLockScreenIsAnnouncedWithoutItsText() =
        withLockedApp { fixture ->
            val update = fixture.update
            fixture.onMain { fixture.appState.setActiveConversation(update.accountRef, update.groupIdHex) }
            deliver(fixture)
            val card = checkNotNull(fixture.card()) { "the message is not lost" }
            assertTrue(card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
            assertFalse(card.extras.toString().contains(PREVIEW))
            assertNull(card.tickerText)
        }

    /** A chat turned off in Android's own settings stays off behind the lock screen. */
    @Test
    fun aChatTurnedOffInAndroidStaysOff() =
        withLockedApp { fixture ->
            setChatChannel(fixture, NotificationManager.IMPORTANCE_NONE)
            deliver(fixture)
            assertNull(fixture.card())
        }

    /** A chat set to Silent there is announced without a sound. */
    @Test
    fun aChatSetToSilentInAndroidMakesNoSound() {
        assertAnnounced(silently = true) { setChatChannel(it, NotificationManager.IMPORTANCE_LOW) }
    }

    /** The same goes for a chat whose sound was set to None there. */
    @Test
    fun aChatWithItsSoundRemovedInAndroidMakesNoSound() =
        assertAnnounced(silently = true) {
            setChatChannel(it, NotificationManager.IMPORTANCE_HIGH) { setSound(null, null) }
        }

    /** A chat whose own channel makes a sound still makes one. */
    @Test
    fun aChatLeftAloneInAndroidMakesItsSound() {
        assertAnnounced(silently = false) { setChatChannel(it, NotificationManager.IMPORTANCE_HIGH) }
    }

    /**
     * Delivers one message after [prepare] and checks the sound of its hidden card. It must be the only message of its
     * run, because a second one within seconds is silent anyway.
     */
    private fun assertAnnounced(
        silently: Boolean,
        prepare: (NotificationBootstrapTestFixture) -> Unit,
    ) = withLockedApp { fixture ->
        prepare(fixture)
        deliver(fixture)
        val card = checkNotNull(fixture.card()) { "the chat is announced" }
        assertEquals(silently, card.wasBuiltSilent())
        assertTrue(card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
    }

    /** The lock lifts no mute, in front or in the background. */
    @Test
    fun aMutedChatStaysSilent() =
        withLockedApp(muted = true) { fixture ->
            deliver(fixture)
            assertNull(fixture.card())
            fixture.onMain { fixture.appState.setAppInForeground(false) }
            deliver(fixture)
            assertNull(fixture.card())
        }

    /** Runs [block] with the started app in front and its lock screen showing. */
    private fun withLockedApp(
        muted: Boolean = false,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) = runBlocking {
        NotificationBootstrapTestFixture(
            context = context,
            previewText = PREVIEW,
            emitStartupNotification = false,
            accounts = listOf(stateBAccount("account-a", "self")),
            onChatNotificationSettings = { account, group ->
                ChatNotificationSettingsFfi(account, "self", group, muted, null, 0L, ChatNotificationModeFfi.ALL)
            },
        ).use { fixture ->
            fixture.bootstrap()
            val lock = fixture.appState.appLock
            fixture.onMain {
                fixture.appState.setAppInForeground(true)
                lock.updateRequired(true)
            }
            try {
                awaitMainLooper { lock.screenVisible }
                block(fixture)
            } finally {
                fixture.onMain {
                    lock.updateRequired(false)
                    fixture.appState.setAppInForeground(false)
                }
            }
        }
    }

    /** Gives the fixture's chat its own Android channel at [importance], as Android's settings leave it. */
    private fun setChatChannel(
        fixture: NotificationBootstrapTestFixture,
        importance: Int,
        change: NotificationChannel.() -> Unit = {},
    ) {
        val update = fixture.update
        val shortcut = checkNotNull(conversationShortcutId(update.accountRef, update.groupIdHex))
        val parent = NotificationChannelSpec.forUpdate(update).id
        val id = ConversationNotificationChannels.conversationChannelId(parent, shortcut)
        context
            .getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(id, "Chat", importance).apply(change))
    }

    /** Delivers the fixture's message through the production path and waits for it to finish. */
    private suspend fun deliver(fixture: NotificationBootstrapTestFixture) =
        fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(fixture.update) }

    /** The chat's card, or null while there is none. */
    private fun NotificationBootstrapTestFixture.card(): Notification? = activeCardNotificationOrNull()

    /** What the chat's card says. */
    private fun NotificationBootstrapTestFixture.text(): String {
        val card = checkNotNull(card()) { "the message notifies" }
        val style = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(card))
        val message = style.messages.single()
        return message.text.toString()
    }

    private companion object {
        const val PREVIEW = "Meet at the north gate"
    }
}
