package dev.ipf.whitenoise.android.notifications

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Looper
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.ConversationDictationForegroundService
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.applyApplicationLanguageTag
import dev.ipf.whitenoise.android.state.onAppLanguageApplied
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

private const val APP_STATE_PATH = "src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"
private const val DELIVERY_PATH = "src/main/java/dev/ipf/whitenoise/android/state/NotificationDeliveryController.kt"
private const val AVAILABILITY_PATH = "src/main/java/dev/ipf/whitenoise/android/state/LocalNotificationAvailability.kt"
private const val SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"
private const val RECORD_PATH = "src/main/java/dev/ipf/whitenoise/android/notifications/ConversationForegroundRecord.kt"
private const val FALLBACK_RUNTIME_PATH = "src/main/java/dev/ipf/whitenoise/android/state/NativePushFallbackRuntime.kt"
private const val EXTRA_START_TRIGGER = "dev.ipf.whitenoise.android.notifications.EXTRA_START_TRIGGER"
private const val EXTRA_FALLBACK_GENERATION =
    "dev.ipf.whitenoise.android.notifications.EXTRA_CAPABILITY_FALLBACK_GENERATION"
private const val FALLBACK_GENERATION = 7L

/**
 * App return must not re-enter `onStartCommand` (a blocking `startService` before the first frame and a
 * Main-thread `startForeground` right after it) while the connection is already published (#3780).
 * Every state that still needs Android's start path keeps queuing the ordinary user-owned start, and the
 * user toggle still stops the connection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackgroundConnectionResumeCoverageTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val publishedTypes = mutableListOf<Int>()
    private var lifecycle: ServiceController<NotificationStreamForegroundService>? = null
    private val heldMain = StandardTestDispatcher(TestCoroutineScheduler())

    /** Counts foreground publications and holds Main, so a launched bootstrap stays in flight until a test runs it. */
    @Before
    fun countForegroundPublications() {
        // The real Main does not hold a bootstrap. Its first step is an off-Main read, and that `withContext`
        // returns without suspending whenever the worker finishes before the caller parks. The bootstrap then runs
        // on into `application as WhiteNoiseApplication`, which this plain Application fails, and leaves a dead job
        // behind a published connection. A held Main never enters the bootstrap body, whatever the worker does.
        Dispatchers.setMain(heldMain)
        ConversationDictationForegroundService.hostResolver = { null }
        NotificationStreamForegroundService.foregroundPublisher = { service, notification, type ->
            publishedTypes += type
            defaultPublisher(service, notification, type)
        }
    }

    /** Destroys the host and puts back the seams and the Main dispatcher this class replaced. */
    @After
    fun restoreSeams() {
        lifecycle?.destroy()
        ConversationDictationForegroundService.hostResolver = defaultResolver
        NotificationStreamForegroundService.foregroundPublisher = defaultPublisher
        Dispatchers.resetMain()
    }

    @Test
    fun resumeReusesPublishedConnectionWithoutStartCommandOrForegroundPublish() {
        val service = publishedConnectionHost()
        publishedTypes.clear()

        assertTrue(NotificationStreamForegroundService.resume(context))

        assertNull("resume must not queue startService", shadowOf(context).nextStartedService)
        assertTrue("resume must not call startForeground", publishedTypes.isEmpty())
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING, service.foreground.connectionServiceType)
        assertTrue(service.foreground.connectionPublished)
        assertFalse(shadowOf(service as Service).isForegroundStopped)
    }

    /** App return no longer redraws the card, so a language change redraws it without a foreground start. */
    @Test
    fun languageChangeRedrawsPublishedCardWithoutForegroundStart() {
        val service = publishedConnectionHost()
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.cancelAll()
        publishedTypes.clear()

        service.onConfigurationChanged(Configuration(context.resources.configuration))

        assertNotNull(shadowOf(notifications).getNotification(BackgroundConnectionNotification.NOTIFICATION_ID))
        assertTrue("a language change must not call startForeground", publishedTypes.isEmpty())
        assertNull(shadowOf(context).nextStartedService)
        assertTrue(service.foreground.connectionPublished)
    }

    /** The ongoing card says when the connection is down and returns to normal once it runs again (#6352). */
    @Test
    fun publishedCardFollowsTheConnectionBeingDown() {
        val service = publishedConnectionHost()
        val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
        val title = {
            val card = notifications.getNotification(BackgroundConnectionNotification.NOTIFICATION_ID)
            card.extras.getString(Notification.EXTRA_TITLE)
        }
        publishedTypes.clear()

        service.foreground.showConnectionStalled(true)
        assertEquals("White Noise is not connected", title())

        service.foreground.showConnectionStalled(false)
        assertEquals("White Noise is connected", title())
        assertTrue("a redraw must not call startForeground", publishedTypes.isEmpty())
    }

    /** Android 11 and 12 report no in-app language change, so the app redraws the published card itself. */
    @Config(sdk = [30])
    @Test
    fun appLanguageChangeBelowAndroid13RedrawsThePublishedCard() {
        publishedConnectionHost()
        val notifications = context.getSystemService(NotificationManager::class.java)
        publishedTypes.clear()
        try {
            applyApplicationLanguageTag("de")
            context.onAppLanguageApplied()

            val card = shadowOf(notifications).getNotification(BackgroundConnectionNotification.NOTIFICATION_ID)
            assertEquals("White Noise ist verbunden", card.extras.getString(Notification.EXTRA_TITLE))
            assertTrue("redraw must not call startForeground", publishedTypes.isEmpty())
        } finally {
            applyApplicationLanguageTag("")
        }
    }

    @Test
    fun languageChangeAfterReleaseDoesNotRedrawTheCard() {
        val service = publishedConnectionHost()
        assertTrue(NotificationStreamForegroundService.stop(context))
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.cancelAll()

        service.onConfigurationChanged(Configuration(context.resources.configuration))

        assertNull(shadowOf(notifications).getNotification(BackgroundConnectionNotification.NOTIFICATION_ID))
    }

    /** Delivery reconcile on app return asks for a capability fallback; it joins the published connection. */
    @Test
    fun capabilityFallbackJoinsPublishedConnectionWithoutStartCommandOrForegroundPublish() {
        val service = publishedConnectionHost()
        publishedTypes.clear()

        assertTrue(NotificationStreamForegroundService.startCapabilityFallback(context, FALLBACK_GENERATION))

        assertNull("a joined fallback must not queue startService", shadowOf(context).nextStartedService)
        assertTrue("a joined fallback must not call startForeground", publishedTypes.isEmpty())
        assertEquals(
            "the fallback generation is attached to this instance",
            setOf(FALLBACK_GENERATION),
            service.capabilityFallbackRequests.reject(FALLBACK_GENERATION),
        )
        assertTrue(service.foreground.connectionPublished)
    }

    @Test
    fun capabilityFallbackJoinsResumedBootstrapWithoutSecondStart() {
        val service = publishedConnectionHost()
        assertTrue(NotificationStreamForegroundService.resume(context))
        publishedTypes.clear()

        assertTrue(NotificationStreamForegroundService.startCapabilityFallback(context, FALLBACK_GENERATION))

        assertNull(shadowOf(context).nextStartedService)
        assertTrue(publishedTypes.isEmpty())
        assertEquals(setOf(FALLBACK_GENERATION), service.capabilityFallbackRequests.reject(FALLBACK_GENERATION))
    }

    @Test
    fun capabilityFallbackWithoutLiveHostQueuesItsOwnStart() {
        assertTrue(NotificationStreamForegroundService.startCapabilityFallback(context, FALLBACK_GENERATION))

        assertFallbackStartQueued()
    }

    @Test
    fun capabilityFallbackAfterConnectionReleaseQueuesItsOwnStart() {
        publishedConnectionHost()
        assertTrue(NotificationStreamForegroundService.stop(context))

        assertTrue(NotificationStreamForegroundService.startCapabilityFallback(context, FALLBACK_GENERATION))

        assertFallbackStartQueued()
    }

    @Test
    fun capabilityFallbackOffMainQueuesItsOwnStart() {
        publishedConnectionHost()
        val started = AtomicBoolean()
        val worker =
            Thread {
                started.set(NotificationStreamForegroundService.startCapabilityFallback(context, FALLBACK_GENERATION))
            }
        worker.start()
        worker.join(5_000L)

        assertFalse(worker.isAlive)
        assertTrue(started.get())
        assertFallbackStartQueued()
    }

    @Test
    fun resumeWithoutLiveHostQueuesUserOwnedStart() {
        assertTrue(NotificationStreamForegroundService.resume(context))

        assertUserOwnedStartQueued()
    }

    @Test
    fun resumeAfterConnectionReleaseQueuesStart() {
        val service = publishedConnectionHost()
        assertTrue(NotificationStreamForegroundService.stop(context))
        assertEquals(0, service.foreground.connectionServiceType)

        assertTrue(NotificationStreamForegroundService.resume(context))

        assertUserOwnedStartQueued()
    }

    /** A user-owned resume must not join a bootstrap that is still running, it queues a full start instead. */
    @Test
    fun resumeWhileBootstrapIsInFlightQueuesStart() {
        assertTrue(NotificationStreamForegroundService.start(context, ForegroundStartTrigger.UserToggle))
        val command = requireNotNull(shadowOf(context).nextStartedService)
        val controller = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
        lifecycle = controller
        // The held Main keeps the launched bootstrap in flight.
        controller.get().onStartCommand(command, 0, 1)

        assertTrue(NotificationStreamForegroundService.resume(context))

        assertUserOwnedStartQueued()
    }

    @Test
    fun resumeOffMainQueuesStart() {
        publishedConnectionHost()
        val resumed = AtomicBoolean()
        val worker = Thread { resumed.set(NotificationStreamForegroundService.resume(context)) }
        worker.start()
        worker.join(5_000L)

        assertFalse(worker.isAlive)
        assertTrue(resumed.get())
        assertUserOwnedStartQueued()
    }

    /** Turning the connection off after a resume releases it, and the cancelled replay cannot publish it again. */
    @Test
    fun toggleOffAfterResumeStillStopsConnection() {
        val service = publishedConnectionHost()
        publishedTypes.clear()
        assertTrue(NotificationStreamForegroundService.resume(context))

        assertTrue(NotificationStreamForegroundService.stop(context))
        // The release cancels the replayed bootstrap, so letting Main run cannot bring the connection back.
        heldMain.scheduler.advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, service.foreground.connectionServiceType)
        assertFalse(service.foreground.connectionPublished)
        assertTrue(shadowOf(service as Service).isForegroundStopped)
        assertTrue("a stopped resume must not publish again", publishedTypes.isEmpty())
        assertNull(shadowOf(context).nextStartedService)
    }

    /** Only app return takes the reuse path; the toggle keeps a real start so #164 rejection reconciles it. */
    @Test
    fun onlyForegroundReturnUsesTheResumePath() {
        val appState = appModuleSource(APP_STATE_PATH)
        val foreground = appState.functionBody("setAppInForeground")
        assertTrue("resumeBackgroundConnectionWhenShown()" in foreground)
        assertFalse("startBackgroundConnectionService()" in foreground)
        assertTrue(
            "notificationDelivery.resumeBackgroundConnectionService()" in
                appModuleSource(AVAILABILITY_PATH).functionBody("resumeBackgroundConnectionWhenShown"),
        )
        val delivery = appModuleSource(DELIVERY_PATH)
        assertTrue("startBackgroundConnectionService()" in delivery.functionBody("setBackgroundConnectionEnabled"))
        assertTrue(
            "NotificationStreamForegroundService.startCapabilityFallback(appContext, requestGeneration)" in
                appModuleSource(FALLBACK_RUNTIME_PATH),
        )
        assertTrue(
            "NotificationStreamForegroundService.resume(appContext)" in
                delivery.functionBody("resumeBackgroundConnectionService"),
        )
    }

    /** The reuse path never publishes or starts, and replays the start's ownership signals. */
    @Test
    fun resumePathReplaysUserOwnedStartWithoutAndroidStartWork() {
        val body = appModuleSource(SERVICE_PATH).functionBody("reusePublishedConnection")
        listOf("startForeground", "promoteConnection", "startForegroundService", "startService").forEach {
            assertFalse("reusePublishedConnection must not call $it", it in body)
        }
        listOf(
            "Looper.getMainLooper()",
            "activeHost === this",
            "bootstrapJob?.isActive == true",
            "foreground.connectionPublished",
            "capabilityFallbackRequests.register(capabilityFallbackGeneration)",
            "notifyCapabilityFallbackStarted",
            "connectionStartEpoch.incrementAndGet()",
            "pendingUserOwnedStart = true",
            "ForegroundStartTrigger.UserToggle",
        ).forEach { assertTrue("reusePublishedConnection must keep $it", it in body) }
        // The replayed bootstrap cannot publish either: only onStartCommand promotes the connection.
        val service = appModuleSource(SERVICE_PATH)
        assertEquals(1, Regex("""\bpromoteConnection\(""").findAll(service).count())
        assertTrue("foreground.promoteConnection(trigger)" in service.functionBody("onStartCommand"))
        val record = appModuleSource(RECORD_PATH)
        val start = record.indexOf("val connectionPublished")
        assertTrue("ConversationForegroundRecord must declare connectionPublished", start >= 0)
        val published = record.substring(start, record.indexOf("/**", start))
        listOf(
            "isCurrent()",
            "foregroundPromoted",
            "!showingDeadlinePlaceholder",
            "pendingStartDeadlineId == null",
            "!hasCaptureLease",
            "publishedServiceType == connectionServiceType",
            "BackgroundConnectionNotification.NOTIFICATION_ID",
        ).forEach { assertTrue("connectionPublished must check $it", it in published) }
    }

    /** A host whose connection bootstrap has finished: current, promoted, with no job in flight. */
    private fun publishedConnectionHost(): NotificationStreamForegroundService {
        val controller = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
        lifecycle = controller
        val service = controller.get()
        service.foreground.promoteConnection(ForegroundStartTrigger.UserToggle)
        // A stale dictation action makes this the active host without launching a connection bootstrap.
        service.onStartCommand(
            Intent(service, NotificationStreamForegroundService::class.java)
                .setAction(ConversationDictationForegroundService.ACTION_CANCEL),
            0,
            1,
        )
        assertTrue(service.foreground.connectionPublished)
        assertNull(shadowOf(context).nextStartedService)
        return service
    }

    private fun assertUserOwnedStartQueued() {
        val queued = shadowOf(context).nextStartedService
        assertNotNull("a full start must be queued", queued)
        assertEquals(ForegroundStartTrigger.UserToggle.extraValue, queued.getStringExtra(EXTRA_START_TRIGGER))
    }

    private fun assertFallbackStartQueued() {
        val queued = shadowOf(context).nextStartedService
        assertNotNull("a capability fallback start must be queued", queued)
        assertEquals(ForegroundStartTrigger.CapabilityFallback.extraValue, queued.getStringExtra(EXTRA_START_TRIGGER))
        assertEquals(FALLBACK_GENERATION, queued.getLongExtra(EXTRA_FALLBACK_GENERATION, 0L))
    }

    private companion object {
        val defaultPublisher = NotificationStreamForegroundService.foregroundPublisher
        val defaultResolver = ConversationDictationForegroundService.hostResolver
    }
}
