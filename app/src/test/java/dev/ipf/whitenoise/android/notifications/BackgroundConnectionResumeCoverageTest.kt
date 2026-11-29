package dev.ipf.whitenoise.android.notifications

import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Looper
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.ConversationDictationForegroundService
import dev.ipf.whitenoise.android.functionBody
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
private const val SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"
private const val RECORD_PATH = "src/main/java/dev/ipf/whitenoise/android/notifications/ConversationForegroundRecord.kt"
private const val EXTRA_START_TRIGGER = "dev.ipf.whitenoise.android.notifications.EXTRA_START_TRIGGER"

/**
 * App return must not re-enter `onStartCommand` (a blocking `startService` before the first frame and a
 * Main-thread `startForeground` right after it) while the connection is already published (#3780).
 * Every state that still needs Android's start path keeps queuing the ordinary user-owned start, and the
 * user toggle still stops the connection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackgroundConnectionResumeCoverageTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val publishedTypes = mutableListOf<Int>()
    private var lifecycle: ServiceController<NotificationStreamForegroundService>? = null

    @Before
    fun countForegroundPublications() {
        ConversationDictationForegroundService.hostResolver = { null }
        NotificationStreamForegroundService.foregroundPublisher = { service, notification, type ->
            publishedTypes += type
            defaultPublisher(service, notification, type)
        }
    }

    @After
    fun restoreSeams() {
        lifecycle?.destroy()
        ConversationDictationForegroundService.hostResolver = defaultResolver
        NotificationStreamForegroundService.foregroundPublisher = defaultPublisher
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

    @Test
    fun resumeWhileBootstrapIsInFlightQueuesStart() {
        assertTrue(NotificationStreamForegroundService.start(context, ForegroundStartTrigger.UserToggle))
        val command = requireNotNull(shadowOf(context).nextStartedService)
        val controller = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
        lifecycle = controller
        // The bootstrap suspends off Main and stays in flight because the main looper is not idled.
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

    @Test
    fun toggleOffAfterResumeStillStopsConnection() {
        val service = publishedConnectionHost()
        publishedTypes.clear()
        assertTrue(NotificationStreamForegroundService.resume(context))

        assertTrue(NotificationStreamForegroundService.stop(context))
        // The release cancels the replayed bootstrap, so letting Main run cannot bring the connection back.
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
        assertTrue("resumeBackgroundConnectionService()" in foreground)
        assertFalse("startBackgroundConnectionService()" in foreground)
        val delivery = appModuleSource(DELIVERY_PATH)
        assertTrue("startBackgroundConnectionService()" in delivery.functionBody("setBackgroundConnectionEnabled"))
        assertTrue(
            "NotificationStreamForegroundService.resume(appContext)" in
                delivery.functionBody("resumeBackgroundConnectionService"),
        )
    }

    /** The reuse path never publishes or starts, and replays the user-owned start's ownership signals. */
    @Test
    fun resumePathReplaysUserOwnedStartWithoutAndroidStartWork() {
        val body = appModuleSource(SERVICE_PATH).functionBody("resumePublishedConnection")
        listOf("startForeground", "promoteConnection", "startForegroundService", "startService").forEach {
            assertFalse("resumePublishedConnection must not call $it", it in body)
        }
        listOf(
            "activeHost !== this",
            "bootstrapJob?.isActive == true",
            "foreground.connectionPublished",
            "connectionStartEpoch.incrementAndGet()",
            "pendingUserOwnedStart = true",
            "ForegroundStartTrigger.UserToggle",
        ).forEach { assertTrue("resumePublishedConnection must keep $it", it in body) }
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

    private companion object {
        val defaultPublisher = NotificationStreamForegroundService.foregroundPublisher
        val defaultResolver = ConversationDictationForegroundService.hostResolver
    }
}
