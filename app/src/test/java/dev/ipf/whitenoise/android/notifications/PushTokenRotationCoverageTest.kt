package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.PushWakeRecoveryStart
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.KeystoreSecureStore
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.RecordingNativePushFallbackPlatform
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.beginDeliveryModeTransaction
import dev.ipf.whitenoise.android.state.endDeliveryModeTransaction
import dev.ipf.whitenoise.android.state.finishNotificationDeliveryModeTransaction
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private const val FCM_SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/MarmotFirebaseMessagingService.kt"
private const val STREAM_SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"
private const val SYNC_WORKER_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NativePushRegistrationSyncWorker.kt"
private const val MODE_OWNERSHIP_PATH =
    "src/main/java/dev/ipf/whitenoise/android/state/NotificationDeliveryControllerModeOwnership.kt"
private const val APPLICATION_PATH =
    "src/main/java/dev/ipf/whitenoise/android/WhiteNoiseApplication.kt"
private const val ACTION_SYNC_NATIVE_PUSH =
    "dev.ipf.whitenoise.android.notifications.SYNC_NATIVE_PUSH_REGISTRATION"

/**
 * Invariant gate for cold- and warm-process FCM token rotation (#5384).
 *
 * Ensures [MarmotFirebaseMessagingService.onNewToken] never lazily initializes a cold [WhiteNoiseAppState],
 * atomically persists the rotated token and pending marker, confirms a durable WorkManager backup alongside
 * foreground-service sync, recovers warm failures including after concurrent delivery-mode transactions, and
 * guards passive process-start recovery against active, exhausted, or permission-blocked work.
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

    /** onNewToken inspects initializedAppState() + canSyncNativePushImmediately() and wires every durable fallback. */
    @Test
    fun onNewTokenNeverLazilyConstructsAppStateAndAlwaysHasDurableFallback() {
        val fcmSource = appModuleSource(FCM_SERVICE_PATH)
        val onNewToken = fcmSource.functionBody("onNewToken")
        assertTrue("onNewToken must inspect initializedAppState()", "initializedAppState()" in onNewToken)
        assertTrue(
            "onNewToken must check canSyncNativePushImmediately()",
            "canSyncNativePushImmediately()" in onNewToken,
        )
        assertTrue("onNewToken must commit token+marker atomically", "recordRotatedTokenAndPendingSync(" in onNewToken)
        assertTrue(
            "onNewToken must schedule durable WorkManager fallback",
            "NativePushRegistrationSyncScheduler.schedule(" in onNewToken,
        )
        assertFalse("onNewToken must never lazily initialize app.appState", ".appState" in onNewToken)
        assertFalse("onNewToken must never gate on app != null", "app != null" in onNewToken)
        val handleRotation = fcmSource.functionBody("handlePushTokenRotation")
        assertTrue(
            "successful FGS start must still confirm a delayed WorkManager backup",
            "NATIVE_PUSH_SYNC_FGS_BACKUP_DELAY_MS" in handleRotation,
        )
        assertStreamWorkerAndModeOwnershipWiring()
    }

    /** Cold onNewToken atomically persists, starts FGS, and confirms a delayed backup without AppState. */
    @Test
    fun coldProcessOnNewTokenPersistsStartsServiceAndConfirmsBackupWorkerWithoutInitializingAppState() {
        initTestWorkManager()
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
        assertTrue("delayed WorkManager backup must be confirmed before onNewToken returns", hasEnqueuedSyncWork())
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
        assertTrue("durable sync worker must be enqueued when Android rejects FGS start", hasEnqueuedSyncWork())
    }

    /** Atomic storage failure returns StorageDeferred without partial writes, FGS start, or WorkManager enqueue. */
    @Test
    fun coldProcessStorageFailureReturnsStorageDeferredWithoutPartialWriteOrScheduling() {
        initTestWorkManager()
        val rawPrefs = app.getSharedPreferences("atomic-rotation-failure", Context.MODE_PRIVATE)
        rawPrefs.edit().clear().commit()
        val failingPrefs =
            object : SharedPreferences by rawPrefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = rawPrefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(
                            key: String?,
                            value: String?,
                        ): SharedPreferences.Editor = apply { editor.putString(key, value) }

                        override fun putBoolean(
                            key: String?,
                            value: Boolean,
                        ): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }

                        override fun putLong(
                            key: String?,
                            value: Long,
                        ): SharedPreferences.Editor = apply { editor.putLong(key, value) }

                        override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }

                        override fun commit(): Boolean = false
                    }
                }
            }
        var fgsCalled = false
        var workCalled = false
        val outcome =
            handlePushTokenRotation(
                token = "uncommitted-token",
                initializedAppState = { null },
                canSyncImmediately = { false },
                dispatchToAppRuntime = { _, _ -> error("must not dispatch") },
                persistTokenAndPendingSync = { _, token ->
                    PushTokenStore(failingPrefs).recordRotatedTokenAndPendingSync(token)
                },
                startForegroundSync = {
                    fgsCalled = true
                    true
                },
                scheduleDurableSync = {
                    workCalled = true
                    true
                },
            )
        assertEquals(PushTokenRotationOutcome.StorageDeferred, outcome)
        assertFalse(fgsCalled)
        assertFalse(workCalled)
        assertNull(PushTokenStore(rawPrefs).lastToken())
        assertFalse(PushTokenStore(rawPrefs).nativePushRegistrationSyncPending())
        rawPrefs.edit().clear().commit()

        PushTokenStore.installKeyProvider(
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey = throw GeneralSecurityException("keystore locked")
            },
        )
        try {
            Robolectric
                .buildService(MarmotFirebaseMessagingService::class.java)
                .create()
                .get()
                .onNewToken("locked-tok")
            assertNull(shadowOf(app).nextStartedService)
            assertFalse(hasEnqueuedSyncWork())
        } finally {
            PushTokenStore.installKeyProvider(null)
        }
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
                    while (!hasEnqueuedSyncWork()) delay(10L)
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
                        while (
                            "warm-rotated-token" !in fixture.upsertedPushTokens ||
                            PushTokenStore.create(app).nativePushRegistrationSyncPending()
                        ) {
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
            assertTrue(hasEnqueuedSyncWork())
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
                assertTrue(hasEnqueuedSyncWork())
            } finally {
                fixture.close()
            }
        }

    /** Warm AppState.onPushTokenRotated schedules real durable WorkManager retry on transient sync failure. */
    @Test
    fun warmOnPushTokenRotatedSchedulesDurableRetryOnTransientSyncFailure() =
        runBlocking {
            initTestWorkManager()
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
                )
            try {
                fixture.bootstrap()
                val job = checkNotNull(fixture.appState.onPushTokenRotated("offline-rotated-token"))
                fixture.runWithMainLooperPumping { job.join() }

                assertTrue(PushTokenStore.create(app).nativePushRegistrationSyncPending())
                assertTrue(hasEnqueuedSyncWork())
            } finally {
                fixture.close()
            }
        }

    /** Warm rotation deferred behind a delivery-mode transaction schedules WorkManager recovery if drain fails. */
    @Test
    fun warmRotationDuringConcurrentDeliveryModeTransactionSchedulesRetryOnDrainFailure() =
        runBlocking {
            initTestWorkManager()
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    accounts = listOf(AccountSummaryFfi("account-a", "id-a", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi("account-a", "id-a", true, true),
                    emitStartupNotification = false,
                    onUpsertPushRegistration = { throw IOException("offline during drain") },
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    fcmTokenReader = { "concurrent-mode-token" },
                )
            try {
                fixture.bootstrap()
                val controller = fixture.appState.notificationDelivery
                val epoch = controller.beginDeliveryModeTransaction()
                controller.notificationDeliveryModeBusy = true
                val rotationJob = checkNotNull(fixture.appState.onPushTokenRotated("concurrent-mode-token"))
                fixture.runWithMainLooperPumping { rotationJob.join() }
                assertFalse("must not schedule before delivery-mode transaction settles", hasEnqueuedSyncWork())

                fixture.runWithMainLooperPumping {
                    controller.finishNotificationDeliveryModeTransaction(epoch)
                    controller.endDeliveryModeTransaction()
                }
                assertTrue(PushTokenStore.create(app).nativePushRegistrationSyncPending())
                assertTrue("failed deferred drain must schedule durable WorkManager retry", hasEnqueuedSyncWork())
            } finally {
                fixture.close()
            }
        }

    /** Passive process-start recovery enqueues pending sync and skips exhausted or permission-denied work. */
    @Test
    fun processStartRecoverySchedulesPendingSyncAndRespectsPermissionAndBudget() =
        runBlocking {
            initTestWorkManager()
            val store = PushTokenStore.create(app)
            assertTrue(store.recordRotatedTokenAndPendingSync("cold-startup-pending-token"))

            PushWakeRecoveryStart.serviceOrReceiverCreated()
            withTimeout(5_000L) {
                while (!hasEnqueuedSyncWork()) delay(10L)
            }
            assertNull("passive process-start recovery must not construct AppState", app.initializedAppState())

            WorkManager
                .getInstance(app)
                .cancelAllWork()
                .result
                .get()
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertFalse(NativePushRegistrationSyncScheduler.schedule(app, passiveRecovery = true))
            assertFalse(hasEnqueuedSyncWork())

            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            // Earlier failures never stop recovery; a process start picks the pending token up again (#6353).
            repeat(4) { store.recordNativePushRegistrationSyncAttempt() }
            assertTrue(NativePushRegistrationSyncScheduler.schedule(app, passiveRecovery = true))
            assertTrue(hasEnqueuedSyncWork())

            val fixture = pushFixture(sdkToken = { "cold-startup-pending-token" })
            try {
                fixture.bootstrap()
                fixture.runWithMainLooperPumping {
                    fixture.appState.notificationDelivery.reconcileNotificationDeliveryMode()
                }
                assertEquals(0, store.nativePushRegistrationSyncAttempts())
            } finally {
                fixture.close()
            }
        }

    /** Delayed FGS backup failure retries immediately and surfaces ServiceStartedBackupFailed if both fail. */
    @Test
    fun backupScheduleFailureRetriesImmediatelyAndSurfacesOutcome() {
        val recordedDelays = mutableListOf<Long>()
        val recoveredOutcome =
            handlePushTokenRotation(
                token = "backup-retry-token",
                initializedAppState = { null },
                canSyncImmediately = { false },
                dispatchToAppRuntime = { _, _ -> error("must not dispatch") },
                persistTokenAndPendingSync = { _, _ -> true },
                startForegroundSync = { true },
                scheduleDurableSync = { delayMs ->
                    recordedDelays += delayMs
                    delayMs == 0L
                },
            )
        assertEquals(PushTokenRotationOutcome.ServiceStarted, recoveredOutcome)
        assertEquals(listOf(NATIVE_PUSH_SYNC_FGS_BACKUP_DELAY_MS, 0L), recordedDelays)

        val failedOutcome =
            handlePushTokenRotation(
                token = "backup-failed-token",
                initializedAppState = { null },
                canSyncImmediately = { false },
                dispatchToAppRuntime = { _, _ -> error("must not dispatch") },
                persistTokenAndPendingSync = { _, _ -> true },
                startForegroundSync = { true },
                scheduleDurableSync = { false },
            )
        assertEquals(PushTokenRotationOutcome.ServiceStartedBackupFailed, failedOutcome)
    }

    /** PushTokenPreferences validates registration-sync attempts as Int only and generation as Long only. */
    @Test
    fun pushTokenPreferencesValidatesAttemptsAsIntAndGenerationAsLong() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val keyProvider =
            object : SecureStoreKeyProvider {
                override fun secretKey(): SecretKey = key
            }
        val target = PushTokenPreferences(KeystoreSecureStore(app, "valid-types-target", keyProvider), Any())
        val validLegacy = app.getSharedPreferences("valid-types-legacy", Context.MODE_PRIVATE)
        validLegacy
            .edit()
            .clear()
            .putInt(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, 2)
            .putLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, 7L)
            .commit()
        target.importLegacy("valid", validLegacy)
        assertEquals(2, target.getInt(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, 0))
        assertEquals(7L, target.getLong(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, 0L))

        val invalidAttempts = app.getSharedPreferences("invalid-attempts-legacy", Context.MODE_PRIVATE)
        invalidAttempts
            .edit()
            .clear()
            .putBoolean(KEY_NATIVE_PUSH_REGISTRATION_SYNC_ATTEMPTS, true)
            .commit()
        assertThrows(MalformedLegacyPushSource::class.java) {
            target.importLegacy("invalid-attempts", invalidAttempts)
        }

        val invalidGeneration = app.getSharedPreferences("invalid-generation-legacy", Context.MODE_PRIVATE)
        invalidGeneration
            .edit()
            .clear()
            .putBoolean(KEY_NATIVE_PUSH_REGISTRATION_SYNC_GENERATION, true)
            .commit()
        assertThrows(MalformedLegacyPushSource::class.java) {
            target.importLegacy("invalid-generation", invalidGeneration)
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
        assertFalse(hasEnqueuedSyncWork())
    }

    private fun assertStreamWorkerAndModeOwnershipWiring() {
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
        val activeCheck = workerSource.functionBody("hasActiveNativePushRegistrationSync")
        assertTrue(
            "scheduler dedup must bind queued work to the current durable rotation generation",
            "nativePushRegistrationSyncGenerationTag(currentGeneration)" in activeCheck &&
                "expectedTag in entry.tags" in activeCheck,
        )
        val applicationSource = appModuleSource(APPLICATION_PATH)
        assertTrue(
            "Application passive startup scan must pass passiveRecovery = true",
            "NativePushRegistrationSyncScheduler.schedule(this@WhiteNoiseApplication, passiveRecovery = true)" in
                applicationSource,
        )
        val drain = appModuleSource(MODE_OWNERSHIP_PATH).functionBody("drainDeferredRegistrationSync")
        assertTrue(
            "failed or timed-out deferred delivery-mode drain must schedule durable WorkManager retry",
            "scheduleDeferredNativePushSyncIfNeeded()" in drain,
        )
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

    private fun hasEnqueuedSyncWork(): Boolean =
        WorkManager
            .getInstance(app)
            .getWorkInfosForUniqueWork(NativePushRegistrationSyncScheduler.WORK_NAME)
            .get()
            .any { it.state == WorkInfo.State.ENQUEUED }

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
