package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.hardware.biometrics.BiometricManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.devices.isDeviceLinkCredentialAvailable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowKeyguardManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import androidx.biometric.BiometricManager as AndroidxBiometricManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [ScriptedBiometricManagerShadow::class])
class AppLockFailClosedTest {
    @After
    fun tearDown() {
        ScriptedBiometricManagerShadow.overrideStatus = null
    }

    /** Transient, unsupported, or unknown biometric statuses fail closed; active PINs always stay available. */
    @Test
    fun transientBiometricStatusesAndSecureKeyguardFailClosed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val keyguard = Shadow.extract<ShadowKeyguardManager>(context.getSystemService(KeyguardManager::class.java))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()

        val failClosedStatuses =
            listOf(
                AndroidxBiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                AndroidxBiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
                AndroidxBiometricManager.BIOMETRIC_ERROR_UNSUPPORTED,
                AndroidxBiometricManager.BIOMETRIC_STATUS_UNKNOWN,
            )
        for (status in failClosedStatuses) {
            ScriptedBiometricManagerShadow.overrideStatus = status
            keyguard.setIsDeviceSecure(true)
            assertEquals(AppLockCredentialAvailability.Available, probeAppLockCredentialAvailability(context))
            assertTrue(isAppLockCredentialAvailable(context))
            assertTrue(isDeviceLinkCredentialAvailable(activity))

            keyguard.setIsDeviceSecure(false)
            assertEquals(AppLockCredentialAvailability.Indeterminate, probeAppLockCredentialAvailability(context))
            assertTrue(isAppLockCredentialAvailable(context))
            assertTrue(isDeviceLinkCredentialAvailable(activity))
        }

        // Confirmed no-credential biometric codes still treat an active screen lock PIN/password as available.
        for (noCredentialStatus in listOf(
            AndroidxBiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED,
            AndroidxBiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
        )) {
            ScriptedBiometricManagerShadow.overrideStatus = noCredentialStatus
            keyguard.setIsDeviceSecure(true)
            assertEquals(AppLockCredentialAvailability.Available, probeAppLockCredentialAvailability(context))
            assertTrue(isAppLockCredentialAvailable(context))
            assertTrue(isDeviceLinkCredentialAvailable(activity))

            keyguard.setIsDeviceSecure(false)
            assertEquals(
                AppLockCredentialAvailability.ConfirmedUnavailable,
                probeAppLockCredentialAvailability(context),
            )
            assertFalse(isAppLockCredentialAvailable(context))
            assertFalse(isDeviceLinkCredentialAvailable(activity))
        }
    }

    /** BIOMETRIC_SUCCESS short-circuits without querying KeyguardManager over Binder IPC. */
    @Test
    fun biometricSuccessShortCircuitsKeyguardLookup() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        ScriptedBiometricManagerShadow.overrideStatus = AndroidxBiometricManager.BIOMETRIC_SUCCESS
        var keyguardLookups = 0
        val countingContext =
            object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? {
                    if (name == Context.KEYGUARD_SERVICE) keyguardLookups += 1
                    return super.getSystemService(name)
                }
            }
        assertEquals(AppLockCredentialAvailability.Available, probeAppLockCredentialAvailability(countingContext))
        assertEquals(0, keyguardLookups)
    }

    /** An unreadable or missing KeyguardManager fails closed even if BiometricManager reports none enrolled. */
    @Test
    fun unreadableKeyguardManagerFailsClosed() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        ScriptedBiometricManagerShadow.overrideStatus = AndroidxBiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED

        val missingKeyguardContext =
            object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? {
                    if (name == Context.KEYGUARD_SERVICE) return null
                    return super.getSystemService(name)
                }
            }
        assertEquals(
            AppLockCredentialAvailability.Indeterminate,
            probeAppLockCredentialAvailability(missingKeyguardContext),
        )
        assertTrue(isAppLockCredentialAvailable(missingKeyguardContext))

        val throwingKeyguardContext =
            object : ContextWrapper(base) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? {
                    if (name == Context.KEYGUARD_SERVICE) {
                        throw SecurityException("unreadable")
                    }
                    return super.getSystemService(name)
                }
            }
        assertEquals(
            AppLockCredentialAvailability.Indeterminate,
            probeAppLockCredentialAvailability(throwingKeyguardContext),
        )
        assertTrue(isAppLockCredentialAvailable(throwingKeyguardContext))
    }

    /** Indeterminate probes keep an active lock engaged; ConfirmedUnavailable clears it and resumes foreground work. */
    @Test
    fun transientProbeKeepsLockEngagedWhileConfirmedUnavailableClearsLockAndResumesForeground() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var currentAvailability = AppLockCredentialAvailability.Indeterminate
            var deferredResumes = 0
            var foregroundResumes = 0
            val lock =
                controller(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    resumeForegroundWork = { foregroundResumes++ },
                    resumeDeferredWork = { deferredResumes++ },
                    probe = { currentAvailability },
                )

            // Initial deferred foreground check with Indeterminate fails closed and shows the unlock prompt.
            lock.onAppForegrounded(nowMillis = 100_000L)
            testScheduler.runCurrent()
            assertFalse(lock.evaluationPending)
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertTrue(lock.promptRequestId > 0L)
            assertEquals(0, deferredResumes)
            assertEquals(0, foregroundResumes)

            // Subsequent refreshCredentialAvailability returning Indeterminate must not clear the lock.
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertEquals(0, deferredResumes)
            assertEquals(0, foregroundResumes)

            // Only ConfirmedUnavailable clears the lock and resumes both deferred and foreground work.
            currentAvailability = AppLockCredentialAvailability.ConfirmedUnavailable
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertFalse(lock.credentialAvailable)
            assertFalse(lock.screenVisible)
            assertEquals(1, deferredResumes)
            assertEquals(1, foregroundResumes)
        }

    /** Returning to foreground after ConfirmedUnavailable covers synchronously before the off-main probe completes. */
    @Test
    fun foregroundReturnAfterConfirmedUnavailableCoversSynchronouslyBeforeProbeRuns() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var inForeground = true
            var currentAvailability = AppLockCredentialAvailability.ConfirmedUnavailable
            val lock =
                controller(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { inForeground },
                    probe = { currentAvailability },
                )
            lock.onAppForegrounded(nowMillis = 100_000L)
            testScheduler.runCurrent()
            assertFalse(lock.credentialAvailable)
            assertFalse(lock.screenVisible)

            // Background with no credential enrolled, then re-enroll a PIN before returning to foreground.
            inForeground = false
            lock.onAppBackgrounded(nowMillis = 101_000L, nowElapsedRealtime = 1_000L)
            testScheduler.runCurrent()
            currentAvailability = AppLockCredentialAvailability.Available

            // onAppForegrounded must cover immediately before the off-main probe executes.
            inForeground = true
            lock.onAppForegrounded(nowMillis = 102_000L)
            assertTrue("screen must cover synchronously before off-main probe runs", lock.screenVisible)
            assertTrue(lock.evaluationPending)

            testScheduler.runCurrent()
            assertFalse(lock.evaluationPending)
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertTrue(lock.promptRequestId > 0L)
        }

    /** Recovering from ConfirmedUnavailable through Indeterminate engages the lock at the Indeterminate step. */
    @Test
    fun confirmedUnavailableToIndeterminateToAvailableEngagesLockAtIndeterminate() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var currentAvailability = AppLockCredentialAvailability.ConfirmedUnavailable
            val lock =
                controller(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    inForeground = { true },
                    probe = { currentAvailability },
                )
            lock.onAppForegrounded(nowMillis = 100_000L)
            testScheduler.runCurrent()
            assertFalse(lock.credentialAvailable)
            assertFalse(lock.screenVisible)

            // Transitioning to Indeterminate while foregrounded must fail closed and engage the lock immediately.
            currentAvailability = AppLockCredentialAvailability.Indeterminate
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertTrue(lock.promptRequestId > 0L)

            // Subsequent Available keeps the lock engaged without dropping it.
            currentAvailability = AppLockCredentialAvailability.Available
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
        }

    /** Credential refresh runs off-main, cancels superseded probes, and drops stale ConfirmedUnavailable results. */
    @Test
    fun credentialRefreshRunsOffMainAndRejectsStaleResults() =
        runTest {
            val mainDispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(mainDispatcher)
            val callerThread = Thread.currentThread()
            val probeThreads = CopyOnWriteArrayList<Thread>()
            val firstProbeStarted = CountDownLatch(1)
            val releaseFirstProbe = CountDownLatch(1)
            val firstProbeFinished = CountDownLatch(1)
            val secondProbeFinished = CountDownLatch(1)
            val probeCalls = AtomicInteger(0)
            val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
            val scope = TestScope(mainDispatcher)
            try {
                val lock =
                    controller(
                        scope = scope,
                        persistenceDispatcher = io,
                        initialRequired = true,
                        probe = {
                            probeThreads += Thread.currentThread()
                            if (probeCalls.incrementAndGet() == 1) {
                                firstProbeStarted.countDown()
                                assertTrue(releaseFirstProbe.await(5, TimeUnit.SECONDS))
                                firstProbeFinished.countDown()
                                AppLockCredentialAvailability.ConfirmedUnavailable
                            } else {
                                secondProbeFinished.countDown()
                                AppLockCredentialAvailability.Available
                            }
                        },
                    )
                lock.requestUnlock()
                assertTrue(lock.screenVisible)
                testScheduler.runCurrent()
                assertTrue(firstProbeStarted.await(5, TimeUnit.SECONDS))

                // Start a newer refresh while the stale ConfirmedUnavailable probe is blocked off-main.
                lock.refreshCredentialAvailability()
                testScheduler.runCurrent()
                assertTrue(secondProbeFinished.await(5, TimeUnit.SECONDS))
                releaseFirstProbe.countDown()
                assertTrue(firstProbeFinished.await(5, TimeUnit.SECONDS))
                scope.coroutineContext[Job]!!
                    .children
                    .toList()
                    .joinAll()
                testScheduler.runCurrent()

                assertEquals(2, probeThreads.size)
                probeThreads.forEach { assertNotEquals(callerThread, it) }
                assertTrue("newer Available probe must win over stale ConfirmedUnavailable", lock.credentialAvailable)
                assertTrue("stale ConfirmedUnavailable must not clear the lock", lock.screenVisible)
            } finally {
                releaseFirstProbe.countDown()
                scope.cancel()
                io.close()
                Dispatchers.resetMain()
            }
        }

    /** Overlapping deferForegroundDecision and refreshCredentialAvailability keeps the cover and drops stale probes. */
    @Test
    fun overlappingDeferredForegroundAndRefreshRejectsStaleProbeAndKeepsCover() =
        runTest {
            val mainDispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(mainDispatcher)
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val firstFinished = CountDownLatch(1)
            val secondFinished = CountDownLatch(1)
            val probeCalls = AtomicInteger(0)
            val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
            val scope = TestScope(mainDispatcher)
            try {
                val lock =
                    controller(
                        scope = scope,
                        persistenceDispatcher = io,
                        initialRequired = true,
                        inForeground = { true },
                        probe = {
                            if (probeCalls.incrementAndGet() == 1) {
                                firstStarted.countDown()
                                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                                firstFinished.countDown()
                                AppLockCredentialAvailability.ConfirmedUnavailable
                            } else {
                                secondFinished.countDown()
                                AppLockCredentialAvailability.Available
                            }
                        },
                    )
                lock.onAppForegrounded(nowMillis = 100_000L)
                testScheduler.runCurrent()
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
                assertTrue(lock.evaluationPending)
                assertTrue(lock.screenVisible)

                // Supersede the blocked foreground probe with refreshCredentialAvailability; cover stays active.
                lock.refreshCredentialAvailability()
                assertTrue(lock.evaluationPending)
                assertTrue(lock.screenVisible)
                testScheduler.runCurrent()
                assertTrue(secondFinished.await(5, TimeUnit.SECONDS))

                releaseFirst.countDown()
                assertTrue(firstFinished.await(5, TimeUnit.SECONDS))
                scope.coroutineContext[Job]!!
                    .children
                    .toList()
                    .joinAll()
                testScheduler.runCurrent()

                assertFalse(lock.evaluationPending)
                assertTrue(lock.credentialAvailable)
                assertTrue(lock.screenVisible)
                assertTrue(lock.promptRequestId > 0L)
            } finally {
                releaseFirst.countDown()
                scope.cancel()
                io.close()
                Dispatchers.resetMain()
            }
        }

    /** Overlapping updateRequired(true) and refreshCredentialAvailability drops the stale probe and finishes enable. */
    @Test
    fun overlappingEnableAndRefreshDropsStaleProbeAndCompletesEnable() =
        runTest {
            val mainDispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(mainDispatcher)
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val firstFinished = CountDownLatch(1)
            val secondFinished = CountDownLatch(1)
            val probeCalls = AtomicInteger(0)
            val io = Executors.newFixedThreadPool(2).asCoroutineDispatcher()
            val scope = TestScope(mainDispatcher)
            try {
                val lock =
                    controller(
                        scope = scope,
                        persistenceDispatcher = io,
                        initialRequired = false,
                        probe = {
                            if (probeCalls.incrementAndGet() == 1) {
                                firstStarted.countDown()
                                assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                                firstFinished.countDown()
                                AppLockCredentialAvailability.ConfirmedUnavailable
                            } else {
                                secondFinished.countDown()
                                AppLockCredentialAvailability.Available
                            }
                        },
                    )
                lock.updateRequired(true)
                testScheduler.runCurrent()
                assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

                // Supersede the slow enable probe; the newer Available probe must win and finish enabling.
                lock.refreshCredentialAvailability()
                testScheduler.runCurrent()
                assertTrue(secondFinished.await(5, TimeUnit.SECONDS))
                releaseFirst.countDown()
                assertTrue(firstFinished.await(5, TimeUnit.SECONDS))
                scope.coroutineContext[Job]!!
                    .children
                    .toList()
                    .joinAll()
                testScheduler.runCurrent()

                assertTrue(lock.required)
                assertTrue(lock.credentialAvailable)
                assertTrue(lock.screenVisible)
            } finally {
                releaseFirst.countDown()
                scope.cancel()
                io.close()
                Dispatchers.resetMain()
            }
        }

    /** Completing unlock cancels an older in-flight refresh so a stale ConfirmedUnavailable result is ignored. */
    @Test
    fun markUnlockSucceededRejectsStaleInFlightRefresh() =
        runTest {
            val mainDispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(mainDispatcher)
            val probeStarted = CountDownLatch(1)
            val releaseProbe = CountDownLatch(1)
            val probeFinished = CountDownLatch(1)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val scope = TestScope(mainDispatcher)
            try {
                val lock =
                    controller(
                        scope = scope,
                        persistenceDispatcher = io,
                        initialRequired = true,
                        probe = {
                            probeStarted.countDown()
                            assertTrue(releaseProbe.await(5, TimeUnit.SECONDS))
                            probeFinished.countDown()
                            AppLockCredentialAvailability.ConfirmedUnavailable
                        },
                    )
                lock.requestUnlock()
                testScheduler.runCurrent()
                assertTrue(probeStarted.await(5, TimeUnit.SECONDS))

                lock.markUnlockSucceeded(nowMillis = 10_000L, dismissRetainedVisibleConversation = false)
                releaseProbe.countDown()
                assertTrue(probeFinished.await(5, TimeUnit.SECONDS))
                scope.coroutineContext[Job]!!
                    .children
                    .toList()
                    .joinAll()
                testScheduler.runCurrent()

                assertTrue(lock.credentialAvailable)
                assertFalse(lock.screenVisible)
            } finally {
                releaseProbe.countDown()
                scope.cancel()
                io.close()
                Dispatchers.resetMain()
            }
        }

    /** updateRequired(true) probes off-main, refuses unconfirmed credentials, and stays idempotent when enabled. */
    @Test
    fun updateRequiredProbesOffMainCancelsOnDisableAndIsIdempotentWhenEnabled() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var currentAvailability = AppLockCredentialAvailability.Indeterminate
            val notices = mutableListOf<Int>()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val prefs = context.getSharedPreferences("app-lock-fail-closed-idempotent", Context.MODE_PRIVATE)
            prefs.edit().clear().commit()
            val lock =
                controller(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = false,
                    prefs = prefs,
                    presentNotice = { notices += it },
                    probe = { currentAvailability },
                )

            // Indeterminate cannot turn App Lock on (avoids locking out without confirmed credentials).
            lock.updateRequired(true)
            testScheduler.runCurrent()
            assertFalse(lock.required)
            assertFalse(lock.screenVisible)
            assertEquals(listOf(R.string.toast_app_lock_screen_lock_required), notices)

            // ConfirmedUnavailable also refuses enabling.
            currentAvailability = AppLockCredentialAvailability.ConfirmedUnavailable
            lock.updateRequired(true)
            testScheduler.runCurrent()
            assertFalse(lock.required)
            assertFalse(lock.credentialAvailable)
            assertEquals(2, notices.size)

            // Disabling while an enable probe is still queued cancels the enable request.
            currentAvailability = AppLockCredentialAvailability.Available
            lock.updateRequired(true)
            lock.updateRequired(false)
            testScheduler.runCurrent()
            assertFalse(lock.required)
            assertFalse(lock.screenVisible)

            // Confirmed Available enables App Lock and presents the unlock screen.
            lock.updateRequired(true)
            testScheduler.runCurrent()
            assertTrue(lock.required)
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertTrue(prefs.getBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, false))

            // Repeated updateRequired(true) while already enabled with Indeterminate stays enabled and locked.
            currentAvailability = AppLockCredentialAvailability.Indeterminate
            lock.updateRequired(true)
            testScheduler.runCurrent()
            assertTrue(lock.required)
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertTrue(prefs.getBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, false))
            assertEquals(2, notices.size)
        }

    /** Rolling the wall clock backwards during deferred foreground IO expires grace and keeps the lock engaged. */
    @Test
    fun wallClockRollbackDuringDeferredEvaluationExpiresGrace() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var nowWall = 105_000L
            var nowElapsed = 5_000L
            var currentAvailability = AppLockCredentialAvailability.Available
            val lock =
                controller(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
                    elapsedRealtime = { nowElapsed },
                    currentTimeMillis = { nowWall },
                    probe = {
                        // Simulate wall clock rolled back behind the 100_000L unlock baseline while IO runs.
                        nowWall = 50_000L
                        currentAvailability
                    },
                )
            // Seed an in-grace baseline at wall=100_000L, elapsed=1_000L, then trigger deferred foreground check.
            lock.markUnlockSucceeded(
                nowMillis = 100_000L,
                dismissRetainedVisibleConversation = false,
                nowElapsedRealtime = 1_000L,
            )
            currentAvailability = AppLockCredentialAvailability.ConfirmedUnavailable
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertFalse(lock.credentialAvailable)

            currentAvailability = AppLockCredentialAvailability.Available
            nowWall = 105_000L
            nowElapsed = 5_000L
            lock.onAppForegrounded(nowMillis = 105_000L)
            assertTrue(lock.evaluationPending)
            testScheduler.runCurrent()

            assertFalse(lock.evaluationPending)
            assertTrue("wall-clock rollback during IO must expire grace", lock.screenVisible)
            assertTrue(lock.promptRequestId > 0L)
        }

    private fun controller(
        scope: TestScope,
        persistenceDispatcher: CoroutineDispatcher,
        initialRequired: Boolean,
        prefs: android.content.SharedPreferences? = null,
        inForeground: () -> Boolean = { true },
        presentNotice: (Int) -> Unit = {},
        resumeForegroundWork: () -> Unit = {},
        resumeDeferredWork: () -> Unit = {},
        elapsedRealtime: () -> Long = { 10_000L },
        currentTimeMillis: () -> Long = System::currentTimeMillis,
        probe: () -> AppLockCredentialAvailability,
    ): AppLockController {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val targetPrefs =
            prefs ?: context.getSharedPreferences("app-lock-fail-closed-test", Context.MODE_PRIVATE).apply {
                edit().clear().commit()
            }
        targetPrefs
            .edit()
            .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, initialRequired)
            .putString(AppLockController.APP_LOCK_DELAY_KEY, AppLockDelay.FiveMinutes.preferenceValue)
            .commit()
        return AppLockController(
            context = context,
            preferences = targetPrefs,
            scope = scope,
            persistSetting = { block -> targetPrefs.edit().apply(block).commit() },
            timestampWrite = {},
            persistenceDispatcher = persistenceDispatcher,
            appInForeground = inForeground,
            stopSpeaking = {},
            presentNotice = presentNotice,
            resumeForegroundWork = resumeForegroundWork,
            resumeDeferredWork = resumeDeferredWork,
            onUnlockSucceeded = {},
            onScreenShown = {},
            elapsedRealtime = elapsedRealtime,
            currentTimeMillis = currentTimeMillis,
            probeCredentialAvailability = probe,
        )
    }
}

@Implements(BiometricManager::class)
class ScriptedBiometricManagerShadow : ShadowBiometricManager() {
    @Implementation
    override fun canAuthenticate(authenticators: Int): Int = overrideStatus ?: super.canAuthenticate(authenticators)

    companion object {
        var overrideStatus: Int? = null
    }
}
