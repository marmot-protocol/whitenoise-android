package dev.ipf.whitenoise.android.state

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.KEY_PENDING_NATIVE_PUSH_REGISTRATION_SYNC
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** #4081: an open delivery-mode change defers auto-init to its drained retry; unreadable demand stays unsettled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FcmAutoInitDeliveryModeHandoffTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    /** Starts every test on the persistent connection with the notification permission granted. */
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

    /** A Push sync during an open delivery-mode change defers auto-init to a retry the change's end drains. */
    @Test
    fun syncDuringOpenDeliveryModeChangeLeavesAutoInitToItsEnd() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform, activeNative = true).use { fixture ->
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                store.clearPendingNativePushRegistrationSync()
                platform.autoInitWrites.clear()
                val delivery = fixture.appState.notificationDelivery
                fixture.runWithMainLooperPumping {
                    delivery.beginDeliveryModeTransaction()
                    try {
                        assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                        assertTrue("an open mode change defers auto-init", platform.autoInitWrites.isEmpty())
                        val retry = store.nativePushRegistrationSyncPending()
                        assertTrue("the deferred sync must leave its retry pending", retry)
                    } finally {
                        delivery.endDeliveryModeTransaction()
                    }
                }
                assertEquals("the change's end drains the retry", true, platform.autoInitWrites.lastOrNull())
                assertFalse(store.nativePushRegistrationSyncPending())
            }
        }

    /** With two open delivery-mode changes, a deferred retry waits for the last one to end. */
    @Test
    fun overlappingDeliveryModeChangesDrainOnlyWhenTheLastEnds() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform, activeNative = true).use { fixture ->
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                store.clearPendingNativePushRegistrationSync()
                platform.autoInitWrites.clear()
                val delivery = fixture.appState.notificationDelivery
                fixture.runWithMainLooperPumping {
                    delivery.beginDeliveryModeTransaction()
                    delivery.beginDeliveryModeTransaction()
                    assertTrue(fixture.appState.syncNativePushRegistrationIfEnabled())
                    delivery.endDeliveryModeTransaction()
                    assertTrue("one change is still open", platform.autoInitWrites.isEmpty())
                    assertTrue(store.nativePushRegistrationSyncPending())
                    delivery.endDeliveryModeTransaction()
                }
                assertEquals("the last end drains the retry", true, platform.autoInitWrites.lastOrNull())
                assertFalse(store.nativePushRegistrationSyncPending())
                assertEquals(0, delivery.activeDeliveryModeTransactions.get())
            }
        }

    /** A per-account Push enable during an open delivery-mode change stores a retry; the change's end turns it on. */
    @Test
    fun perAccountEnableDuringOpenDeliveryModeChangeDefersAutoInit() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform).use { fixture ->
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                store.clearPendingNativePushRegistrationSync()
                platform.autoInitWrites.clear()
                val delivery = fixture.appState.notificationDelivery
                fixture.runWithMainLooperPumping {
                    delivery.beginDeliveryModeTransaction()
                    try {
                        assertTrue(fixture.appState.setNativePushEnabled(true))
                        val writes = platform.autoInitWrites.toList()
                        assertFalse("an open mode change defers auto-init: $writes", true in writes)
                        assertTrue("the enable must store its retry", store.nativePushRegistrationSyncPending())
                    } finally {
                        delivery.endDeliveryModeTransaction()
                    }
                }
                assertTrue("the enable must commit", fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertEquals("the change's end turns auto-init on", true, platform.autoInitWrites.lastOrNull())
            }
        }

    /** A last end whose drain throws still ends the change and keeps the durable retry for the next sync. */
    @Test
    fun failedLastEndDrainKeepsItsRetryWithoutThrowing() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val failConfig = AtomicBoolean(false)
            val fixture =
                fixture(platform, activeNative = true) {
                    check(!failConfig.get()) { "push config unavailable" }
                    CONFIG
                }
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                val delivery = fixture.appState.notificationDelivery
                fixture.runWithMainLooperPumping {
                    delivery.beginDeliveryModeTransaction()
                    store.recordPendingNativePushRegistrationSync()
                    failConfig.set(true)
                    delivery.endDeliveryModeTransaction()
                }
                assertEquals(0, delivery.activeDeliveryModeTransactions.get())
                assertTrue("the failed drain keeps its retry", store.nativePushRegistrationSyncPending())
            } finally {
                failConfig.set(false)
                fixture.close()
            }
        }

    /** A selection whose finish drain throws still ends its change. */
    @Test
    fun throwingFinishDrainStillEndsTheChange() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val failConfig = AtomicBoolean(false)
            val failedReads = AtomicInteger()
            val fixture =
                fixture(platform, activeNative = true) {
                    if (failConfig.get()) {
                        failedReads.incrementAndGet()
                        error("push config unavailable")
                    }
                    CONFIG
                }
            try {
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                val store = PushTokenStore.create(context)
                store.recordPendingNativePushRegistrationSync()
                failConfig.set(true)
                assertTrue("the service acknowledged the Local selection", selectLocal(fixture, platform))
                assertTrue("the registration drain reached the failing config read", failedReads.get() > 0)
                assertEquals("the change must end", 0, delivery.activeDeliveryModeTransactions.get())
                assertTrue("the throwing drain keeps its retry", store.nativePushRegistrationSyncPending())
            } finally {
                failConfig.set(false)
                fixture.close()
            }
        }

    /** Push and Local selections, and a reconciliation that hands its cutover off, all release their hold. */
    @Test
    fun deliveryModeChangesReleaseTheirHold() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform, activeNative = true).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                val pushSelected =
                    fixture.runWithMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    }
                assertTrue(pushSelected)
                assertEquals(0, delivery.activeDeliveryModeTransactions.get())
                assertTrue(selectLocal(fixture, platform))
                assertEquals(0, delivery.activeDeliveryModeTransactions.get())
                val previousStarts = platform.starts.size
                fixture.replaceNotificationSettings(NotificationSettingsFfi(ACCOUNT_A, "$ACCOUNT_A-id", true, true))
                val reconciled =
                    fixture.runWithMainLooperPumping {
                        delivery.reconcileNotificationDeliveryModeAfterActivation(includeBackgroundAccountModes = true)
                    }
                assertTrue("activation handed off the Local cutover", reconciled)
                val acknowledged = acknowledgeLocalStart(fixture, platform, previousStarts)
                val openTransactions = delivery.activeDeliveryModeTransactions
                fixture.runWithMainLooperPumping {
                    withTimeout(10_000L) {
                        acknowledged.join()
                        while (delivery.notificationDeliveryModeBusy || openTransactions.get() != 0) yield()
                    }
                }
                assertTrue(BackgroundConnectionPreferences.isEnabled(context))
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
            }
        }

    /** A reconciliation cancelled before its job starts still clears the busy flag and ends its change. */
    @Test
    fun reconciliationCancelledBeforeItStartsStillEndsItsChange() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform, activeNative = true).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                fixture.runWithMainLooperPumping {
                    val generation = delivery.beginDeliveryModeTransaction()
                    val owner = checkNotNull(delivery.captureNotificationDeliveryModeOwner(generation))
                    delivery.notificationScope.cancel()
                    delivery.launchNotificationDeliveryModeReconciliation(
                        owner,
                        NotificationDeliveryMode.Local,
                        applyDeviceWideMode = true,
                        pushAvailable = true,
                    )
                    withTimeout(10_000L) {
                        while (delivery.notificationDeliveryModeBusy ||
                            delivery.activeDeliveryModeTransactions.get() != 0
                        ) {
                            yield()
                        }
                    }
                }
                assertFalse("the cancelled job must clear the busy flag", delivery.notificationDeliveryModeBusy)
                assertEquals("the cancelled job must end its change", 0, delivery.activeDeliveryModeTransactions.get())
            }
        }

    /** A Local choice opening during an enable's demand read makes the enable store its retry, not write auto-init. */
    @Test
    fun deliveryModeChangeOpenedDuringTheDemandReadFencesTheOnWrite() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val blockReads = AtomicBoolean(false)
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                fixture(platform, activeNative = true, onNotificationSettings = {
                    if (blockReads.get()) {
                        reading.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                    null
                })
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                store.clearPendingNativePushRegistrationSync()
                platform.autoInitWrites.clear()
                val delivery = fixture.appState.notificationDelivery
                fixture.runWithMainLooperPumping {
                    blockReads.set(true)
                    val enable =
                        async(Dispatchers.Default) {
                            delivery.commitFcmAutoInitAfterEnable { delivery.activeDeliveryModeTransactions.get() == 0 }
                        }
                    assertTrue("the demand read must start", reading.await(10, TimeUnit.SECONDS))
                    delivery.beginDeliveryModeTransaction()
                    blockReads.set(false)
                    release.countDown()
                    assertTrue("the superseded enable stores its retry", enable.await())
                }
                val writes = platform.autoInitWrites.toList()
                assertFalse("a superseded enable must not turn auto-init on: $writes", true in writes)
                assertTrue("the retry stays for the change to drain", store.nativePushRegistrationSyncPending())
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** A deferred retry stuck on a Firebase token cannot hold the mode or sync lock; its durable marker survives. */
    @Test
    fun stalledDeferredRetryReleasesTheSyncLockAndKeepsItsRetry() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val stalled = AtomicBoolean(false)
            val fixture =
                fixture(platform, activeNative = true, fcmTokenReader = {
                    if (stalled.get()) awaitCancellation()
                    TOKEN
                })
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                val delivery = fixture.appState.notificationDelivery
                delivery.deferredRegistrationDrainTimeoutMs = 300L
                fixture.runWithMainLooperPumping {
                    val generation = delivery.beginDeliveryModeTransaction()
                    store.recordPendingNativePushRegistrationSync()
                    stalled.set(true)
                    // Finish then end, as applyMode does, in its own scope so an uncancellable retry fails, not hangs.
                    val ending =
                        CoroutineScope(Dispatchers.Default).launch {
                            try {
                                delivery.finishNotificationDeliveryModeTransaction(generation)
                            } finally {
                                delivery.endDeliveryModeTransaction()
                            }
                        }
                    val ended = withTimeoutOrNull(5_000L) { ending.join() }
                    assertTrue("the change must end within the retry's bound", ended != null)
                }
                assertFalse("the stalled retry must release the sync lock", delivery.nativePushSyncMutex.isLocked)
                assertFalse("finish must release the mode lock", delivery.notificationDeliveryModeMutex.isLocked)
                assertFalse("finish clears the busy flag", delivery.notificationDeliveryModeBusy)
                assertTrue("the stalled retry keeps its marker", store.nativePushRegistrationSyncPending())
                assertEquals(0, delivery.activeDeliveryModeTransactions.get())
            } finally {
                stalled.set(false)
                fixture.close()
            }
        }

    /** Ending a change never waits for a sync stalled on Firebase that holds the native sync lock. */
    @Test
    fun endingWhileAnotherSyncHoldsTheLockIsBounded() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            fixture(platform, activeNative = true).use { fixture ->
                fixture.bootstrap()
                val delivery = fixture.appState.notificationDelivery
                delivery.deferredRegistrationDrainTimeoutMs = 300L
                PushTokenStore.create(context).clearPendingNativePushRegistrationSync()
                val generation = delivery.beginDeliveryModeTransaction()
                delivery.nativePushSyncMutex.lock()
                try {
                    val ending =
                        CoroutineScope(Dispatchers.Default).launch {
                            try {
                                delivery.finishNotificationDeliveryModeTransaction(generation)
                            } finally {
                                delivery.endDeliveryModeTransaction()
                            }
                        }
                    val ended = withTimeoutOrNull(5_000L) { ending.join() }
                    assertTrue("the change must end within the bound", ended != null)
                    assertEquals(0, delivery.activeDeliveryModeTransactions.get())
                } finally {
                    delivery.nativePushSyncMutex.unlock()
                }
            }
        }

    /** A Push choice whose retry meets a hung token read returns within the bound, releases locks, keeps the marker. */
    @Test
    fun setNotificationDeliveryModeReturnsWhenItsRetryStalls() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val reads = AtomicInteger(0)
            val stallAfter = AtomicInteger(Int.MAX_VALUE)
            val fixture =
                fixture(platform, activeNative = true, fcmTokenReader = {
                    if (reads.incrementAndGet() > stallAfter.get()) awaitCancellation()
                    TOKEN
                })
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                val delivery = fixture.appState.notificationDelivery
                delivery.deferredRegistrationDrainTimeoutMs = 300L
                fixture.runWithMainLooperPumping {
                    store.recordPendingNativePushRegistrationSync()
                    stallAfter.set(reads.get() + 1)
                    val choosing =
                        CoroutineScope(Dispatchers.Default).launch {
                            fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                        }
                    val returned = withTimeoutOrNull(10_000L) { choosing.join() }
                    assertTrue("the mode change must return within the retry's bound", returned != null)
                }
                assertTrue("the stalled token read must be reached", reads.get() > stallAfter.get())
                assertFalse(delivery.nativePushSyncMutex.isLocked)
                assertFalse(delivery.notificationDeliveryModeMutex.isLocked)
                assertEquals(0, delivery.activeDeliveryModeTransactions.get())
            } finally {
                stallAfter.set(Int.MAX_VALUE)
                fixture.close()
            }
        }

    /** A committed enable whose on write fails and whose retry cannot be stored reports auto-init unsettled. */
    @Test
    fun committedEnableWithFailedWriteAndUnstoredRetryReportsUnsettled() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform, activeNative = true)
            try {
                fixture.bootstrap()
                fixture.replacePushTokenStore(markerRejectingStore())
                platform.failAutoInitWrites = true
                val settled =
                    fixture.runWithMainLooperPumping {
                        fixture.appState.notificationDelivery.commitFcmAutoInitAfterEnable { true }
                    }
                assertFalse("a commit without its write or retry must not report success", settled)
            } finally {
                platform.failAutoInitWrites = false
                fixture.close()
            }
        }

    /** A Local selection with a failed off write and unstored retry reports failure but stays Local and off Push. */
    @Test
    fun localSelectionWithFailedOffWriteAndUnstoredRetryReportsFailure() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform, activeNative = true)
            try {
                fixture.bootstrap()
                fixture.replacePushTokenStore(markerRejectingStore())
                platform.failAutoInitWrites = true
                val selected = selectLocal(fixture, platform)
                assertFalse("a cutover with auto-init unsettled and no retry must not report success", selected)
                assertFalse(fixture.notificationSettings(ACCOUNT_A).nativePushEnabled)
                assertTrue("Local delivery stays established", BackgroundConnectionPreferences.isEnabled(context))
            } finally {
                platform.failAutoInitWrites = false
                fixture.close()
            }
        }

    /** A sync whose on write fails and whose retry cannot be stored still registers but reports failure. */
    @Test
    fun syncWithFailedWriteAndUnstoredRetryReportsFailure() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(context, false)
            val platform = RecordingNativePushFallbackPlatform(context)
            val fixture = fixture(platform, activeNative = true)
            try {
                fixture.bootstrap()
                fixture.replacePushTokenStore(markerRejectingStore())
                fixture.upsertedPushRegistrations.clear()
                platform.failAutoInitWrites = true
                val synced = fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }
                assertFalse("a sync with auto-init unsettled and no retry must not report success", synced)
                assertTrue("it still registers the account", ACCOUNT_A in fixture.upsertedPushRegistrations)
            } finally {
                platform.failAutoInitWrites = false
                fixture.close()
            }
        }

    /** A capability-less sync with unreadable demand afterwards leaves the durable registration sync pending. */
    @Test
    fun unavailableCapabilitySyncWithUnreadableDemandRecordsPendingSync() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val failReads = AtomicBoolean(false)
            val fixture =
                fixture(
                    platform,
                    capability = NativePushCapability.GooglePlayServicesUnavailable,
                    onNotificationSettings = { if (failReads.get()) error("settings unavailable") else null },
                )
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                store.clearPendingNativePushRegistrationSync()
                platform.autoInitWrites.clear()
                failReads.set(true)
                fixture.runWithMainLooperPumping { fixture.appState.syncNativePushRegistrationIfEnabled() }
                assertTrue("unreadable demand must leave its retry pending", store.nativePushRegistrationSyncPending())
                assertTrue("unreadable demand never writes auto-init", platform.autoInitWrites.isEmpty())
            } finally {
                failReads.set(false)
                fixture.close()
            }
        }

    /** A sign-out's native disable with unreadable remaining demand leaves the durable registration sync pending. */
    @Test
    fun signOutNativeDisableWithUnreadableDemandRecordsPendingSync() =
        runBlocking {
            val platform = RecordingNativePushFallbackPlatform(context)
            val failReads = AtomicBoolean(false)
            val fixture =
                fixture(
                    platform,
                    onNotificationSettings = { ref ->
                        if (failReads.get() && ref == ACCOUNT_B) error("settings unavailable") else null
                    },
                )
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(context)
                store.clearPendingNativePushRegistrationSync()
                platform.autoInitWrites.clear()
                failReads.set(true)
                fixture.runWithMainLooperPumping {
                    fixture.appState.notificationDelivery.settleFcmAutoInitAfterSignOutNativeDisable(ACCOUNT_A)
                }
                assertTrue("unreadable demand must leave its retry pending", store.nativePushRegistrationSyncPending())
                assertTrue("unreadable demand never writes auto-init", platform.autoInitWrites.isEmpty())
            } finally {
                failReads.set(false)
                fixture.close()
            }
        }

    /** A push store whose pending-registration-sync marker never commits, while every other write does. */
    private fun markerRejectingStore(): PushTokenStore {
        val preferences = context.getSharedPreferences("handoff-marker-rejected", Context.MODE_PRIVATE)
        return PushTokenStore(
            object : SharedPreferences by preferences {
                override fun edit(): SharedPreferences.Editor {
                    val editor = preferences.edit()
                    var markerWritten = false
                    return object : SharedPreferences.Editor by editor {
                        override fun putBoolean(
                            key: String?,
                            value: Boolean,
                        ): SharedPreferences.Editor {
                            if (key == KEY_PENDING_NATIVE_PUSH_REGISTRATION_SYNC) markerWritten = true
                            editor.putBoolean(key, value)
                            return this
                        }

                        override fun commit(): Boolean = !markerWritten && editor.commit()
                    }
                }
            },
        )
    }

    /** Completes the Local cutover by acknowledging the service start requested by this selection. */
    private suspend fun selectLocal(
        fixture: NotificationBootstrapTestFixture,
        platform: RecordingNativePushFallbackPlatform,
    ): Boolean =
        coroutineScope {
            val previousStarts = platform.starts.size
            val selection = async { fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Local) }
            try {
                val acknowledged = acknowledgeLocalStart(fixture, platform, previousStarts)
                fixture.runWithMainLooperPumping { selection.await().also { acknowledged.join() } }
            } finally {
                selection.cancel()
            }
        }

    /** Delivers the acknowledgement for the start following the caller's captured position. */
    private suspend fun acknowledgeLocalStart(
        fixture: NotificationBootstrapTestFixture,
        platform: RecordingNativePushFallbackPlatform,
        previousStarts: Int,
    ): Job {
        val generation =
            fixture.runWithMainLooperPumping {
                withTimeout(10_000L) {
                    while (platform.starts.size == previousStarts) yield()
                    platform.starts[previousStarts]
                }
            }
        return checkNotNull(fixture.beginNativePushFallbackRuntimeAcknowledgement(generation))
    }

    /** Builds two local-signing accounts behind [platform], the active one on native push when [activeNative]. */
    private fun fixture(
        platform: RecordingNativePushFallbackPlatform,
        activeNative: Boolean = false,
        capability: NativePushCapability = NativePushCapability.Available,
        onNotificationSettings: ((String) -> NotificationSettingsFfi?)? = null,
        fcmTokenReader: suspend () -> String? = { TOKEN },
        pushServerConfig: () -> PushServerConfig? = { CONFIG },
    ) = NotificationBootstrapTestFixture(
        context = context,
        accounts = listOf(account(ACCOUNT_A), account(ACCOUNT_B)),
        initialNotificationSettings = NotificationSettingsFfi(ACCOUNT_A, "$ACCOUNT_A-id", true, activeNative),
        nativePushFallbackPlatform = platform,
        onNotificationSettings = onNotificationSettings,
        pushServerConfigProvider = pushServerConfig,
        fcmTokenReader = fcmTokenReader,
        nativePushCapabilityResolver = { capability },
    )

    /** Builds a running local-signing account summary for the given ref. */
    private fun account(ref: String) = AccountSummaryFfi(ref, "$ref-id", true, false, false, true, false)

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val TOKEN = "test-token"
        val CONFIG = PushServerConfig("0".repeat(64), null)
    }
}
