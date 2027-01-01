package dev.ipf.whitenoise.android.audio

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The notification card of a recording that waits for Retry or Discard, as the real foreground service shows it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
class ConversationDictationKeptRecordingCardTest {
    private val defaultHostResolver = ConversationDictationForegroundService.hostResolver
    private val harness = DictationForegroundTestHost()
    private val lifecycle by lazy {
        ConversationDictationForegroundService.hostResolver = { harness }
        Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
    }
    private val service by lazy { lifecycle.get() }
    private val notifications by lazy { service.getSystemService(NotificationManager::class.java) }

    /** Ends the service and restores the process-wide host seam. */
    @After
    fun tearDown() {
        lifecycle.destroy()
        ConversationDictationForegroundService.hostResolver = defaultHostResolver
    }

    /** Discard destroys the recording, so a locked phone refuses it on every version and an unlocked one obeys. */
    @Test
    fun discardNeedsAnUnlockedDevice() {
        keepRecording()
        val keyguard = shadowOf(service.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        val discard = shadowOf(card().actions.last().actionIntent).savedIntent

        keyguard.setIsDeviceLocked(true)
        service.onStartCommand(discard, 0, 2)
        assertTrue(harness.platform.pendingCallerAudio)
        assertTrue(harness.conversationDictation.state is ConversationDictationState.Failed)

        keyguard.setIsDeviceLocked(false)
        service.onStartCommand(discard, 0, 3)
        assertFalse(harness.platform.pendingCallerAudio)
        assertFalse(harness.conversationDictation.hasDurableSession)
    }

    /** Discard on the card means the failed recording it names, not a newer dictation that waits behind it. */
    @Test
    fun discardMeansTheRecordingOnTheCard() {
        keepRecording()
        val controller = harness.conversationDictation
        val behind = requireNotNull(controller.state.target).copy(groupIdHex = "another-chat")
        val sealed = ConversationDictationFollowUpOwner.Phase.Sealed
        controller.followUp.queue = listOf(ConversationDictationFollowUpOwner.Pending(99L, behind, sealed))
        val discard = shadowOf(card().actions.last().actionIntent).savedIntent

        service.onStartCommand(discard, 0, 2)

        assertFalse(harness.platform.pendingCallerAudio)
        assertFalse(controller.state is ConversationDictationState.Failed)
    }

    /** A voice note recorded meanwhile covers the card, and ending it brings Retry and Discard back. */
    @Test
    fun endingAVoiceNoteBringsTheCardBack() {
        keepRecording()
        val expected = card().actions.map { it.title.toString() }
        service.foreground.promoteVoice(
            Notification
                .Builder(service, VoiceNoteForegroundService.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build(),
        )

        service.foreground.releaseVoice()

        val shown = notifications.activeNotifications
        assertTrue(shown.any { it.id == NotificationStreamForegroundService.DICTATION_NOTIFICATION_ID })
        assertEquals(expected, card().actions.map { it.title.toString() })
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    /** Starts a dictation and ends it without a transcript, as failed recognition or an answered call does. */
    private fun keepRecording() {
        service.onStartCommand(
            Intent(service, NotificationStreamForegroundService::class.java)
                .putExtra(
                    ConversationDictationForegroundService.EXTRA_SESSION_TOKEN,
                    requireNotNull(harness.conversationDictation.notificationSessionToken),
                ),
            0,
            1,
        )
        harness.platform.pendingCallerAudio = true
        harness.failRecognition()
        service.foreground.dictation.refreshNotification()
    }

    /** The dictation card Android shows now. */
    private fun card(): Notification =
        notifications.activeNotifications
            .single { it.id == NotificationStreamForegroundService.DICTATION_NOTIFICATION_ID }
            .notification
}
