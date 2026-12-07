package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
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
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** FCM selection, cutover and account-activation settlement of the delivery mode. */
@Suppress("LargeClass") // One fixture-backed suite covers the complete two-transport settlement state machine.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
internal class NotificationDeliveryModeFcmSelectionTest : NotificationDeliveryModeTestBase() {
    /** Cold native selection registers every relevant account before the global service cutover. */
    @Test
    fun coldFcmSelectionRegistersAllAccountsAndStopsPersistentDelivery() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fcmFixture(platform)
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")

                assertTrue(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), fixture.upsertedPushRegistrations.toSet())
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(1, platform.stops.get())
            } finally {
                fixture.close()
            }
        }

    /** Slow per-account registration overlaps only within the fixed batch and never stops Local early. */
    @Test
    fun fcmRegistrationIsBoundedAndKeepsLocalUntilEveryAccountIsReady() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val threeStarted = CountDownLatch(3)
            val release = CountDownLatch(1)
            val active = AtomicInteger()
            val maximum = AtomicInteger()
            val started = AtomicInteger()
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts =
                        listOf(account(ACCOUNT_A), account(ACCOUNT_B), account("account-c"), account("account-d")),
                    onUpsert = {
                        started.incrementAndGet()
                        maximum.accumulateAndGet(active.incrementAndGet()) { current, candidate ->
                            maxOf(current, candidate)
                        }
                        threeStarted.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        active.decrementAndGet()
                    },
                    fcmAvailable = true,
                )
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                withTimeout(5_000L) { while (threeStarted.count > 0L) yield() }

                assertEquals(3, started.get())
                assertEquals(3, maximum.get())
                assertEquals(0, platform.stops.get())
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))

                release.countDown()
                assertTrue(fixture.runWithMainLooperPumping { result.await() })
                assertEquals(4, started.get())
                assertEquals(3, maximum.get())
                assertEquals(1, platform.stops.get())
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** A failed concurrent registration restores changed accounts without dropping Local delivery. */
    @Test
    fun concurrentFcmRegistrationFailureKeepsLocalDelivery() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fcmFixture(platform) { account ->
                    if (account == ACCOUNT_B) error("registration failed")
                }
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")

                assertFalse(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(0, platform.stops.get())
            } finally {
                fixture.close()
            }
        }

    /** Reselecting an already-native mode still treats an absent service as a settled success. */
    @Test
    fun fcmReselectionSucceedsWhenPersistentServiceIsAlreadyAbsent() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fcmFixture(platform)
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                PushTokenStore.create(context).setToken("test-token")

                assertTrue(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )

                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(1, platform.stops.get())
            } finally {
                fixture.close()
            }
        }

    /** Cancellation during registration restores native settings and retains persistent delivery. */
    @Test
    fun cancelledFcmSelectionRetainsThePreviousTransport() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val upsertStarted = CountDownLatch(1)
            val releaseUpsert = CountDownLatch(1)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fcmFixture(platform) {
                    upsertStarted.countDown()
                    releaseUpsert.await()
                }
            var transition: Job? = null
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                transition = result
                withTimeout(2_000L) { while (upsertStarted.count > 0L) yield() }

                result.cancel()
                releaseUpsert.countDown()
                result.cancelAndJoin()

                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals(0, platform.stops.get())
            } finally {
                releaseUpsert.countDown()
                transition?.cancelAndJoin()
                fixture.close()
            }
        }

    /** Cancellation after the false preference commit restores durable persistent ownership before native rollback. */
    @Test
    fun cancelledFcmCutoverRestoresDurablePersistentPreference() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val committed = CountDownLatch(1)
            val releaseCommit = CountDownLatch(1)
            val recording = RecordingNativePushFallbackPlatform(context)
            val platform =
                object : NativePushFallbackPlatform by recording {
                    override fun persistBackgroundConnectionEnabled(
                        enabled: Boolean,
                        isStillDesired: () -> Boolean,
                    ): Boolean {
                        val persisted = recording.persistBackgroundConnectionEnabled(enabled, isStillDesired)
                        if (!enabled) {
                            committed.countDown()
                            check(releaseCommit.await(10, TimeUnit.SECONDS))
                        }
                        return persisted
                    }
                }
            val fixture = fixture(platform = platform, nativeEnabled = false, fcmAvailable = true)
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                withTimeout(5_000L) { while (committed.count > 0L) yield() }

                result.cancel()
                releaseCommit.countDown()
                fixture.runWithMainLooperPumping { result.join() }

                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertEquals(0, recording.stops.get())
            } finally {
                releaseCommit.countDown()
                fixture.close()
            }
        }

    /** A stop-boundary failure re-establishes and acknowledges Local before native delivery is rolled back. */
    @Test
    fun failedFcmStopRestoresPersistentRuntimeBeforeNativeRollback() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val stopAttempted = CountDownLatch(1)
            val recording = RecordingNativePushFallbackPlatform(context)
            val platform =
                object : NativePushFallbackPlatform by recording {
                    override fun stopBackgroundConnection(): Boolean {
                        recording.stopBackgroundConnection()
                        stopAttempted.countDown()
                        throw IOException("stop result unavailable")
                    }
                }
            val fixture = fixture(platform = platform, nativeEnabled = false, fcmAvailable = true)
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                withTimeout(5_000L) { while (stopAttempted.count > 0L) yield() }
                awaitStart(fixture, recording)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(recording.starts.last())
                        ?: error("restored Local service acknowledgement was not accepted")

                assertFalse(fixture.runWithMainLooperPumping { result.await().also { acknowledgement.join() } })
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertEquals(1, recording.stops.get())
            } finally {
                fixture.close()
            }
        }

    /** Cancellation after service stop begins re-establishes Local before native delivery is rolled back. */
    @Test
    fun cancelledFcmStopRestoresPersistentRuntimeBeforeNativeRollback() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val stopStarted = CountDownLatch(1)
            val releaseStop = CountDownLatch(1)
            val recording = RecordingNativePushFallbackPlatform(context)
            val platform =
                object : NativePushFallbackPlatform by recording {
                    override fun stopBackgroundConnection(): Boolean {
                        recording.stopBackgroundConnection()
                        stopStarted.countDown()
                        check(releaseStop.await(10, TimeUnit.SECONDS))
                        return true
                    }
                }
            val fixture = fixture(platform = platform, nativeEnabled = false, fcmAvailable = true)
            var transition: Job? = null
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                transition = result
                withTimeout(5_000L) { while (stopStarted.count > 0L) yield() }

                result.cancel()
                releaseStop.countDown()
                awaitStart(fixture, recording)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(recording.starts.last())
                        ?: error("restored Local service acknowledgement was not accepted")
                fixture.runWithMainLooperPumping { result.join().also { acknowledgement.join() } }

                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(fixture.appState.backgroundConnectionEnabled)
                assertEquals(1, recording.stops.get())
            } finally {
                releaseStop.countDown()
                transition?.cancelAndJoin()
                fixture.close()
            }
        }

    /** Account activation preserves disabled rendering while settling Local asynchronously. */
    @Test
    fun accountActivationPreservesRenderingAndSettlesLocalMode() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                )
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, localEnabled = false, nativeEnabled = false))

                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_B) })
                assertFalse(fixture.notificationSettings(ACCOUNT_B).localNotificationsEnabled)
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) {
                        while (!fixture.appState.backgroundConnectionEnabled) yield()
                    }
                }

                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
            } finally {
                fixture.close()
            }
        }

    /** A real account switch reconciles device-wide Local even when active rendering already matches. */
    @Test
    fun accountActivationReconcilesNativeFlagWhenRenderingAlreadyEnabled() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                )
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(
                    settings(ACCOUNT_B, localEnabled = true, nativeEnabled = true),
                )

                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_B) })
                awaitStart(fixture, platform)
                fixture.acknowledgeNativePushFallbackRuntime(platform.starts.last())
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) {
                        while (fixture.notificationSettings(ACCOUNT_B).nativePushEnabled) yield()
                    }
                }

                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertTrue(fixture.notificationSettings(ACCOUNT_B).localNotificationsEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
            } finally {
                fixture.close()
            }
        }

    /** A superseding account-switch generation rejects an activation-owned Local reconciliation. */
    @Test
    fun accountSwitchSupersedesActivationModeReconciliation() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                )
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, localEnabled = false, nativeEnabled = true))
                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_B) })
                awaitStart(fixture, platform)

                assertFalse(
                    fixture.runOnMainLooperPumping {
                        fixture.appState.setActiveAccount(ACCOUNT_A, shouldActivate = { false })
                    },
                )
                fixture.rejectNativePushFallbackRuntime(platform.starts.last())
                fixture.runWithMainLooperPumping { yield() }

                assertFalse(fixture.notificationSettings(ACCOUNT_B).localNotificationsEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
            } finally {
                fixture.close()
            }
        }

    /** Activation under a settled native mode enables rendering and registers the newly active account. */
    @Test
    fun accountActivationAppliesSettledFcmMode() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                    fcmAvailable = true,
                )
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, localEnabled = true, nativeEnabled = false))
                PushTokenStore.create(context).setToken("test-token")

                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_B) })
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) {
                        while (
                            !fixture.notificationSettings(ACCOUNT_B).nativePushEnabled ||
                            !fixture.upsertedPushRegistrations.containsAll(listOf(ACCOUNT_A, ACCOUNT_B))
                        ) {
                            yield()
                        }
                    }
                }

                assertTrue(fixture.notificationSettings(ACCOUNT_B).localNotificationsEnabled)
                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), fixture.upsertedPushRegistrations.toSet())
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.close()
            }
        }

    /** Activation keeps the opted-out account disabled while registering another enabled account. */
    @Test
    fun activationPreservesOptOutUnderSettledFcmMode() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    initialLocalEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                    fcmAvailable = true,
                )
            try {
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                assertTrue(fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() })
                assertTrue(ACCOUNT_B in fixture.upsertedPushRegistrations)
                assertFalse(ACCOUNT_A in fixture.upsertedPushRegistrations)

                assertTrue(fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_A) })
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) {
                        while (fixture.appState.notificationDeliveryModeBusy) yield()
                    }
                }

                assertFalse(fixture.notificationSettings(ACCOUNT_A).localNotificationsEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(ACCOUNT_A in fixture.upsertedPushRegistrations)
                assertTrue(ACCOUNT_B in fixture.upsertedPushRegistrations)
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                fixture.close()
            }
        }

    /** A failed activation plan releases the busy flag after superseding a held selection. */
    @Test
    fun activationWithoutCutoverReleasesSupersededBusySelector() =
        runBlocking {
            val nativeWriteStarted = CountDownLatch(1)
            val releaseNativeWrite = CountDownLatch(1)
            val failBackgroundSettingsRead = AtomicBoolean(false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                    fcmAvailable = true,
                    onSetNative = { accountRef, enabled ->
                        if (enabled) {
                            nativeWriteStarted.countDown()
                            check(releaseNativeWrite.await(10, TimeUnit.SECONDS))
                        }
                        settings(accountRef, nativeEnabled = false)
                    },
                    onNotificationSettings = { accountRef ->
                        if (accountRef == ACCOUNT_B && failBackgroundSettingsRead.get()) {
                            throw IOException("background account settings unavailable")
                        }
                        settings(accountRef, nativeEnabled = false)
                    },
                )
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")

                val selection = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                withTimeout(2_000L) { while (nativeWriteStarted.count > 0L) yield() }
                failBackgroundSettingsRead.set(true)
                val selectionGeneration = notificationDeliveryModeGeneration(fixture.appState)
                val activation =
                    async { fixture.runOnMainLooperPumping { fixture.appState.setActiveAccount(ACCOUNT_A) } }
                withTimeout(5_000L) {
                    while (notificationDeliveryModeGeneration(fixture.appState) == selectionGeneration) yield()
                }
                releaseNativeWrite.countDown()

                assertFalse(fixture.runWithMainLooperPumping { selection.await() })
                assertTrue(fixture.runWithMainLooperPumping { activation.await() })
                assertFalse(fixture.appState.notificationDeliveryModeBusy)
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                releaseNativeWrite.countDown()
                fixture.close()
            }
        }

    /** An A-B-A switch generation invalidates held registration before global cutover. */
    @Test
    fun accountSwitchGenerationFencesHeldFcmSelection() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val upsertStarted = CountDownLatch(1)
            val releaseUpsert = CountDownLatch(1)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fcmFixture(platform) {
                    upsertStarted.countDown()
                    releaseUpsert.await()
                }
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                withTimeout(2_000L) { while (upsertStarted.count > 0L) yield() }

                assertFalse(
                    fixture.runOnMainLooperPumping {
                        fixture.appState.setActiveAccount(ACCOUNT_B, shouldActivate = { false })
                    },
                )
                assertFalse(
                    fixture.runOnMainLooperPumping {
                        fixture.appState.setActiveAccount(ACCOUNT_A, shouldActivate = { false })
                    },
                )
                releaseUpsert.countDown()

                assertFalse(result.await())
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(0, platform.stops.get())
            } finally {
                releaseUpsert.countDown()
                fixture.close()
            }
        }

    /** A rejected cutover drains token rotation recorded while the delivery mutex was busy. */
    @Test
    fun tokenRotationDuringRejectedLocalCutoverIsDrained() =
        runBlocking {
            val persistStarted = CountDownLatch(1)
            val releasePersist = CountDownLatch(1)
            val platform =
                RecordingNativePushFallbackPlatform(
                    context = context,
                    startResults = ArrayDeque(listOf(false)),
                    beforePersist = {
                        persistStarted.countDown()
                        check(releasePersist.await(10, TimeUnit.SECONDS))
                    },
                )
            var sdkToken = "old-token"
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = true,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                    fcmAvailable = true,
                    fcmTokenReader = { sdkToken },
                )
            val store = PushTokenStore.create(context)
            try {
                fixture.bootstrap()
                fixture.runWithMainLooperPumping {
                    withTimeout(2_000L) { while (fixture.appState.notificationDeliveryModeBusy) yield() }
                }
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                store.setToken("old-token")
                assertTrue(fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() })
                fixture.upsertedPushRegistrations.clear()
                fixture.upsertedPushTokens.clear()

                val local = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                withTimeout(2_000L) { while (persistStarted.count > 0L) yield() }
                fixture.runWithMainLooperPumping {
                    sdkToken = "rotated-token"
                    fixture.appState.onPushTokenRotated("rotated-token")
                    withTimeout(2_000L) { while (!store.nativePushRegistrationSyncPending()) yield() }
                }
                releasePersist.countDown()

                assertFalse(fixture.runWithMainLooperPumping { local.await() })
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) { while (store.nativePushRegistrationSyncPending()) yield() }
                }
                assertEquals(setOf(ACCOUNT_A, ACCOUNT_B), fixture.upsertedPushRegistrations.toSet())
                assertEquals(setOf("rotated-token"), fixture.upsertedPushTokens.toSet())
                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
            } finally {
                releasePersist.countDown()
                store.clearPendingNativePushRegistrationSync()
                store.setToken("")
                fixture.close()
            }
        }

    /** Runtime replacement rejects held registration and retains the prior global transport. */
    @Test
    fun runtimeReplacementFencesHeldFcmSelection() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val upsertStarted = CountDownLatch(1)
            val releaseUpsert = CountDownLatch(1)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fcmFixture(platform) {
                    upsertStarted.countDown()
                    releaseUpsert.await()
                }
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val result = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                withTimeout(2_000L) { while (upsertStarted.count > 0L) yield() }

                replaceRuntimeOwner(fixture.appState)
                releaseUpsert.countDown()

                assertFalse(result.await())
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(0, platform.stops.get())
            } finally {
                releaseUpsert.countDown()
                fixture.close()
            }
        }

    /** A newer Local intent owns convergence after superseding held native registration. */
    @Test
    fun newerLocalIntentSupersedesHeldFcmSelection() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, true)
            val upsertStarted = CountDownLatch(1)
            val releaseUpsert = CountDownLatch(1)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fcmFixture(platform) {
                    upsertStarted.countDown()
                    releaseUpsert.await()
                }
            var local: Job? = null
            try {
                fixture.bootstrap()
                PushTokenStore.create(context).setToken("test-token")
                val fcm = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
                withTimeout(2_000L) { while (upsertStarted.count > 0L) yield() }
                val localResult = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                local = localResult
                releaseUpsert.countDown()

                assertFalse(fcm.await())
                awaitStart(fixture, platform)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("newer Local acknowledgement was not accepted")
                assertTrue(
                    fixture.runWithMainLooperPumping {
                        localResult.await().also { acknowledgement.join() }
                    },
                )
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertFalse(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
            } finally {
                releaseUpsert.countDown()
                local?.cancelAndJoin()
                fixture.close()
            }
        }

    /** A newer FCM intent owns convergence after superseding a partially committed Local cutover. */
    @Test
    fun newerFcmIntentSettlesAfterPartialLocalCutover() =
        runBlocking {
            val secondDisableStarted = CountDownLatch(1)
            val releaseSecondDisable = CountDownLatch(1)
            val disableCalls = AtomicInteger()
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture =
                fixture(
                    platform = platform,
                    nativeEnabled = false,
                    accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
                    fcmAvailable = true,
                    onSetNative = { accountRef, enabled ->
                        if (!enabled && disableCalls.incrementAndGet() == 2) {
                            secondDisableStarted.countDown()
                            check(releaseSecondDisable.await(10, TimeUnit.SECONDS))
                        }
                        settings(accountRef, nativeEnabled = enabled)
                    },
                )
            try {
                fixture.bootstrap()
                fixture.replaceNotificationSettings(settings(ACCOUNT_A, nativeEnabled = true))
                fixture.replaceNotificationSettings(settings(ACCOUNT_B, nativeEnabled = true))
                PushTokenStore.create(context).setToken("test-token")
                val local = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
                awaitStart(fixture, platform)
                val acknowledgement =
                    fixture.beginNativePushFallbackRuntimeAcknowledgement(platform.starts.last())
                        ?: error("Local service acknowledgement was not accepted")
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) { while (secondDisableStarted.count > 0L) yield() }
                }
                val fcm = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }

                releaseSecondDisable.countDown()
                assertFalse(fixture.runWithMainLooperPumping { local.await().also { acknowledgement.join() } })
                assertTrue(fixture.runWithMainLooperPumping { fcm.await() })

                assertTrue(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue(fixture.notificationSettings(ACCOUNT_B).nativePushEnabled)
                assertFalse(BackgroundConnectionPreferences.isEnabled(context))
                assertEquals(1, platform.stops.get())
            } finally {
                releaseSecondDisable.countDown()
                fixture.close()
            }
        }
}
