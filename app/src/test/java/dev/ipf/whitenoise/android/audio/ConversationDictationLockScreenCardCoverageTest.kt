package dev.ipf.whitenoise.android.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionNotification
import dev.ipf.whitenoise.android.notifications.ForegroundStartTrigger
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

/**
 * Registered gate for the dictation card on the lock screen.
 *
 * Android hides cards of silent channels there by default, and the microphone may be on. The card's channel is
 * therefore not a silent one, makes no sound or vibration itself, and never overrides a channel turned off before.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
class ConversationDictationLockScreenCardCoverageTest {
    private val defaultHostResolver = ConversationDictationForegroundService.hostResolver
    private val harness = DictationForegroundTestHost()
    private val manager =
        RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java)
    private val lifecycle by lazy {
        ConversationDictationForegroundService.hostResolver = { harness }
        Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
    }

    /** Ends the service and restores the process-wide host seam. */
    @After
    fun tearDown() {
        lifecycle.destroy()
        ConversationDictationForegroundService.hostResolver = defaultHostResolver
    }

    /** With default settings the card counts as one Android shows while locked, and nothing about it is audible. */
    @Test
    fun theCardIsShownWhileLockedWithoutSoundOrVibration() {
        val card = showCard()
        val channel = channelOf(card)

        assertTrue("importance ${channel.importance}", channel.importance >= NotificationManager.IMPORTANCE_DEFAULT)
        assertTrue("never pops up over other apps", channel.importance < NotificationManager.IMPORTANCE_HIGH)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertFalse(channel.shouldShowLights())
        assertFalse(channel.canShowBadge())
        assertEquals(Notification.VISIBILITY_PUBLIC, card.visibility)
        assertTrue(card.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    /** People who already have the old silent channel get the visible one, and only one dictation entry remains. */
    @Test
    fun anUpgradeReplacesTheOldSilentChannel() {
        installOldChannel(NotificationManager.IMPORTANCE_LOW)

        val channel = channelOf(showCard())

        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertNull(manager.getNotificationChannel(LEGACY_DICTATION_CHANNEL_ID))
    }

    /** Someone who chose Silent in Android's settings, or hid its cards while locked, keeps that choice. */
    @Test
    fun anUpgradeKeepsWhatWasChosenInSettings() {
        installOldChannel(NotificationManager.IMPORTANCE_LOW)
        val old = manager.getNotificationChannel(LEGACY_DICTATION_CHANNEL_ID)
        ReflectionHelpers.callInstanceMethod<Void>(old, "lockFields", from(Int::class.java, USER_LOCKED_IMPORTANCE))
        old.lockscreenVisibility = Notification.VISIBILITY_SECRET

        val channel = channelOf(showCard())

        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(Notification.VISIBILITY_SECRET, channel.lockscreenVisibility)
    }

    /** A dictation channel that was turned off before the update stays off, and the composer still says so. */
    @Test
    fun anUpgradeKeepsAChannelThatWasTurnedOff() {
        assertUpgradeKeeps(NotificationManager.IMPORTANCE_NONE, controlsAvailable = false)
    }

    /** A dictation channel that was minimized before the update stays minimized. */
    @Test
    fun anUpgradeKeepsAChannelThatWasMinimized() {
        assertUpgradeKeeps(NotificationManager.IMPORTANCE_MIN, controlsAvailable = true)
    }

    /** A later choice in Android's settings survives every new dictation. */
    @Test
    fun aLaterChoiceInSettingsIsKept() {
        val card = showCard()
        channelOf(card).importance = NotificationManager.IMPORTANCE_NONE

        ConversationDictationForegroundService.ensureChannel(RuntimeEnvironment.getApplication())

        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(card.channelId).importance)
    }

    /** The keep-connected card in the same service stays on its own quiet channel before and after a dictation. */
    @Test
    fun theKeepConnectedCardStaysQuiet() {
        val service = lifecycle.get()
        service.foreground.promoteConnection(ForegroundStartTrigger.UserToggle)
        showCard()
        harness.conversationDictation.cancel()
        service.foreground.dictation.refreshNotification()

        val connection =
            manager.activeNotifications.single { it.id == BackgroundConnectionNotification.NOTIFICATION_ID }

        assertEquals(NotificationManager.IMPORTANCE_LOW, channelOf(connection.notification).importance)
    }

    /** Starts the production service for one dictation and returns the card it shows. */
    private fun showCard(): Notification {
        val service = lifecycle.get()
        service.onStartCommand(
            Intent(service, NotificationStreamForegroundService::class.java)
                .putExtra(
                    ConversationDictationForegroundService.EXTRA_SESSION_TOKEN,
                    requireNotNull(harness.conversationDictation.notificationSessionToken),
                ),
            0,
            1,
        )
        return manager.activeNotifications
            .single { it.id == NotificationStreamForegroundService.DICTATION_NOTIFICATION_ID }
            .notification
    }

    /** The channel Android applies to [card]. */
    private fun channelOf(card: Notification) = checkNotNull(manager.getNotificationChannel(card.channelId))

    /**
     * Upgrades from an old channel set to [chosen] and expects that choice before and after. One case for each test,
     * because Android gives a deleted channel its earlier settings back when an app creates it again.
     */
    private fun assertUpgradeKeeps(
        chosen: Int,
        controlsAvailable: Boolean,
    ) {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(manager).setNotificationsEnabled(true)
        installOldChannel(chosen)
        assertEquals(controlsAvailable, ConversationDictationForegroundService.notificationControlsAvailable(context))

        ConversationDictationForegroundService.ensureChannel(context)

        val channel = manager.getNotificationChannel(ConversationDictationForegroundService.CHANNEL_ID)
        assertEquals(chosen, channel.importance)
        assertEquals(controlsAvailable, ConversationDictationForegroundService.notificationControlsAvailable(context))
    }

    /** The channel every version before this one created. */
    private fun installOldChannel(importance: Int) {
        manager.createNotificationChannel(NotificationChannel(LEGACY_DICTATION_CHANNEL_ID, "Dictation", importance))
    }

    private companion object {
        /** `NotificationChannel.USER_LOCKED_IMPORTANCE`, which Android sets when the person picks an importance. */
        const val USER_LOCKED_IMPORTANCE = 4
    }
}
