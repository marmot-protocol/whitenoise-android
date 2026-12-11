package dev.ipf.whitenoise.android.audio.tts

import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.session.MediaSession
import android.os.Looper
import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.notifications.QueuedStartShadowService
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentCandidate
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentFormat
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentPreview
import dev.ipf.whitenoise.android.ui.conversation.media.textAttachmentTtsEntry
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [QueuedStartShadowService::class])
class TtsPlaybackForegroundServiceTest {
    private class RejectingForegroundStartContext(
        base: Context,
    ) : ContextWrapper(base) {
        override fun startForegroundService(service: Intent): ComponentName? = throw IllegalStateException("blocked")
    }

    internal class ServiceHarness {
        val engine = FakeServiceEngine()
        var nextSentences = 0
        var previousSentences = 0
        var stops = 0
        val controller =
            TtsController(
                audioFocus = GrantedFocus(),
                maxChunkLength = 4_000,
            )
        val host =
            object : TtsPlaybackSessionHost {
                override val controller: TtsController get() = this@ServiceHarness.controller

                override fun nextSentence() {
                    nextSentences += 1
                }

                override fun previousSentence() {
                    previousSentences += 1
                }

                override fun stopSession() {
                    stops += 1
                    controller.stop()
                }
            }

        init {
            controller.attachEngine(engine)
        }

        fun speak(text: String = "One. Two.") {
            check(controller.speak(text, Locale.US))
        }
    }

    private fun installHost(): ServiceHarness {
        val installed = ServiceHarness()
        TtsPlaybackForegroundService.hostResolver = { installed.host }
        return installed
    }

    /** The read-aloud notification currently posted under the service's id, including post-promotion updates. */
    private fun postedNotification(): android.app.Notification? =
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java))
            .getNotification(TtsPlaybackForegroundService.NOTIFICATION_ID)

    /** Installs a production-shaped host while retaining Robolectric's service lifecycle. */
    private fun installHost(host: TtsPlaybackSessionHost) {
        TtsPlaybackForegroundService.hostResolver = { host }
    }

    @After
    fun restoreResolver() {
        TtsPlaybackForegroundService.hostResolver = defaultResolver
    }

    private companion object {
        // Captured before any test overrides it, so teardown restores the
        // production Application-backed resolver.
        val defaultResolver = TtsPlaybackForegroundService.hostResolver
    }

    @Test
    fun activeSessionRunsInTheForegroundWithAGenericNotification() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        val shadowService = shadowOf(service as Service)
        assertNotNull(shadowService.lastForegroundNotification)
        val notification = shadowService.lastForegroundNotification
        val text =
            notification.extras
                .getCharSequence(android.app.Notification.EXTRA_TITLE)
                ?.toString()
                .orEmpty()
        assertTrue("generic title expected, got '$text'", text.isNotBlank())
        assertFalse("notification must not leak message content", text.contains("One"))
        controller.destroy()
    }

    /** Notification controls retain an attachment's queue and cursor while exposing no document text or filename. */
    @Test
    fun attachmentSessionRetainsItsCursorThroughBackgroundNotificationControls() {
        val harness = installHost()
        val preview =
            TextAttachmentPreview(
                TextAttachmentCandidate(
                    "private-notes.txt",
                    "text/plain",
                    TextAttachmentFormat.PlainText,
                ),
                "First private sentence. Second private sentence.",
            )
        val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
        assertTrue(harness.controller.speak(listOf(entry), Locale.US))
        harness.controller.seekToSentence(entry.messageIdHex, 1, entry.projectionId)
        val session = harness.controller.state.value.sessionId
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PAUSE),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(harness.controller.state.value is TtsState.Paused)
        assertEquals(
            1,
            harness.controller.state.value.passage
                ?.sentenceIndex,
        )
        val notification = requireNotNull(postedNotification())
        val visibleFields =
            listOf(
                notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE),
                notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT),
                notification.extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT),
                notification.tickerText,
            )
        visibleFields.forEach { value ->
            val visible = value?.toString().orEmpty()
            assertFalse("notification must not leak the filename", visible.contains("private-notes.txt"))
            assertFalse("notification must not leak document text", visible.contains("private sentence"))
        }
        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PLAY),
            0,
            3,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(session, harness.controller.state.value.sessionId)
        assertEquals(
            1,
            harness.controller.state.value.passage
                ?.sentenceIndex,
        )
        assertTrue(harness.controller.state.value is TtsState.Speaking)
        lifecycle.destroy()
    }

    /** Word-progress emissions leave the posted notification instance untouched. */
    @Test
    fun wordProgressDoesNotRepostTheNotification() {
        val harness = installHost()
        harness.speak("One two three four.")

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        val posted = postedNotification()
        assertNotNull(posted)

        harness.engine.range(index = 0, start = 0, end = 3)
        harness.engine.range(index = 0, start = 4, end = 7)
        shadowOf(Looper.getMainLooper()).idle()

        // Word progress changes the controller state but nothing this surface
        // shows, so the posted notification must be the same instance.
        assertSame(posted, postedNotification())
        controller.destroy()
    }

    @Test
    fun terminalControllerStateStopsTheService() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        harness.controller.stop()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(shadowOf(service as Service).isStoppedBySelf)
        controller.destroy()
    }

    /** After a terminal state removes the notification, a replacement session posts nothing until its own start. */
    @Test
    fun terminalControllerStateStopsObservingBeforeDestruction() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        harness.controller.stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(postedNotification())

        harness.speak("A replacement session.")
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(postedNotification())
        controller.destroy()
    }

    /** Starting for an already-ended session promotes before stopSelfResult accepts and removes foreground. */
    @Test
    fun startingWithNoActiveSessionStopsImmediately() {
        installHost()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 7)
        shadowOf(Looper.getMainLooper()).idle()

        val shadowService = shadowOf(service as Service) as QueuedStartShadowService
        assertEquals(1, shadowService.publishedNotifications.size)
        assertEquals(listOf("startForeground:2", "stopSelfResult:7:true", "stopForeground:true"), shadowService.events)
        assertNull(shadowService.lastForegroundNotification)
        assertTrue(shadowService.isForegroundStopped)
        assertTrue(shadowService.notificationShouldRemoved)
        assertTrue(shadowService.isStoppedBySelf)
        assertEquals(7, shadowService.stopSelfResultId)
        controller.destroy()
    }

    @Test
    fun platformStartRejectionIsContained() {
        val rejectingContext = RejectingForegroundStartContext(RuntimeEnvironment.getApplication())

        assertFalse(TtsPlaybackForegroundService.start(rejectingContext))
    }

    /** Every notification action is forwarded to the one app-owned playback session. */
    @Test
    fun notificationActionsOperateTheOneSharedSession() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PAUSE),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(harness.controller.state.value is TtsState.Paused)

        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PLAY),
            0,
            3,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(harness.controller.state.value is TtsState.Speaking)

        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_NEXT_SENTENCE),
            0,
            4,
        )
        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PREVIOUS_SENTENCE),
            0,
            5,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, harness.nextSentences)
        assertEquals(1, harness.previousSentences)

        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_STOP),
            0,
            6,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)
        assertTrue(shadowOf(service as Service).isStoppedBySelf)
        controller.destroy()
    }

    /**
     * Proves notification and platform MediaSession actions cross the real
     * history/session boundary at sentence granularity, including paused
     * navigation and sender announcement on a message crossing.
     */
    @Test
    fun systemMediaActionsNavigateTheRealHistorySessionBySentence() =
        runTest {
            val harness = SessionHarness(this)
            harness.pager.loaded += harness.record("m1", sentences = 3)
            harness.pager.loaded += harness.record("m2", sentences = 2)
            harness.speakEntries(listOf(harness.entry("m1", sentences = 3), harness.entry("m2", sentences = 2)))
            val realHost =
                object : TtsPlaybackSessionHost {
                    override val controller = harness.controller

                    override fun nextSentence() = harness.session.nextSentence()

                    override fun previousSentence() = harness.session.previousSentence()

                    override fun stopSession() {
                        harness.controller.stop()
                        harness.session.onSessionCleared()
                    }
                }
            installHost(realHost)

            val serviceController = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
            val service = serviceController.get()
            val context = RuntimeEnvironment.getApplication()
            service.onStartCommand(Intent(context, service::class.java), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()

            service.onStartCommand(
                Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_NEXT_SENTENCE),
                0,
                2,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertCursor(harness.controller.state.value, messageIndex = 0, sentenceIndex = 1)

            val notification = shadowOf(service as Service).lastForegroundNotification
            assertEquals("Previous sentence", notification.actions[0].title.toString())
            assertEquals("Next sentence", notification.actions[2].title.toString())
            val transport = TtsPlaybackMediaSessionCallback(realHost)
            transport.onSkipToNext()
            assertCursor(harness.controller.state.value, messageIndex = 0, sentenceIndex = 2)

            transport.onSkipToNext()
            assertCursor(harness.controller.state.value, messageIndex = 1, sentenceIndex = 0)
            assertTrue(harness.spokenTexts().any { it == "Nm2: Text m2." })

            harness.controller.pause()
            val spokenBeforePausedNavigation = harness.engine.spoken.size
            val focusAcquiresBeforePausedNavigation = harness.focus.acquires
            transport.onSkipToPrevious()

            val paused = harness.controller.state.value
            assertTrue(paused is TtsState.Paused)
            assertCursor(paused, messageIndex = 0, sentenceIndex = 2)
            assertEquals(spokenBeforePausedNavigation, harness.engine.spoken.size)
            assertEquals(focusAcquiresBeforePausedNavigation, harness.focus.acquires)
            serviceController.destroy()
        }

    /** Asserts the public transport cursor without coupling to engine chunk indices. */
    private fun assertCursor(
        state: TtsState,
        messageIndex: Int,
        sentenceIndex: Int,
    ) {
        assertEquals(messageIndex, state.messageIndex)
        assertEquals(sentenceIndex, state.sentenceIndexWithinMessage)
    }

    /** Pausing keeps the service running and reposts its notification without requesting the ongoing flag. */
    @Test
    fun pauseKeepsTheServiceAndItsNotificationAlive() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PAUSE),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()

        // A paused session does not expire: the service stays up and reposts a
        // notification offering Play that the app no longer builds as ongoing.
        // While the service stays in the foreground, the platform's foreground
        // flag still keeps a device from letting the user swipe it away.
        val shadowService = shadowOf(service as Service)
        assertFalse(shadowService.isStoppedBySelf)
        val notification = requireNotNull(postedNotification())
        assertEquals(0, notification.flags and android.app.Notification.FLAG_ONGOING_EVENT)
        controller.destroy()
    }

    @Test
    fun taskRemovalStopsTheSessionExactlyOnce() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        service.onTaskRemoved(null)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)
        controller.destroy()
        assertEquals(1, harness.stops)
    }

    @Test
    fun activeServiceDestructionStopsTheSession() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        controller.destroy()

        assertEquals(1, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)
    }

    /** A delayed teardown must not stop a new queue waiting for its own service start. */
    @Test
    fun retiredServiceDestructionPreservesReplacementPlayback() {
        val harness = installHost()
        harness.speak()
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        harness.controller.stop()
        shadowOf(Looper.getMainLooper()).idle()
        harness.speak("Replacement private sentence.")
        val replacement = harness.controller.state.value

        lifecycle.destroy()

        assertEquals(replacement, harness.controller.state.value)
        assertEquals(0, harness.stops)
        harness.controller.stop()
    }

    /** Resolving a different app host during teardown cannot grant ownership of its speech. */
    @Test
    fun serviceDestructionStopsOnlyItsOriginalHost() {
        val original = installHost()
        original.speak()
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        val replacement = installHost()
        replacement.speak("Other account private sentence.")
        val replacementState = replacement.controller.state.value

        lifecycle.destroy()

        assertTrue(original.controller.state.value is TtsState.Idle)
        assertEquals(1, original.stops)
        assertEquals(replacementState, replacement.controller.state.value)
        assertEquals(0, replacement.stops)
        replacement.controller.stop()
    }

    /** A retained platform callback belongs to the old session even when the controller is reused. */
    @Test
    fun retiredMediaCallbackCannotControlReplacementPlayback() {
        val harness = installHost()
        harness.speak()
        val retired = TtsPlaybackMediaSessionCallback(harness.host)
        harness.controller.stop()
        harness.speak("Replacement first sentence. Replacement second sentence.")
        val replacement = harness.controller.state.value

        retired.onPause()
        retired.onPlay()
        retired.onSkipToNext()
        retired.onSkipToPrevious()
        retired.onStop()

        assertEquals(replacement, harness.controller.state.value)
        assertEquals(0, harness.nextSentences)
        assertEquals(0, harness.previousSentences)
        assertEquals(0, harness.stops)
        val current = TtsPlaybackMediaSessionCallback(harness.host)
        current.onPause()
        assertTrue(harness.controller.state.value is TtsState.Paused)
        current.onPlay()
        assertTrue(harness.controller.state.value is TtsState.Speaking)
        current.onStop()
        assertEquals(1, harness.stops)
    }

    /** A valid service restart binds teardown to the new queue rather than abandoning it. */
    @Test
    fun newServiceStartOwnsReplacementPlayback() {
        val harness = installHost()
        harness.speak()
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        harness.controller.stop()
        shadowOf(Looper.getMainLooper()).idle()
        harness.speak("Replacement private sentence.")
        service.onStartCommand(Intent(context, service::class.java), 0, 2)
        shadowOf(Looper.getMainLooper()).idle()

        lifecycle.destroy()

        assertTrue(harness.controller.state.value is TtsState.Idle)
        assertEquals(1, harness.stops)
    }

    /**
     * A replacement queue the service observes before its own service start arrives is the session a platform Stop
     * ends, because its controls are published only once the media callback operates it.
     */
    @Test
    fun platformStopReachesAReplacementBeforeItsServiceStart() {
        val harness = installHost()
        harness.speak()
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        harness.speak("Replacement private sentence.")
        shadowOf(Looper.getMainLooper()).idle()

        platformCallbackOf(service).onStop()

        assertEquals(1, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)
        lifecycle.destroy()
    }

    /**
     * The callback the service's platform session delivers system media commands to. Robolectric's media controllers
     * do not reach it, so a test reads it from the session the way the platform would dispatch to it.
     */
    private fun platformCallbackOf(service: TtsPlaybackForegroundService): MediaSession.Callback {
        val session = ReflectionHelpers.getField<MediaSession>(service, "mediaSession")
        val dispatcher = ReflectionHelpers.getField<Any>(session, "mCallback")
        return ReflectionHelpers.getField(dispatcher, "mCallback")
    }

    @Test
    fun notificationDismissalStopsTheSession() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_DISMISS),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, harness.stops)
        assertTrue(shadowOf(service as Service).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun playbackChannelIsRegistered() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        val manager = RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java)
        assertNotNull(manager.getNotificationChannel("read_aloud_playback"))
        controller.destroy()
    }

    @Test
    fun notificationActionsRequireUnlockOnPlayAndSentenceSkipOnly() {
        val harness = installHost()
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()

        val playingActions = requireNotNull(postedNotification()).actions.associateBy { it.title.toString() }
        assertTrue(playingActions.getValue("Previous sentence").isAuthenticationRequired)
        assertFalse(playingActions.getValue("Pause").isAuthenticationRequired)
        assertTrue(playingActions.getValue("Next sentence").isAuthenticationRequired)
        assertFalse(playingActions.getValue("Stop").isAuthenticationRequired)

        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PAUSE),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()

        val pausedActions = requireNotNull(postedNotification()).actions.associateBy { it.title.toString() }
        assertTrue(pausedActions.getValue("Previous sentence").isAuthenticationRequired)
        assertTrue(pausedActions.getValue("Play").isAuthenticationRequired)
        assertTrue(pausedActions.getValue("Next sentence").isAuthenticationRequired)
        assertFalse(pausedActions.getValue("Stop").isAuthenticationRequired)
        controller.destroy()
    }

    @Test
    fun lockedDeviceRefusesPlayAndSentenceSkipWhileAllowingPauseAndStop() {
        val harness = installHost()
        harness.speak()
        val context = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        try {
            keyguard.setIsDeviceLocked(false)
            service.onStartCommand(Intent(context, service::class.java), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()

            keyguard.setIsDeviceLocked(true)
            service.onStartCommand(
                Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PAUSE),
                0,
                2,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(harness.controller.state.value is TtsState.Paused)

            service.onStartCommand(
                Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PLAY),
                0,
                3,
            )
            service.onStartCommand(
                Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_NEXT_SENTENCE),
                0,
                4,
            )
            service.onStartCommand(
                Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PREVIOUS_SENTENCE),
                0,
                5,
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(harness.controller.state.value is TtsState.Paused)
            assertEquals(0, harness.nextSentences)
            assertEquals(0, harness.previousSentences)

            val callback = platformCallbackOf(service)
            callback.onPlay()
            callback.onSkipToNext()
            callback.onSkipToPrevious()
            assertTrue(harness.controller.state.value is TtsState.Paused)
            assertEquals(0, harness.nextSentences)
            assertEquals(0, harness.previousSentences)

            callback.onStop()
            assertEquals(1, harness.stops)
            assertTrue(harness.controller.state.value is TtsState.Idle)
        } finally {
            keyguard.setIsDeviceLocked(false)
            controller.destroy()
        }
    }

    @Test
    fun expiredAppLockStopsSessionOnLockedActionMediaCallbackOrScreenWake() {
        val harness = ServiceHarness()
        var appLockAllowed = true
        val gatedHost =
            object : TtsPlaybackSessionHost by harness.host {
                override fun enforceAppLockBoundary(): Boolean {
                    if (!appLockAllowed) {
                        harness.host.stopSession()
                        return false
                    }
                    return true
                }

                override fun playbackNavigationAllowed(): Boolean = enforceAppLockBoundary()
            }
        installHost(gatedHost)
        harness.speak()

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        val context = RuntimeEnvironment.getApplication()
        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        harness.controller.pause()

        appLockAllowed = false
        service.onStartCommand(
            Intent(context, service::class.java).setAction(TtsPlaybackForegroundService.ACTION_PLAY),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)

        // Start a second session and expire App Lock before MediaSession skip.
        appLockAllowed = true
        harness.speak("Second session.")
        service.onStartCommand(Intent(context, service::class.java), 0, 3)
        shadowOf(Looper.getMainLooper()).idle()
        appLockAllowed = false
        platformCallbackOf(service).onSkipToNext()
        assertEquals(2, harness.stops)
        assertEquals(0, harness.nextSentences)

        // Start a third session and expire App Lock before screen wake broadcast.
        appLockAllowed = true
        harness.speak("Third session.")
        service.onStartCommand(Intent(context, service::class.java), 0, 4)
        shadowOf(Looper.getMainLooper()).idle()
        appLockAllowed = false
        context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)
        controller.destroy()
    }

    /** Intra-sentence word ranges skip App Lock re-checks while sentence transitions still enforce App Lock expiry. */
    @Test
    fun wordProgressSkipsAppLockCheckWhileSentenceTransitionEnforcesExpiry() {
        val harness = ServiceHarness()
        var appLockAllowed = true
        var boundaryChecks = 0
        val gatedHost =
            object : TtsPlaybackSessionHost by harness.host {
                override fun enforceAppLockBoundary(): Boolean {
                    boundaryChecks += 1
                    if (!appLockAllowed) {
                        harness.host.stopSession()
                        return false
                    }
                    return true
                }
            }
        installHost(gatedHost)
        harness.speak("One two three. Four five six.")

        val controller = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = controller.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        val checksAfterStart = boundaryChecks

        // Word updates within the same chunk must not re-invoke enforceAppLockBoundary().
        harness.engine.range(index = 0, start = 0, end = 3)
        harness.engine.range(index = 0, start = 4, end = 7)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(checksAfterStart, boundaryChecks)

        // Advancing to the next sentence must re-evaluate App Lock and stop an expired session.
        appLockAllowed = false
        harness.engine.complete(index = 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(checksAfterStart + 1, boundaryChecks)
        assertEquals(1, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)
        controller.destroy()
    }

    internal class GrantedFocus : TtsAudioFocus {
        override fun acquire(
            onFocusLoss: () -> Unit,
            onOwnerSurrender: () -> Unit,
        ): Boolean = true

        override fun release() = Unit
    }

    internal class FakeServiceEngine : TtsSpeechEngine {
        private var doneCallback: ((String?) -> Unit)? = null
        private var rangeCallback: ((String?, Int, Int, Int) -> Unit)? = null
        private val spoken = mutableListOf<String>()

        override fun setLanguage(locale: Locale): Int = TextToSpeech.LANG_AVAILABLE

        override fun setSpeechRate(rate: Float) = Unit

        override fun setCallbacks(
            onStart: (String?) -> Unit,
            onDone: (String?) -> Unit,
            onError: (String?, Int) -> Unit,
            onRangeStart: (String?, Int, Int, Int) -> Unit,
            onStop: (String?, Boolean) -> Unit,
        ) {
            doneCallback = onDone
            rangeCallback = onRangeStart
        }

        override fun clearCallbacks() {
            doneCallback = null
            rangeCallback = null
        }

        /** Reports a spoken word range for the utterance at [index], as an engine does. */
        fun range(
            index: Int,
            start: Int,
            end: Int,
        ) {
            rangeCallback?.invoke(spoken[index], start, end, 0)
        }

        /** Reports completion for the utterance at [index], advancing to the next chunk. */
        fun complete(index: Int) {
            doneCallback?.invoke(spoken[index])
        }

        override fun speak(
            text: String,
            utteranceId: String,
        ): Int {
            spoken += utteranceId
            return TextToSpeech.SUCCESS
        }

        override fun stop() = Unit
    }
}
