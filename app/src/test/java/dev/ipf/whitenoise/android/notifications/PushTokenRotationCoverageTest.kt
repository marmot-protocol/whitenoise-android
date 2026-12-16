package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.RecordingNativePushFallbackPlatform
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val FCM_SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/MarmotFirebaseMessagingService.kt"
private const val STREAM_SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"
private const val SYNC_WORKER_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NativePushRegistrationSyncWorker.kt"
private const val ACTION_SYNC_NATIVE_PUSH =
    "dev.ipf.whitenoise.android.notifications.SYNC_NATIVE_PUSH_REGISTRATION"

/**
 * Invariant gate for cold- and warm-process FCM token rotation (#5384).
 *
 * Ensures [MarmotFirebaseMessagingService.onNewToken] never lazily initializes a cold [WhiteNoiseAppState],
 * persists and schedules foreground + durable WorkManager re-registration when the runtime is absent or
 * startup accounts are still pending, and continues immediate in-process sync when the runtime is warm.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushTokenRotationCoverageTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val app: WhiteNoiseApplication
        get() = RuntimeEnvironment.getApplication() as WhiteNoiseApplication

    private var workManagerInitialized = false

    @Before
    fun setUp() {
        BackgroundConnectionPreferences.setEnabledDurably(app, false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PushTokenStore.create(app).apply {
            clear()
            clearPendingNativePushRegistrationSync()
        }
    }

    @After
    fun tearDown() {
        NotificationStreamForegroundService.stop(app)
        if (workManagerInitialized) {
            WorkManager
                .getInstance(app)
                .cancelAllWork()
                .result
                .get()
            workManagerInitialized = false
        }
    }

    /** onNewToken inspects initializedAppState() + canSyncNativePushImmediately() and never lazily touches appState. */
    @Test
    fun onNewTokenNeverLazilyConstructsAppStateAndAlwaysHasDurableFallback() {
        val fcmSource = appModuleSource(FCM_SERVICE_PATH)
        val onNewToken = fcmSource.functionBody("onNewToken")
        assertTrue("onNewToken must inspect initializedAppState()", "initializedAppState()" in onNewToken)
        assertTrue(
            "onNewToken must check canSyncNativePushImmediately()",
            "canSyncNativePushImmediately()" in onNewToken,
        )
        assertTrue(
            "onNewToken must schedule durable WorkManager fallback",
            "NativePushRegistrationSyncScheduler.schedule(" in onNewToken,
        )
        assertFalse("onNewToken must never lazily initialize app.appState", ".appState" in onNewToken)
        assertFalse("onNewToken must never gate on app != null", "app != null" in onNewToken)

        val streamService = appModuleSource(STREAM_SERVICE_PATH)
        val onStart = streamService.functionBody("onStartCommand")
        val rejectNativeSync = onStart.substringAfter("ForegroundStartDecision.RejectNativePushSyncAndStop ->")
        assertTrue(
            "rejected native-push FGS starts must transfer work off-main",
            "recordPendingPushWakeCatchUpAfterStop()" in rejectNativeSync.substringBefore("ForegroundStartDecision."),
        )
        assertTrue(
            "service teardown transfer must schedule durable native-push sync",
            "NativePushRegistrationSyncScheduler.schedule(applicationContext)" in
                streamService.functionBody("recordPendingPushWakeCatchUpAfterStop"),
        )

        val workerSource = appModuleSource(SYNC_WORKER_PATH)
        val executeWork = workerSource.functionBody("executeNativePushRegistrationSyncWork")
        assertTrue(
            "worker must check pending marker before bootstrapping AppState",
            executeWork.indexOf("isSyncPending(store)") in 0 until executeWork.indexOf("syncRegistration()"),
        )
    }

    /** Cold-process token rotation persists the token and triggers FGS sync without building WhiteNoiseAppState. */
    @Test
    fun coldProcessOnNewTokenPersistsAndStartsSyncServiceWithoutInitializingAppState() {
        assertNull("process must start cold", app.initializedAppState())
        val service = Robolectric.buildService(MarmotFirebaseMessagingService::class.java).create().get()

        service.onNewToken("cold-rotated-token")

        assertNull("cold onNewToken must never lazily construct WhiteNoiseAppState", app.initializedAppState())
        val store = PushTokenStore.create(app)
        assertEquals("cold-rotated-token", store.lastToken())
        assertTrue("durable pending registration sync flag must be set", store.nativePushRegistrationSyncPending())
        val started = shadowOf(app).nextStartedService
        assertNotNull("cold onNewToken must trigger NotificationStreamForegroundService", started)
        assertEquals(ACTION_SYNC_NATIVE_PUSH, started.action)
    }

    /** Android 14+ FGS start rejection falls back to durable WorkManager sync while staying cold. */
    @Test
    fun coldProcessOnNewTokenSchedulesDurableWorkerWhenForegroundServiceStartIsRejected() {
        initTestWorkManager()
        val fgsRejectedApp =
            ColdOrWarmTestApplication(
                base = app,
                warmAppState = null,
                rejectForegroundServiceStart = true,
            )
        val service = createFcmService(fgsRejectedApp)

        service.onNewToken("cold-fgs-rejected-token")

        assertNull("cold onNewToken must never initialize WhiteNoiseAppState", app.initializedAppState())
        val store = PushTokenStore.create(app)
        assertEquals("cold-fgs-rejected-token", store.lastToken())
        assertTrue(store.nativePushRegistrationSyncPending())
        val infos =
            WorkManager
                .getInstance(app)
                .getWorkInfosForUniqueWork(NativePushRegistrationSyncScheduler.WORK_NAME)
                .get()
        assertTrue(
            "durable sync worker must be enqueued when Android rejects FGS start",
            infos.any { it.state == WorkInfo.State.ENQUEUED },
        )
    }

    /** Asynchronous startForeground rejection in NotificationStreamForegroundService schedules durable work. */
    @Test
    fun asyncForegroundPromotionRejectionSchedulesDurableWorker() =
        runBlocking {
            initTestWorkManager()
            val store = PushTokenStore.create(app)
            store.setToken("async-rejected-token")
            store.recordPendingNativePushRegistrationSync()
            val previousPublisher = NotificationStreamForegroundService.foregroundPublisher
            NotificationStreamForegroundService.foregroundPublisher = { _, _, _ ->
                throw ForegroundServiceStartNotAllowedException("background promote blocked")
            }
            try {
                val controller = Robolectric.buildService(NotificationStreamForegroundService::class.java).create()
                val intent =
                    Intent(app, NotificationStreamForegroundService::class.java)
                        .setAction(ACTION_SYNC_NATIVE_PUSH)
                controller.get().onStartCommand(intent, 0, 1)

                withTimeout(5_000L) {
                    while (
                        WorkManager
                            .getInstance(app)
                            .getWorkInfosForUniqueWork(NativePushRegistrationSyncScheduler.WORK_NAME)
                            .get()
                            .none { it.state == WorkInfo.State.ENQUEUED }
                    ) {
                        delay(10L)
                    }
                }
            } finally {
                NotificationStreamForegroundService.foregroundPublisher = previousPublisher
            }
        }

    /** Warm bootstrapped runtime routes directly through AppState.onPushTokenRotated without starting FGS. */
    @Test
    fun warmReadyRuntimeRoutesThroughAppStateAndUpsertsImmediately() =
        runBlocking {
            val fixture = pushFixture(sdkToken = { "warm-rotated-token" })
            try {
                fixture.bootstrap()
                fixture.upsertedPushTokens.clear()
                shadowOf(app).clearStartedServices()
                val warmApp = ColdOrWarmTestApplication(base = app, warmAppState = fixture.appState)
                val service = createFcmService(warmApp)

                service.onNewToken("warm-rotated-token")

                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) {
                        while ("warm-rotated-token" !in fixture.upsertedPushTokens) {
                            delay(5L)
                        }
                    }
                }
                assertEquals("warm-rotated-token", PushTokenStore.create(app).lastToken())
                assertFalse(PushTokenStore.create(app).nativePushRegistrationSyncPending())
                assertNull("warm ready sync must not start FGS", shadowOf(app).nextStartedService)
            } finally {
                fixture.close()
            }
        }

    /** Warm initialized AppState with null marmotRuntime falls back to service + durable sync instead of dropping. */
    @Test
    fun warmAppStateWithNullMarmotRuntimeFallsBackToServiceAndDurableSync() {
        initTestWorkManager()
        val fixture = pushFixture(sdkToken = { "unbootstrapped-token" })
        try {
            assertNull(
                "fixture AppState has null marmotRuntime before bootstrap",
                fixture.appState.notificationDelivery.marmotRuntime,
            )
            val warmColdRuntimeApp =
                ColdOrWarmTestApplication(
                    base = app,
                    warmAppState = fixture.appState,
                    rejectForegroundServiceStart = true,
                )
            val service = createFcmService(warmColdRuntimeApp)

            service.onNewToken("unbootstrapped-token")

            val store = PushTokenStore.create(app)
            assertEquals("unbootstrapped-token", store.lastToken())
            assertTrue(store.nativePushRegistrationSyncPending())
            val infos =
                WorkManager
                    .getInstance(app)
                    .getWorkInfosForUniqueWork(NativePushRegistrationSyncScheduler.WORK_NAME)
                    .get()
            assertTrue(infos.any { it.state == WorkInfo.State.ENQUEUED })
        } finally {
            fixture.close()
        }
    }

    /** Warm runtime with startupAccountListPending=true falls back cleanly instead of exiting early in sync. */
    @Test
    fun warmRuntimeWithStartupAccountListPendingFallsBackCleanly() =
        runBlocking {
            initTestWorkManager()
            val fixture = pushFixture(sdkToken = { "startup-pending-token" })
            try {
                fixture.bootstrap()
                fixture.appState.bootstrapCompleted = false
                fixture.appState.accountListLoaded = false
                assertNotNull(fixture.appState.notificationDelivery.marmotRuntime)
                assertTrue(fixture.appState.notificationDelivery.host.startupAccountListPending)
                val warmPendingApp =
                    ColdOrWarmTestApplication(
                        base = app,
                        warmAppState = fixture.appState,
                        rejectForegroundServiceStart = true,
                    )
                val service = createFcmService(warmPendingApp)

                service.onNewToken("startup-pending-token")

                val store = PushTokenStore.create(app)
                assertEquals("startup-pending-token", store.lastToken())
                assertTrue(store.nativePushRegistrationSyncPending())
                val infos =
                    WorkManager
                        .getInstance(app)
                        .getWorkInfosForUniqueWork(NativePushRegistrationSyncScheduler.WORK_NAME)
                        .get()
                assertTrue(infos.any { it.state == WorkInfo.State.ENQUEUED })
            } finally {
                fixture.close()
            }
        }

    /** Warm AppState.onPushTokenRotated schedules durable retry when immediate upsert fails transiently. */
    @Test
    fun warmOnPushTokenRotatedSchedulesDurableRetryOnTransientSyncFailure() =
        runBlocking {
            val scheduledCount = AtomicInteger(0)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    accounts = listOf(AccountSummaryFfi("account-a", "id-a", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi("account-a", "id-a", true, true),
                    emitStartupNotification = false,
                    onUpsertPushRegistration = { throw IOException("offline") },
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    fcmTokenReader = { "offline-rotated-token" },
                    scheduleNativePushRegistrationSync = {
                        scheduledCount.incrementAndGet()
                        true
                    },
                )
            try {
                fixture.bootstrap()
                val job = checkNotNull(fixture.appState.onPushTokenRotated("offline-rotated-token"))
                fixture.runWithMainLooperPumping { job.join() }

                assertTrue(PushTokenStore.create(app).nativePushRegistrationSyncPending())
                assertEquals(1, scheduledCount.get())
            } finally {
                fixture.close()
            }
        }

    /** Blank rotated tokens are ignored without persisting, starting FGS, or scheduling WorkManager work. */
    @Test
    fun blankTokenIsIgnoredWithoutSideEffects() {
        initTestWorkManager()
        val service = Robolectric.buildService(MarmotFirebaseMessagingService::class.java).create().get()

        service.onNewToken("   ")

        val store = PushTokenStore.create(app)
        assertNull(store.lastToken())
        assertFalse(store.nativePushRegistrationSyncPending())
        assertNull(shadowOf(app).nextStartedService)
        val infos =
            WorkManager
                .getInstance(app)
                .getWorkInfosForUniqueWork(NativePushRegistrationSyncScheduler.WORK_NAME)
                .get()
        assertTrue(infos.isEmpty())
    }

    private fun initTestWorkManager() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .build(),
        )
        workManagerInitialized = true
    }

    private fun pushFixture(sdkToken: suspend () -> String?): NotificationBootstrapTestFixture =
        NotificationBootstrapTestFixture(
            context = app,
            accounts = listOf(AccountSummaryFfi("account-a", "id-a", true, false, false, true, false)),
            initialNotificationSettings = NotificationSettingsFfi("account-a", "id-a", true, true),
            emitStartupNotification = false,
            nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
            pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
            nativePushCapabilityResolver = { NativePushCapability.Available },
            fcmTokenReader = sdkToken,
        )

    private fun createFcmService(base: Context): MarmotFirebaseMessagingService =
        MarmotFirebaseMessagingService().also { service ->
            val attach = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            attach.isAccessible = true
            attach.invoke(service, base)
        }

    private class ColdOrWarmTestApplication(
        private val base: WhiteNoiseApplication,
        private val warmAppState: WhiteNoiseAppState?,
        private val rejectForegroundServiceStart: Boolean = false,
    ) : WhiteNoiseApplication() {
        init {
            attachBaseContext(base)
        }

        override fun getApplicationContext(): Context = this

        override fun initializedAppState(): WhiteNoiseAppState? = warmAppState

        override val appState: WhiteNoiseAppState
            get() = checkNotNull(warmAppState) { "Cold path must not access appState" }

        override fun startForegroundService(service: Intent?): ComponentName? {
            if (rejectForegroundServiceStart) {
                throw ForegroundServiceStartNotAllowedException("background FGS start blocked")
            }
            return base.startForegroundService(service)
        }
    }
}
