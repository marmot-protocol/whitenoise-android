package dev.ipf.whitenoise.android.audio.tts

import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Looper
import dev.ipf.whitenoise.android.notifications.QueuedStartShadowService
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentCandidate
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentFormat
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentPreview
import dev.ipf.whitenoise.android.ui.conversation.media.textAttachmentTtsEntry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.Locale

/** Verifies session-bound notification tokens, MediaSession message jumps, single-attachment gating, and live speed. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [QueuedStartShadowService::class])
class TtsPlaybackMediaControlsTest {
    @After
    fun restoreResolver() {
        TtsPlaybackForegroundService.hostResolver = defaultResolver
    }

    /** A stale notification PendingIntent from a prior session is silently dropped once a new session starts. */
    @Test
    fun staleNotificationTokenFromPriorSessionIsRejectedForReplacementSession() {
        val harness = TtsPlaybackForegroundServiceTest.ServiceHarness()
        TtsPlaybackForegroundService.hostResolver = { harness.host }
        harness.speak("First session.")

        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        val firstNotification = requireNotNull(postedNotification())
        val stalePauseIntent =
            shadowOf(firstNotification.actions.first { it.title == "Pause" }.actionIntent).savedIntent
        val staleStopIntent =
            shadowOf(firstNotification.actions.first { it.title == "Stop" }.actionIntent).savedIntent
        assertNotNull(stalePauseIntent.data)

        // Start a replacement session and verify the notification mints a distinct session token URI.
        harness.speak("Replacement session.")
        service.onStartCommand(Intent(context, service::class.java), 0, 2)
        shadowOf(Looper.getMainLooper()).idle()

        val replacementState = harness.controller.state.value
        val secondNotification = requireNotNull(postedNotification())
        val freshPauseIntent =
            shadowOf(secondNotification.actions.first { it.title == "Pause" }.actionIntent).savedIntent
        assertNotEquals(stalePauseIntent.data, freshPauseIntent.data)

        // Stale Pause, stale Stop, and an untokenized Pause are all ignored for the replacement session.
        service.onStartCommand(stalePauseIntent, 0, 3)
        service.onStartCommand(staleStopIntent, 0, 4)
        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PAUSE),
            0,
            5,
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(replacementState, harness.controller.state.value)
        assertEquals(0, harness.stops)

        // The replacement session's own notification PendingIntent operates it cleanly.
        service.onStartCommand(freshPauseIntent, 0, 6)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(harness.controller.state.value is TtsState.Paused)
        lifecycle.destroy()
    }

    /** Stale Pause, Stop, and deleteIntent delivered to an unpromoted service cannot stop or adopt Session B. */
    @Test
    fun staleNotificationActionsOnUnpromotedServicePreserveReplacementEvenWhenPromotionFails() {
        val harness = TtsPlaybackForegroundServiceTest.ServiceHarness()
        TtsPlaybackForegroundService.hostResolver = { harness.host }
        harness.speak("Session A.")

        val sessionALifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val sessionAService = sessionALifecycle.get()
        val context = RuntimeEnvironment.getApplication()
        sessionAService.onStartCommand(Intent(context, sessionAService::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        val firstNotification = requireNotNull(postedNotification())
        val stalePause = shadowOf(firstNotification.actions.first { it.title == "Pause" }.actionIntent).savedIntent
        val staleStop = shadowOf(firstNotification.actions.first { it.title == "Stop" }.actionIntent).savedIntent
        val staleDelete = shadowOf(firstNotification.deleteIntent).savedIntent
        sessionALifecycle.destroy()

        // Session B is now active while no promoted foreground service owns it yet.
        harness.speak("Session B.")
        val sessionBState = harness.controller.state.value

        listOf(stalePause, staleStop, staleDelete).forEachIndexed { index, staleIntent ->
            val unpromoted = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
            val service = unpromoted.get()
            val shadow = shadowOf(service as Service) as QueuedStartShadowService
            shadow.setThrowInStartForeground(ForegroundServiceStartNotAllowedException("background"))

            service.onStartCommand(staleIntent, 0, index + 1)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(sessionBState, harness.controller.state.value)
            assertTrue(shadow.isStoppedBySelf)
            unpromoted.destroy()
            assertEquals(sessionBState, harness.controller.state.value)
        }

        // Also verify successful promotion on an unpromoted service tears itself down without adopting Session B.
        val cleanUnpromoted = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val cleanService = cleanUnpromoted.get()
        val cleanShadow = shadowOf(cleanService as Service) as QueuedStartShadowService
        cleanService.onStartCommand(staleStop, 0, 9)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(sessionBState, harness.controller.state.value)
        assertTrue(cleanShadow.isStoppedBySelf)
        cleanUnpromoted.destroy()
        assertEquals(sessionBState, harness.controller.state.value)
    }

    /** Conversation sessions advertise fast-forward/rewind and route them through TtsHistorySession message jumps. */
    @Test
    fun conversationSessionAdvertisesAndRoutesFastForwardAndRewindThroughHistory() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1", "m2")
            harness.pager.newerPages.addLast(listOf(harness.record("m3")))
            harness.speakConversation("m1", "m2")
            val realHost =
                object : TtsPlaybackSessionHost {
                    override val controller = harness.controller
                    override val conversationSource = harness.session.conversationSource

                    override fun nextSentence() = harness.session.nextSentence()

                    override fun previousSentence() = harness.session.previousSentence()

                    override fun nextMessage() {
                        harness.session.nextMessage(TtsMessageCursor.of(harness.controller.state.value))
                    }

                    override fun previousMessage() {
                        harness.session.previousMessage(TtsMessageCursor.of(harness.controller.state.value))
                    }

                    override fun stopSession() {
                        harness.controller.stop()
                        harness.session.onSessionCleared()
                    }
                }
            TtsPlaybackForegroundService.hostResolver = { realHost }

            val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
            val service = lifecycle.get()
            service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()

            val actions = requireNotNull(service.lastPublishedPlaybackState).actions
            assertTrue(actions and PlaybackState.ACTION_FAST_FORWARD != 0L)
            assertTrue(actions and PlaybackState.ACTION_REWIND != 0L)

            val callback = platformCallbackOf(service)
            callback.onFastForward()
            advanceUntilIdle()
            assertEquals(1, harness.controller.state.value.messageIndex)

            // Fast-forwarding at the newer edge pages m3 into the window instead of ending playback.
            callback.onFastForward()
            advanceUntilIdle()
            assertEquals(listOf("m1", "m2", "m3"), harness.controller.queuedMessageIds())
            assertEquals(2, harness.controller.state.value.messageIndex)

            callback.onRewind()
            advanceUntilIdle()
            assertEquals(1, harness.controller.state.value.messageIndex)
            lifecycle.destroy()
        }

    /** Single-attachment playback suppresses fast-forward/rewind so message jumps cannot terminate the document. */
    @Test
    fun singleAttachmentSuppressesFastForwardAndRewindActionsAndCallbacks() {
        val harness = TtsPlaybackForegroundServiceTest.ServiceHarness()
        var nextMessages = 0
        var previousMessages = 0
        val host =
            object : TtsPlaybackSessionHost by harness.host {
                override fun nextMessage() {
                    nextMessages += 1
                    harness.controller.skipNextMessage()
                }

                override fun previousMessage() {
                    previousMessages += 1
                    harness.controller.skipPreviousMessage()
                }
            }
        TtsPlaybackForegroundService.hostResolver = { host }
        val preview =
            TextAttachmentPreview(
                TextAttachmentCandidate("notes.txt", "text/plain", TextAttachmentFormat.PlainText),
                "First sentence. Second sentence.",
            )
        val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "m1", 0)
        assertTrue(harness.controller.speak(listOf(entry), Locale.US))

        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        val actions = requireNotNull(service.lastPublishedPlaybackState).actions
        assertEquals(0L, actions and PlaybackState.ACTION_FAST_FORWARD)
        assertEquals(0L, actions and PlaybackState.ACTION_REWIND)
        assertTrue(actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L)

        val callback = platformCallbackOf(service)
        callback.onFastForward()
        callback.onRewind()
        assertEquals(0, nextMessages)
        assertEquals(0, previousMessages)
        assertTrue(harness.controller.state.value is TtsState.Speaking)
        lifecycle.destroy()
    }

    /** Device lock and App Lock gate onFastForward/onRewind and evaluate App Lock once per callback. */
    @Test
    fun deviceLockAndAppLockGateFastForwardAndRewindWithoutDuplicateChecks() {
        val harness = TtsPlaybackForegroundServiceTest.ServiceHarness()
        var appLockAllowed = true
        var appLockChecks = 0
        var nextMessages = 0
        var previousMessages = 0
        val host =
            object : TtsPlaybackSessionHost by harness.host {
                override fun nextMessage() {
                    nextMessages += 1
                }

                override fun previousMessage() {
                    previousMessages += 1
                }

                override fun enforceAppLockBoundary(): Boolean {
                    appLockChecks += 1
                    if (!appLockAllowed) {
                        stopSession()
                        return false
                    }
                    return true
                }
            }
        harness.controller.speak(
            listOf(
                TtsSpeakableEntry("a", "Alice", "First.", messageIdHex = "m1"),
                TtsSpeakableEntry("b", "Bob", "Second.", messageIdHex = "m2"),
            ),
            Locale.US,
        )
        val context = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        var locked = false
        val callback = TtsPlaybackMediaSessionCallback(host) { locked }
        try {
            keyguard.setIsDeviceLocked(false)
            callback.onFastForward()
            assertEquals(1, nextMessages)
            assertEquals(1, appLockChecks)

            locked = true
            callback.onFastForward()
            callback.onRewind()
            assertEquals(1, nextMessages)
            assertEquals(0, previousMessages)
            assertEquals(3, appLockChecks)

            locked = false
            appLockAllowed = false
            callback.onRewind()
            assertEquals(0, previousMessages)
            assertEquals(1, harness.stops)
            assertTrue(harness.controller.state.value is TtsState.Idle)
        } finally {
            keyguard.setIsDeviceLocked(false)
        }
    }

    /** MediaSession PlaybackState mirrors live applied utterance speed while speaking and 0f when paused. */
    @Test
    fun mediaSessionPlaybackStatePublishesLiveAppliedSpeedAndZeroWhenPaused() {
        var configuredRate = 1.5f
        val engine = TtsPlaybackForegroundServiceTest.FakeServiceEngine()
        val controller =
            TtsController(
                audioFocus = TtsPlaybackForegroundServiceTest.GrantedFocus(),
                maxChunkLength = 4_000,
                speechRate = { configuredRate },
            )
        controller.attachEngine(engine)
        val host =
            object : TtsPlaybackSessionHost {
                override val controller: TtsController get() = controller

                override fun nextSentence() = Unit

                override fun previousSentence() = Unit

                override fun stopSession() = controller.stop()
            }
        TtsPlaybackForegroundService.hostResolver = { host }
        assertTrue(controller.speak("First sentence. Second sentence.", Locale.US))

        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        val initial = requireNotNull(service.lastPublishedPlaybackState)
        assertEquals(PlaybackState.STATE_PLAYING, initial.state)
        assertEquals(1.5f, initial.playbackSpeed, 0.001f)

        // Changing rate takes effect at the next sentence boundary, not before.
        configuredRate = 2.0f
        controller.onSpeechRateChanged()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1.5f, requireNotNull(service.lastPublishedPlaybackState).playbackSpeed, 0.001f)

        engine.complete(0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2.0f, requireNotNull(service.lastPublishedPlaybackState).playbackSpeed, 0.001f)

        controller.pause()
        shadowOf(Looper.getMainLooper()).idle()
        val paused = requireNotNull(service.lastPublishedPlaybackState)
        assertEquals(PlaybackState.STATE_PAUSED, paused.state)
        assertEquals(0f, paused.playbackSpeed, 0.001f)

        controller.resume()
        shadowOf(Looper.getMainLooper()).idle()
        val resumed = requireNotNull(service.lastPublishedPlaybackState)
        assertEquals(PlaybackState.STATE_PLAYING, resumed.state)
        assertEquals(2.0f, resumed.playbackSpeed, 0.001f)
        lifecycle.destroy()
    }

    private fun postedNotification(): android.app.Notification? =
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java))
            .getNotification(TtsPlaybackForegroundService.NOTIFICATION_ID)

    private fun platformCallbackOf(service: TtsPlaybackForegroundService): MediaSession.Callback {
        val session = ReflectionHelpers.getField<MediaSession>(service, "mediaSession")
        val dispatcher = ReflectionHelpers.getField<Any>(session, "mCallback")
        return ReflectionHelpers.getField(dispatcher, "mCallback")
    }

    private companion object {
        val defaultResolver = TtsPlaybackForegroundService.hostResolver
    }
}
