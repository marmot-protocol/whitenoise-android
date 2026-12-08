package dev.ipf.whitenoise.android.state

import android.Manifest
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.marmotkit.PushRegistrationShareOutcomeFfi
import dev.ipf.marmotkit.PushRegistrationShareStatusFfi
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.notifications.pendingRestores
import dev.ipf.whitenoise.android.notifications.recordPendingRestore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** An account whose worker stops answering costs a delivery change one worker timeout, not one per later call. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UnresponsiveAccountWorkerDeliveryTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    /** Starts on the persistent connection with the notification permission granted. */
    @Before
    fun resetDeliveryState() {
        BackgroundConnectionPreferences.setEnabledDurably(context, true)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Stops the foreground service a test may have started. */
    @After
    fun stopTestService() {
        NotificationStreamForegroundService.stop(context)
    }

    /**
     * When the active account's registration times out, the failed Push selection's rollback and settle make no
     * further call to that account's worker, while the other account is still rolled back, and the next choice
     * tries the account again.
     */
    @Test
    fun timedOutWorkerIsNotCalledAgainInTheSameChange() =
        runBlocking {
            val timedOut = AtomicBoolean(false)
            val callsAfterTimeout = Collections.synchronizedList(mutableListOf<String>())
            val fixture = stuckWorkerFixture(timedOut, callsAfterTimeout)
            try {
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery

                val selected = fixture.selectPush()

                assertNotNull("the selection ends", selected)
                assertFalse("a selection with an unregistered account does not succeed", selected!!)
                assertTrue("the stuck account's registration was attempted", timedOut.get())
                assertEquals(
                    "no later call in the change waits on the stuck worker",
                    emptyList<String>(),
                    callsAfterTimeout,
                )
                assertFalse("the other account is rolled back", fixture.notificationSettings(HEALTHY).nativePushEnabled)
                assertFalse("the busy flag clears", delivery.notificationDeliveryModeBusy)
                assertTrue("the change forgets the stuck worker", delivery.unresponsiveAccountWorkers.isEmpty())

                fixture.selectPush()

                assertTrue("the next choice tries the account again", "upsertPushRegistration" in callsAfterTimeout)
            } finally {
                fixture.close()
            }
        }

    /**
     * A worker timeout marks the account only while a delivery change is open, checked under the lock the last
     * change's clear also takes. A timeout outside any change, or one that lands after the last change ended, leaves
     * no mark, so the next change still tries that worker.
     */
    @Test
    fun timeoutOutsideAnOpenChangeLeavesNoMark() =
        runBlocking {
            val fixture = recordingFixture(NotificationSettingsFfi(STUCK, "$STUCK-id", true, false), mutableListOf())
            try {
                val delivery = fixture.appState.notificationDelivery

                delivery.timeOutWorker(STUCK)
                assertTrue("a timeout outside any change marks nothing", delivery.unresponsiveAccountWorkers.isEmpty())

                delivery.beginDeliveryModeTransaction()
                val late = CompletableDeferred<Unit>()
                val call =
                    launch(start = CoroutineStart.UNDISPATCHED) { delivery.timeOutWorker(STUCK) { late.await() } }
                fixture.runWithMainLooperPumping { delivery.endDeliveryModeTransaction() }
                late.complete(Unit)
                call.join()
                assertTrue(
                    "a timeout after the last change ended marks nothing",
                    delivery.unresponsiveAccountWorkers.isEmpty(),
                )

                delivery.beginDeliveryModeTransaction()
                delivery.timeOutWorker(STUCK)
                val marked = delivery.unresponsiveAccountWorkers.toSet()
                assertEquals("a timeout in an open change marks the worker", setOf(STUCK), marked)
                fixture.runWithMainLooperPumping { delivery.endDeliveryModeTransaction() }
                assertTrue("the last change forgets it", delivery.unresponsiveAccountWorkers.isEmpty())
            } finally {
                fixture.close()
            }
        }

    /**
     * When the stuck worker recovers after its registration timed out, the rollback the change skipped still
     * turns the account's native push off before any registration sync can register it, and a newer Push choice
     * replaces that queued rollback instead of being undone by it.
     */
    @Test
    fun skippedRollbackLandsBeforeRegistrationAndANewerChoiceSupersedesIt() =
        runBlocking {
            val timedOutOnce = AtomicBoolean(false)
            val upsertsAfterTimeout = Collections.synchronizedList(mutableListOf<String>())
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(STUCK), account(HEALTHY)),
                    initialNotificationSettings = NotificationSettingsFfi(STUCK, "$STUCK-id", true, false),
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(context),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = { "token" },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    onUpsertPushRegistration = { account ->
                        if (account == STUCK) {
                            if (timedOutOnce.compareAndSet(false, true)) {
                                throw MarmotKitException.AccountWorkerResponseTimedOut()
                            }
                            upsertsAfterTimeout += account
                        }
                    },
                )
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)

                assertEquals("the failed selection reports failure", false, fixture.selectPush())
                fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }

                val stuckNative = fixture.notificationSettings(STUCK).nativePushEnabled
                assertFalse("the rollback turned native push off", stuckNative)
                assertEquals("nothing registered the rolled-back account", emptyList<String>(), upsertsAfterTimeout)
                assertTrue("the queued rollback is done", store.pendingRestores().isEmpty())

                assertEquals("a newer Push choice succeeds", true, fixture.selectPush())
                fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }

                val stuckNativeAfterChoice = fixture.notificationSettings(STUCK).nativePushEnabled
                assertTrue("the newer choice keeps native push on", stuckNativeAfterChoice)
                assertEquals("the newer choice registered the account", listOf(STUCK), upsertsAfterTimeout.distinct())
            } finally {
                fixture.close()
            }
        }

    /**
     * A registration clear that a failed choice queued for the stuck account runs before a newer Push choice
     * registers it, so the clear cannot delete the new registration.
     */
    @Test
    fun queuedClearLandsBeforeANewerPushChoiceRegisters() =
        runBlocking {
            val upsertTimedOut = AtomicBoolean(false)
            val clearTimedOut = AtomicBoolean(false)
            val stuckCalls = Collections.synchronizedList(mutableListOf<String>())
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(STUCK), account(HEALTHY)),
                    initialNotificationSettings = NotificationSettingsFfi(STUCK, "$STUCK-id", true, false),
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(context),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = { "token" },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    onUpsertPushRegistration = { account ->
                        if (account == STUCK) {
                            if (upsertTimedOut.compareAndSet(false, true)) {
                                throw MarmotKitException.AccountWorkerResponseTimedOut()
                            }
                            stuckCalls += "upsert"
                        }
                    },
                    onClearPushRegistration = { account ->
                        if (account == STUCK) {
                            // The deferred cleanup after the failed choice still finds the worker stuck.
                            if (clearTimedOut.compareAndSet(false, true)) {
                                throw MarmotKitException.AccountWorkerResponseTimedOut()
                            }
                            stuckCalls += "clear"
                        }
                        PushRegistrationShareOutcomeFfi(PushRegistrationShareStatusFfi.COMPLETE, 0u, 0u, 0u, 0u)
                    },
                )
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)

                assertEquals("the failed selection reports failure", false, fixture.selectPush())
                assertTrue("the failed selection queued the clear", STUCK in store.pendingClears())

                assertEquals("a newer Push choice succeeds", true, fixture.selectPush())
                assertEquals("the queued clear ran before the registration", listOf("clear", "upsert"), stuckCalls)
                fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }

                assertFalse("no clear is left to run", STUCK in store.pendingClears())
                assertEquals("the registration is the last change", "upsert", stuckCalls.last())
                assertTrue("native push stays on", fixture.notificationSettings(STUCK).nativePushEnabled)
            } finally {
                fixture.close()
            }
        }

    /** A Push choice that replays another account's rollback keeps its sign-out disable queued and it unregistered. */
    @Test
    fun pushChoiceKeepsAnotherAccountsSignOutDisableQueued() =
        runBlocking {
            val upserts = Collections.synchronizedList(mutableListOf<String>())
            val fixture = recordingFixture(NotificationSettingsFfi(STUCK, "$STUCK-id", true, false), upserts)
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                assertTrue(store.recordPendingRestore(HEALTHY))
                assertTrue(store.recordPendingDisable(HEALTHY))

                fixture.selectPush()

                assertTrue("the sign-out disable is still queued", HEALTHY in store.pendingDisables())
                assertFalse("the signed-out account was not registered", HEALTHY in upserts)
            } finally {
                fixture.close()
            }
        }

    /** Registration sync does not register an account over a clear that is still queued, and does once it lands. */
    @Test
    fun syncWaitsForAQueuedClearBeforeRegistering() =
        runBlocking {
            val calls = Collections.synchronizedList(mutableListOf<String>())
            val failClear = AtomicBoolean(false)
            val fixture =
                recordingFixture(
                    NotificationSettingsFfi(STUCK, "$STUCK-id", true, true),
                    calls,
                    onClear = { account ->
                        if (account == STUCK) {
                            if (failClear.getAndSet(false)) throw MarmotKitException.AccountWorkerResponseTimedOut()
                            calls += "clear:$account"
                        }
                    },
                )
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                assertTrue(store.recordPendingClear(STUCK))
                failClear.set(true)
                calls.clear()

                fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }
                assertFalse("nothing registered over the queued clear", STUCK in calls)

                fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }
                assertEquals("the clear lands, then the registration", listOf("clear:$STUCK", STUCK), calls)
                assertFalse("no clear is left to run", STUCK in store.pendingClears())
            } finally {
                fixture.close()
            }
        }

    /** Two accounts with Push available, recording each upsert's account and any clear [onClear] records. */
    private fun recordingFixture(
        stuckSettings: NotificationSettingsFfi,
        calls: MutableList<String>,
        onClear: (String) -> Unit = {},
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = listOf(account(STUCK), account(HEALTHY)),
        initialNotificationSettings = stuckSettings,
        nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(context),
        pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
        fcmTokenReader = { "token" },
        nativePushCapabilityResolver = { NativePushCapability.Available },
        onUpsertPushRegistration = { account -> calls += account },
        onClearPushRegistration = { account ->
            onClear(account)
            PushRegistrationShareOutcomeFfi(PushRegistrationShareStatusFfi.COMPLETE, 0u, 0u, 0u, 0u)
        },
    )

    /**
     * Two accounts whose [STUCK] registration times out. Calls to its worker after that, while a delivery change is
     * open, land in [callsAfterTimeout]. The deferred retry after a change ends is bounded and runs once the choices
     * are usable again, so it does not count.
     */
    private fun stuckWorkerFixture(
        timedOut: AtomicBoolean,
        callsAfterTimeout: MutableList<String>,
    ): NotificationBootstrapTestFixture {
        var fixture: NotificationBootstrapTestFixture? = null
        val record: (String, String) -> Unit = { call, account ->
            val changeOpen =
                fixture
                    ?.appState
                    ?.notificationDelivery
                    ?.activeDeliveryModeTransactions
                    ?.get() != 0
            if (account == STUCK && timedOut.get() && changeOpen) callsAfterTimeout += call
        }
        return NotificationBootstrapTestFixture(
            context = context,
            accounts = listOf(account(STUCK), account(HEALTHY)),
            initialNotificationSettings = NotificationSettingsFfi(STUCK, "$STUCK-id", true, false),
            nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(context),
            pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
            fcmTokenReader = { "token" },
            nativePushCapabilityResolver = { NativePushCapability.Available },
            onUpsertPushRegistration = { account ->
                record("upsertPushRegistration", account)
                if (account == STUCK) {
                    timedOut.set(true)
                    throw MarmotKitException.AccountWorkerResponseTimedOut()
                }
            },
            onNotificationSettings = { account ->
                record("notificationSettings", account)
                null
            },
            onSetNativePushEnabled = { account, enabled ->
                record("setNativePushEnabled", account)
                NotificationSettingsFfi(account, "$account-id", true, enabled)
            },
            onClearPushRegistration = { account ->
                record("clearPushRegistration", account)
                PushRegistrationShareOutcomeFfi(PushRegistrationShareStatusFfi.COMPLETE, 0u, 0u, 0u, 0u)
            },
        ).also { fixture = it }
    }

    /** Selects Push and waits for the selection to end. */
    private suspend fun NotificationBootstrapTestFixture.selectPush(): Boolean? =
        runWithMainLooperPumping {
            withTimeoutOrNull(5_000L) { appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm) }
        }

    /** Calls [account]'s worker through the delivery change ledger, which times out after [before]. */
    private suspend fun NotificationDeliveryController.timeOutWorker(
        account: String,
        before: suspend () -> Unit = {},
    ) {
        val outcome =
            runCatching {
                accountWorkerCall(account) {
                    before()
                    throw MarmotKitException.AccountWorkerResponseTimedOut()
                }
            }
        assertTrue("the call times out", outcome.exceptionOrNull() is MarmotKitException.AccountWorkerResponseTimedOut)
    }

    /** A signed-in signing account. */
    private fun account(ref: String) = AccountSummaryFfi(ref, "$ref-id", true, false, false, true, false)

    private companion object {
        const val STUCK = "account-a"
        const val HEALTHY = "account-b"
    }
}
