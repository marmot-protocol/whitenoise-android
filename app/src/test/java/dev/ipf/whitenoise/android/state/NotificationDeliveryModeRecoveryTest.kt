package dev.ipf.whitenoise.android.state

import android.Manifest
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Suppress("LargeClass") // One fixture-backed suite covers the complete two-transport settlement state machine.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class NotificationDeliveryModeRecoveryTest : NotificationDeliveryModeTestBase() {
    /** A no-account bootstrap suspended in its real readiness read cannot clear a newer accepted owner. */
    @Test
    fun delayedNoAccountBootstrapPreservesNewerOwner() =
        runBlocking {
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val once = AtomicBoolean(false)
            val created = account("new-owner")
            val nativeAccounts = mutableListOf<AccountSummaryFfi>()
            lateinit var fixture: NotificationBootstrapTestFixture
            fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = nativeAccounts,
                    onCreateIdentity = { created.also { nativeAccounts += it } },
                    onUsageDiagnosticsRead = {
                        if (fixture.runtimeStartCalls.get() > 0 && once.compareAndSet(false, true)) {
                            reading.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                    },
                )
            val bootstrap = async { fixture.bootstrap() }
            try {
                withTimeout(5_000) { while (reading.count > 0) yield() }
                // Identity publication clears main-confined caches, so it runs on the main looper like the UI caller.
                fixture.runOnMainLooperPumping { fixture.appState.createIdentity() }
                release.countDown()
                bootstrap.await()
                assertEquals("new-owner", fixture.appState.activeAccountRef)
                assertEquals(AppPhase.Ready, fixture.appState.phase)
            } finally {
                release.countDown()
                bootstrap.cancelAndJoin()
                fixture.close()
            }
        }

    /** Explicit enabling cannot use an in-memory clear whose durable commit failed. */
    @Test
    fun explicitEnableRequiresDurableDisableMarkerClear() = assertFailedDisableClearBlocksPositiveWriter(fcm = false)

    /** FCM cutover observes the same failed-clear fence before positive native settings or registration. */
    @Test
    fun fcmEnableRequiresDurableDisableMarkerClear() = assertFailedDisableClearBlocksPositiveWriter(fcm = true)

    private fun assertFailedDisableClearBlocksPositiveWriter(fcm: Boolean) =
        runBlocking {
            val positive = AtomicInteger(0)
            fixture(
                platform = RecordingNativePushFallbackPlatform(context),
                nativeEnabled = false,
                fcmAvailable = true,
                onSetNative = { account, enabled ->
                    if (enabled) positive.incrementAndGet()
                    settings(account, nativeEnabled = enabled)
                },
            ).use { fixture ->
                fixture.bootstrap()
                val backing = context.getSharedPreferences("failed-disable-clear-$fcm", Context.MODE_PRIVATE)
                backing.edit().clear().commit()
                val seed = PushTokenStore(backing)
                assertTrue(seed.recordPendingDisable(ACCOUNT_A))
                assertTrue(seed.recordPendingDisable(ACCOUNT_B))
                val failClear = AtomicBoolean(true)
                val store =
                    PushTokenStore(
                        object : android.content.SharedPreferences by backing {
                            override fun edit(): android.content.SharedPreferences.Editor {
                                val editor = backing.edit()
                                var clearsA = false
                                return object : android.content.SharedPreferences.Editor by editor {
                                    override fun putStringSet(
                                        key: String?,
                                        values: MutableSet<String>?,
                                    ): android.content.SharedPreferences.Editor =
                                        apply {
                                            if (key == dev.ipf.whitenoise.android.notifications.KEY_PENDING_DISABLES) {
                                                clearsA = values?.contains(ACCOUNT_A) == false
                                            }
                                            editor.putStringSet(key, values)
                                        }

                                    override fun commit(): Boolean {
                                        val committed = editor.commit()
                                        return if (clearsA && failClear.compareAndSet(true, false)) false else committed
                                    }
                                }
                            }
                        },
                    )
                fixture.replacePushTokenStore(store)
                positive.set(0)
                fixture.upsertedPushRegistrations.clear()
                val enabled =
                    fixture.runWithMainLooperPumping {
                        if (fcm) {
                            fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                        } else {
                            fixture.appState.setNativePushEnabled(true)
                        }
                    }
                assertFalse(enabled)
                assertEquals(0, positive.get())
                assertTrue(fixture.upsertedPushRegistrations.isEmpty())
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), store.pendingDisables())
            }
        }

    /** A rejected service request restores both durable and projected persistent state. */
    @Test
    fun rejectedLocalSelectionRestoresPreviousPreference() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context, startResults = ArrayDeque(listOf(false)))
            fixture(platform = platform, nativeEnabled = false).use { fixture ->
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                assertFalse(fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local))
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.appState.backgroundConnectionEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals(1, platform.stops.get())
            }
        }

    /** Cancelling an unacknowledged Local request restores the previous durable choice. */
    @Test
    fun cancelledLocalSelectionRestoresPreviousPreference() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform = platform, nativeEnabled = false).use { fixture ->
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                result.cancelAndJoin()
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.appState.backgroundConnectionEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals(1, platform.stops.get())
            }
        }

    /** Cancellation delivered after native disable keeps the acknowledged Local transport durable. */
    @Test
    fun cancelledLocalCutoverCannotDisableBothTransports() =
        runBlocking {
            val disabling = CountDownLatch(1)
            val releaseDisable = CountDownLatch(1)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    onSetNative = { accountRef, enabled ->
                        if (!enabled) {
                            disabling.countDown()
                            check(releaseDisable.await(10, TimeUnit.SECONDS))
                        }
                        settings(accountRef, nativeEnabled = enabled)
                    },
                )
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) { while (disabling.count > 0L) yield() }
                }
                result.cancel()
                releaseDisable.countDown()
                fixture.runWithMainLooperPumping { result.join().also { acknowledgement.join() } }
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertEquals(0, platform.stops.get())
            } finally {
                releaseDisable.countDown()
                fixture.close()
            }
        }

    /** Cancellation during registration cleanup cannot stop Local after native disable committed. */
    @Test
    fun cancelledLocalCleanupKeepsAcknowledgedTransport() =
        runBlocking {
            val cleanupStarted = CountDownLatch(1)
            val releaseCleanup = CountDownLatch(1)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    onClear = {
                        cleanupStarted.countDown()
                        check(releaseCleanup.await(10, TimeUnit.SECONDS))
                        completedPushRegistrationClear()
                    },
                )
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) { while (cleanupStarted.count > 0L) yield() }
                }
                result.cancel()
                releaseCleanup.countDown()
                fixture.runWithMainLooperPumping { result.join().also { acknowledgement.join() } }
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(0, platform.stops.get())
            } finally {
                releaseCleanup.countDown()
                fixture.close()
            }
        }

    /** A second-account setup failure retains Local after the first account's native disable. */
    @Test
    fun partialMultiAccountFailureKeepsAcknowledgedLocalTransport() =
        runBlocking {
            val clearCalls = AtomicInteger()
            val platform =
                RecordingNativePushFallbackPlatform(
                    context = context,
                    beforeClear = {
                        if (clearCalls.incrementAndGet() == 2) throw IOException("second cleanup unavailable")
                    },
                )
            fixture(
                platform = platform,
                nativeEnabled = false,
                accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
            ).use { fixture ->
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")
                assertFalse(fixture.runWithMainLooperPumping { result.await().also { acknowledgement.join() } })
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(0, platform.stops.get())
            }
        }

    /** Cold foreground migration establishes a real owner when rendering is on but no transport is configured. */
    @Test
    fun coldForegroundRepairsLegacyRenderingOnWithoutTransport() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.appState.setAppInForeground(true)
                fixture.bootstrap()
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) {
                        while (!fixture.appState.backgroundConnectionEnabled) yield()
                    }
                }
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Cold foreground migration establishes Local without undoing an explicit rendering opt-out. */
    @Test
    fun coldForegroundPreservesLegacyAllOffRendering() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                )
            try {
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, localEnabled = false, nativeEnabled = false))
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, localEnabled = false, nativeEnabled = false))
                fixture.appState.setAppInForeground(true)
                fixture.bootstrap()
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).localNotificationsEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** A cold foreground edge before bootstrap preserves disabled rendering during activation. */
    @Test
    fun foregroundBeforeBootstrapPreservesRenderingOptOut() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = true)
            try {
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, localEnabled = false, nativeEnabled = true))
                fixture.appState.setAppInForeground(true)
                fixture.bootstrap()
                assertFalse(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) {
                        while (!fixture.appState.backgroundConnectionEnabled) yield()
                    }
                }
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** A foreground edge during the startup account read cannot replace that read and strand onboarding. */
    @Test
    fun foregroundDuringStartupAccountReadRestoresTheSignedInAccount() =
        runBlocking {
            val startupRead = CountDownLatch(1)
            val startupReadMayFinish = CountDownLatch(1)
            val overlappingRead = CountDownLatch(1)
            val overlappingReadMayFinish = CountDownLatch(1)
            val reads = AtomicInteger(0)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A)),
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(context),
                    pushServerConfigProvider = { CONFIG },
                    onListAccountsAfterStart = {
                        if (reads.incrementAndGet() == 1) {
                            startupRead.countDown()
                            check(startupReadMayFinish.await(5, TimeUnit.SECONDS))
                        } else if (startupReadMayFinish.count > 0L) {
                            // Only a read that overlaps startup's is held, so it cannot publish first.
                            overlappingRead.countDown()
                            check(overlappingReadMayFinish.await(5, TimeUnit.SECONDS))
                        }
                    },
                )
            val bootstrap = async { fixture.bootstrap() }
            try {
                withTimeout(5_000) { while (startupRead.count > 0) yield() }
                fixture.runOnMainLooperPumping { fixture.appState.setAppInForeground(true) }
                // The foreground sync has either finished or started its own account read.
                val sync = fixture.appState.notificationDelivery.nativePushSyncMutex
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000) { while (sync.isLocked && overlappingRead.count > 0) yield() }
                }
                startupReadMayFinish.countDown()
                bootstrap.await()
                assertEquals(AppPhase.Ready, fixture.appState.phase)
                assertEquals(ACCOUNT_A, fixture.appState.activeAccountRef)
            } finally {
                startupReadMayFinish.countDown()
                overlappingReadMayFinish.countDown()
                bootstrap.cancelAndJoin()
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Foreground capability fallback keeps a disabled rendering preference unchanged. */
    @Test
    fun foregroundReconciliationPreservesRenderingOptOut() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = true)
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, localEnabled = false, nativeEnabled = true))
                fixture.appState.refreshLocalNotificationSettings()
                fixture.appState.setAppInForeground(true)
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                assertFalse(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Same-account activation does not turn local notifications back on. */
    @Test
    fun sameAccountActivationPreservesRenderingOptOut() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform = platform, nativeEnabled = false).use { fixture ->
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, localEnabled = false, nativeEnabled = false))
                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_A) })
                assertFalse(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
            }
        }

    /** Choosing a delivery mode explicitly opts the account back into visible notifications. */
    @Test
    fun explicitModeSelectionEnablesRenderingAfterOptOut() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(
                platform = platform,
                nativeEnabled = false,
                initialLocalEnabled = false,
                fcmAvailable = true,
            ).use { fixture ->
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                assertTrue(fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm))
                assertTrue(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals(listOf(ACCOUNT_A), fixture.upsertedPushRegistrations)
            }
        }

    /** Foreground permission loss drains required cleanup without registration or capability fallback. */
    @Test
    fun foregroundPermissionLossPausesTransportAndRetainsMode() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                fixture.appState.refreshLocalNotificationSettings()
                PushTokenStore.create(context).recordPendingClear(ACCOUNT_A)
                shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                fixture.appState.setAppInForeground(true)
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) {
                        while (fixture.clearedPushRegistrations.isEmpty()) yield()
                    }
                }
                assertFalse(fixture.appState.localNotificationPermissionGranted)
                assertTrue(platform.starts.isEmpty())
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals(listOf(ACCOUNT_A), fixture.clearedPushRegistrations)
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Losing notification permission stops a running Keep connected but keeps the person's choice (#6381). */
    @Test
    fun foregroundPermissionLossStopsKeepConnectedAndKeepsTheChoice() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform = platform, nativeEnabled = false)
            try {
                fixture.bootstrap()
                shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                fixture.appState.setAppInForeground(true)
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) {
                        while (platform.stops.get() == 0) yield()
                    }
                }
                assertFalse(fixture.appState.localNotificationPermissionGranted)
                assertEquals("permission loss stops the kept connection once", 1, platform.stops.get())
                assertTrue("the choice stays for notifications to return", fixture.appState.backgroundConnectionEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(platform.starts.isEmpty())
            } finally {
                fixture.appState.setAppInForeground(false)
                fixture.close()
            }
        }

    /** Permission restoration does not override an account's disabled rendering preference. */
    @Test
    fun activationPermissionRegrantPreservesRenderingOptOut() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform = platform, nativeEnabled = false).use { fixture ->
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, localEnabled = false, nativeEnabled = true))
                shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_A) })
                assertFalse(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(platform.starts.isEmpty())
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
                shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_A) })
                assertFalse(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) {
                        while (fixture.notificationSettings(ACCOUNT_A).nativePushEnabled) yield()
                    }
                }
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
            }
        }

    /** Device Local mode disables native delivery for the active and background accounts. */
    @Test
    fun localSelectionReconcilesEverySignedInAccount() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                )
            var transition: Job? = null
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                transition = result
                awaitStart(fixture, platform)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")
                assertTrue(
                    fixture.runWithMainLooperPumping {
                        result.await().also { acknowledgement.join() }
                    },
                )
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), fixture.clearedPushRegistrations.toSet())
            } finally {
                transition?.cancelAndJoin()
                fixture.close()
            }
        }

    /** A per-account disable failure keeps persistent delivery running and reports incomplete. */
    @Test
    fun partialLocalCutoverKeepsPersistentDeliveryEstablished() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(
                platform = platform,
                nativeEnabled = false,
                accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                onSetNative = { accountRef, enabled ->
                    settings(accountRef, nativeEnabled = if (accountRef == ACCOUNT_B && !enabled) true else enabled)
                },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")
                assertFalse(
                    fixture.runWithMainLooperPumping {
                        result.await().also { acknowledgement.join() }
                    },
                )
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
            }
        }

    /** An absent foreground service already satisfies the stopped-state boundary. */
    @Test
    fun stoppingAnAbsentServiceSucceeds() {
        assertTrue(NotificationStreamForegroundService.stop(context))
        assertTrue(NotificationStreamForegroundService.stop(context))
    }
}
