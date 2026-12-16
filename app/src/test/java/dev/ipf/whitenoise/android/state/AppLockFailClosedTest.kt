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
import kotlinx.coroutines.test.runCurrent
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

    /** Transient biometric errors and active PIN keyguard must never report unavailable or bypass device-link auth. */
    @Test
    fun transientBiometricStatusesAndSecureKeyguardFailClosed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val keyguard = Shadow.extract<ShadowKeyguardManager>(context.getSystemService(KeyguardManager::class.java))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()

        val transientStatuses =
            listOf(
                AndroidxBiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                AndroidxBiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
                AndroidxBiometricManager.BIOMETRIC_STATUS_UNKNOWN,
            )
        for (status in transientStatuses) {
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
            AndroidxBiometricManager.BIOMETRIC_ERROR_UNSUPPORTED,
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

                override fun getSystemService(name: String): Any? =
                    if (name == Context.KEYGUARD_SERVICE) {
                        throw SecurityException("unreadable")
                    } else {
                        super.getSystemService(name)
                    }
            }
        assertEquals(
            AppLockCredentialAvailability.Indeterminate,
            probeAppLockCredentialAvailability(throwingKeyguardContext),
        )
        assertTrue(isAppLockCredentialAvailable(throwingKeyguardContext))
    }

    /** Indeterminate probes keep an active lock engaged; only ConfirmedUnavailable clears the lock. */
    @Test
    fun transientProbeKeepsLockEngagedWhileConfirmedUnavailableClearsLock() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var currentAvailability = AppLockCredentialAvailability.Indeterminate
            var deferredResumes = 0
            val lock =
                controller(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = true,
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

            // Subsequent refreshCredentialAvailability returning Indeterminate must not clear the lock.
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertEquals(0, deferredResumes)

            // Only ConfirmedUnavailable clears the lock and resumes deferred work.
            currentAvailability = AppLockCredentialAvailability.ConfirmedUnavailable
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertFalse(lock.credentialAvailable)
            assertFalse(lock.screenVisible)
            assertEquals(1, deferredResumes)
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

    /** updateRequired(true) probes off-main, refuses unconfirmed credentials, and cancels on updateRequired(false). */
    @Test
    fun updateRequiredProbesOffMainRefusesUnconfirmedAndCancelsOnDisable() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var currentAvailability = AppLockCredentialAvailability.Indeterminate
            val notices = mutableListOf<Int>()
            val lock =
                controller(
                    scope = TestScope(dispatcher),
                    persistenceDispatcher = dispatcher,
                    initialRequired = false,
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
        }

    /** Re-enrolling a credential while App Lock is required and foregrounded re-engages the lock. */
    @Test
    fun credentialRecoveryInForegroundReevaluatesLock() =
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

            currentAvailability = AppLockCredentialAvailability.Available
            lock.refreshCredentialAvailability()
            testScheduler.runCurrent()
            assertTrue(lock.credentialAvailable)
            assertTrue(lock.screenVisible)
            assertTrue(lock.promptRequestId > 0L)
        }

    private fun controller(
        scope: TestScope,
        persistenceDispatcher: CoroutineDispatcher,
        initialRequired: Boolean,
        inForeground: () -> Boolean = { true },
        presentNotice: (Int) -> Unit = {},
        resumeDeferredWork: () -> Unit = {},
        probe: () -> AppLockCredentialAvailability,
    ): AppLockController {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("app-lock-fail-closed-test", Context.MODE_PRIVATE)
        prefs
            .edit()
            .clear()
            .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, initialRequired)
            .putString(AppLockController.APP_LOCK_DELAY_KEY, AppLockDelay.FiveMinutes.preferenceValue)
            .commit()
        return AppLockController(
            context = context,
            preferences = prefs,
            scope = scope,
            persistSetting = { block -> prefs.edit().apply(block).commit() },
            timestampWrite = {},
            persistenceDispatcher = persistenceDispatcher,
            appInForeground = inForeground,
            stopSpeaking = {},
            presentNotice = presentNotice,
            resumeForegroundWork = {},
            resumeDeferredWork = resumeDeferredWork,
            onUnlockSucceeded = {},
            onScreenShown = {},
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
