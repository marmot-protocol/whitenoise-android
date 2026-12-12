package dev.ipf.whitenoise.android.audio.tts

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.os.Looper
import dev.ipf.whitenoise.android.notifications.QueuedStartShadowService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

private typealias QueuedShadow = QueuedStartShadowService

/**
 * Read-aloud promotes once per start as a typed `mediaPlayback` foreground service, mirrors later
 * playback state through NotificationManager, and contains a platform-rejected promotion (#4584).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [QueuedStartShadowService::class])
class TtsPlaybackForegroundPromotionTest {
    /** Restores the production host resolver so each case starts isolated. */
    @After
    fun restoreResolver() {
        TtsPlaybackForegroundService.hostResolver = defaultResolver
    }

    /** A start promotes as typed mediaPlayback, and that first notification already carries the media session. */
    @Test
    fun startPromotesAsTypedMediaPlayback() {
        val harness = installHost()
        harness.speak()
        val (service, shadow) = startService(startId = 1)

        assertEquals(
            listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK),
            shadow.publishedNotifications.map { it.serviceType },
        )
        val promoted = shadow.publishedNotifications.single().notification
        assertNotNull(promoted.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java))
        service.destroy()
    }

    /** Pause and resume emissions repost through NotificationManager without re-entering startForeground. */
    @Test
    fun playbackStateChangesUpdateTheNotificationWithoutRepromoting() {
        val harness = installHost()
        harness.speak()
        val (service, shadow) = startService(startId = 1)

        harness.controller.pause()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, shadow.publishedNotifications.size)
        val paused = requireNotNull(postedNotification())
        assertEquals(0, paused.flags and Notification.FLAG_ONGOING_EVENT)
        assertEquals("Play", paused.actions[1].title.toString())

        harness.controller.resume()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, shadow.publishedNotifications.size)
        assertEquals("Pause", requireNotNull(postedNotification()).actions[1].title.toString())
        service.destroy()
    }

    /**
     * A Pause action on a promoted service reposts Paused through NotificationManager without another
     * promotion, so no promotion built from the pre-action Speaking state can land after it.
     */
    @Test
    fun pauseActionOnPromotedServiceDoesNotRepromoteAndPostsPaused() {
        val harness = installHost()
        harness.speak()
        val (lifecycle, shadow) = startService(startId = 1)
        val service = lifecycle.get()

        service.onStartCommand(
            boundActionIntent(harness.controller, service, TtsPlaybackForegroundService.ACTION_PAUSE),
            0,
            2,
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(harness.controller.state.value is TtsState.Paused)
        assertEquals(1, shadow.publishedNotifications.size)
        assertEquals("Play", requireNotNull(postedNotification()).actions[1].title.toString())
        lifecycle.destroy()
    }

    /** An action start on a service that is not promoted still promotes, guarded, before handling the action. */
    @Test
    fun actionStartOnUnpromotedServicePromotesBeforeActing() {
        val harness = installHost()
        harness.speak()
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        val shadow = shadowOf(service as Service) as QueuedStartShadowService

        service.onStartCommand(
            boundActionIntent(harness.controller, service, TtsPlaybackForegroundService.ACTION_PAUSE),
            0,
            1,
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK),
            shadow.publishedNotifications.map { it.serviceType },
        )
        assertTrue(harness.controller.state.value is TtsState.Paused)
        assertEquals("Play", requireNotNull(postedNotification()).actions[1].title.toString())
        lifecycle.destroy()
    }

    /** A background-start rejection is contained, stops the private session and stops the service by startId. */
    @Test
    fun rejectedPromotionStopsTheSessionAndServiceWithoutCrashing() {
        assertRejectedPromotionIsContained(ForegroundServiceStartNotAllowedException("background start"))
    }

    /** A missing foreground-service grant is contained the same way as a background-start rejection. */
    @Test
    fun securityExceptionDuringPromotionStopsTheSessionAndServiceWithoutCrashing() {
        assertRejectedPromotionIsContained(SecurityException("missing mediaPlayback grant"))
    }

    /** Starts with [failure] thrown by promotion and asserts no crash, a stopped session and a startId stop. */
    private fun assertRejectedPromotionIsContained(failure: RuntimeException) {
        val harness = installHost()
        harness.speak()
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        val shadow = shadowOf(service as Service) as QueuedStartShadowService
        shadow.setThrowInStartForeground(failure)

        val result = service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, 3)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(shadow.publishedNotifications.isEmpty())
        assertEquals(1, harness.stops)
        assertTrue(harness.controller.state.value is TtsState.Idle)
        assertEquals(listOf(3), shadow.stopSelfResultCalls)
        assertTrue(shadow.isStoppedBySelf)
        assertNull(postedNotification())
        lifecycle.destroy()
        assertEquals(1, harness.stops)
    }

    /** A rejected older start whose stop is declined leaves the replacement session to its own, successful start. */
    @Test
    fun rejectedStartWithQueuedReplacementKeepsTheReplacementPlaying() {
        val harness = installHost()
        harness.speak("Replacement private sentence.")
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        val shadow = shadowOf(service as Service) as QueuedStartShadowService
        val context = RuntimeEnvironment.getApplication()
        shadow.rejectedStopSelfIds += 1
        shadow.setThrowInStartForeground(ForegroundServiceStartNotAllowedException("stale start"))

        service.onStartCommand(Intent(context, service::class.java), 0, 1)
        shadow.setThrowInStartForeground(null)
        service.onStartCommand(Intent(context, service::class.java), 0, 2)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, harness.stops)
        assertTrue(TtsPlaybackSessionModel.from(harness.controller.state.value).isActive)
        assertEquals(listOf(1), shadow.stopSelfResultCalls)
        assertEquals(
            listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK),
            shadow.publishedNotifications.map { it.serviceType },
        )
        assertNotNull(postedNotification())
        lifecycle.destroy()
    }

    /** Installs a fresh harness as the service host. */
    private fun installHost(): TtsPlaybackForegroundServiceTest.ServiceHarness {
        val harness = TtsPlaybackForegroundServiceTest.ServiceHarness()
        TtsPlaybackForegroundService.hostResolver = { harness.host }
        return harness
    }

    /** Creates and starts the service with [startId], idling Main so the observer mirrors current state. */
    private fun startService(startId: Int): Pair<ServiceController<TtsPlaybackForegroundService>, QueuedShadow> {
        val lifecycle = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
        val service = lifecycle.get()
        service.onStartCommand(Intent(RuntimeEnvironment.getApplication(), service::class.java), 0, startId)
        shadowOf(Looper.getMainLooper()).idle()
        val shadow = shadowOf(service as Service) as QueuedStartShadowService
        assertNotNull(shadow.lastForegroundNotification)
        return lifecycle to shadow
    }

    /** The read-aloud notification currently posted under the service's id, if any. */
    private fun postedNotification(): Notification? =
        shadowOf(RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java))
            .getNotification(TtsPlaybackForegroundService.NOTIFICATION_ID)

    private fun boundActionIntent(
        controller: TtsController,
        service: TtsPlaybackForegroundService,
        action: String,
    ): Intent {
        val token = TtsPlaybackNotificationTokens.tokenFor(controller, controller.state.value.sessionId)
        return Intent(RuntimeEnvironment.getApplication(), service::class.java)
            .setAction(action)
            .setData(TtsPlaybackNotificationTokens.actionUri(token, action))
    }

    private companion object {
        // Captured before any test overrides it, so teardown restores the production resolver.
        val defaultResolver = TtsPlaybackForegroundService.hostResolver
    }
}
