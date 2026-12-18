package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.work.WorkInfo
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.acceptPushWakeRecovery
import dev.ipf.whitenoise.android.state.acknowledgePushWakeServiceOwner
import dev.ipf.whitenoise.android.state.awaitConditionPolling
import dev.ipf.whitenoise.android.state.awaitMainLooper
import dev.ipf.whitenoise.android.state.releasePushWakeServiceOwner
import dev.ipf.whitenoise.android.state.runPushWakeRecoveryAttempt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Exercises real AppState catch-up, durable wake storage, and notification posting without an Activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationPushWakeCatchUpTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Application
        get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)
    private lateinit var store: PushTokenStore
    private var previousKeepConnected = false
    private var recoveryNowMs = 1_000L

    /** Model the production incident explicitly, from an empty tray; the platform preference defaults to enabled. */
    @Before
    fun useOneShotPushDelivery() {
        // These tests assert an empty tray, and the Robolectric notification store outlives a test. A group summary
        // that an earlier test's reconciler could not remove would otherwise surface here, so start from nothing.
        manager.cancelAll()
        store = PushTokenStore.create(context)
        previousKeepConnected = BackgroundConnectionPreferences.isEnabled(context)
        BackgroundConnectionPreferences.setEnabled(context, false)
    }

    /** Restore platform preferences so this fixture cannot change another scenario's delivery mode. */
    @After
    fun restoreDeliveryMode() {
        BackgroundConnectionPreferences.setEnabled(context, previousKeepConnected)
    }

    /** Actual dispatch callbacks coalesce behind a held native fetch and a fresh successor clears the latest marker. */
    @Test
    fun hundredCallbacksDuringNativeFetchNeedOneFreshSuccessor() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            var calls = 0
            val states = mutableListOf(WorkInfo.State.RUNNING)
            var enqueues = 0
            val coordinator =
                PushWakeRecoveryCoordinator(store, { false }, { false }, {
                    PushWakeRecoveryScheduler.schedule(store, { states }) {
                        enqueues++
                        states += WorkInfo.State.BLOCKED
                    }
                })
            withPushWakeFixture(
                onCatchUpAccounts = {
                    if (++calls == 1) {
                        started.complete(Unit)
                        release.awaitSignal()
                    }
                },
                beforeClose = { release.countDown() },
            ) { fixture ->
                store.recordPendingPushWakeCatchUp()
                val first = async { fixture.awaitPushDrain(100L) }
                withTimeout(WAIT_MS) { started.await() }
                repeat(100) { coordinator.receive(PushWakePriority.Normal) }
                val newest = store.pendingPushWakeCatchUpGeneration()
                assertEquals(1, enqueues)
                release.countDown()
                first.await()
                assertEquals(newest, store.pendingPushWakeCatchUpGeneration())
                fixture.awaitPushDrain(100L)
                assertFalse(store.pushWakeCatchUpPending())
                assertEquals(2, calls)
            }
        }

    /** Service and worker overlap at the shared production boundary without duplicating native catch-up. */
    @Test
    fun simultaneousRecoveryOwnersShareOneNativeAttempt() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val calls = AtomicInteger()
            lateinit var fixture: NotificationBootstrapTestFixture
            fixture =
                NotificationBootstrapTestFixture(context, emitStartupNotification = false, onCatchUpAccounts = {
                    calls.incrementAndGet()
                    started.complete(Unit)
                    release.awaitSignal()
                    fixture.emitNotification()
                })
            fixture.useWithWakeCleanup(store, beforeClose = { release.countDown() }) {
                store.recordPendingPushWakeCatchUp()
                val serviceOwner = async { fixture.runPushWakeRecovery() }
                withTimeout(WAIT_MS) { started.await() }
                val workerOwner = async { fixture.runPushWakeRecovery() }
                delay(50L)
                assertEquals(1, calls.get())
                release.countDown()
                withTimeout(WAIT_MS) {
                    serviceOwner.await()
                    workerOwner.await()
                }
                assertEquals(1, calls.get())
                assertFalse(store.pushWakeCatchUpPending())
                assertEquals(0, store.pushWakeAttempts())
            }
        }

    /** A saved Keep connected preference cannot impersonate a foreground-service lifecycle. */
    @Test
    fun savedPreferenceWithoutLiveServiceDoesNotAcceptWake() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabled(context, true)
            withPushWakeFixture { fixture ->
                fixture.bootstrap()
                store.recordPendingPushWakeCatchUp()
                assertFalse(fixture.onMain { fixture.appState.acceptPushWakeRecovery() })
                assertTrue(store.pushWakeCatchUpPending())
            }
        }

    /** Releasing the acknowledged service owner immediately confirms a durable successor. */
    @Test
    fun foregroundServiceOwnerLossTransfersPendingWakeToScheduler() =
        runBlocking {
            val schedules = AtomicInteger()
            val serviceOwner = Any()
            NotificationBootstrapTestFixture(
                context = context,
                emitStartupNotification = false,
                schedulePushWakeRecovery = {
                    schedules.incrementAndGet()
                    true
                },
            ).useWithWakeCleanup(store) { fixture ->
                fixture.bootstrap()
                store.recordPendingPushWakeCatchUp()
                fixture.onMain {
                    fixture.appState.acknowledgePushWakeServiceOwner(serviceOwner)
                    assertTrue(fixture.appState.acceptPushWakeRecovery())
                    fixture.appState.releasePushWakeServiceOwner(serviceOwner)
                }
                awaitConditionPolling(WAIT_MS) { schedules.get() > 0 }
                assertTrue(store.pushWakeCatchUpPending())
                assertEquals(1, schedules.get())
            }
        }

    /** Durable attempt and acknowledgement commits suspend recovery without blocking the main thread. */
    @Test
    fun durableBookkeepingRunsOffMainAndStillAcknowledgesGeneration() =
        runBlocking {
            val storageEntered = CountDownLatch(1)
            val releaseStorage = CountDownLatch(1)
            withInterceptedStorage("push-wake-storage-test", {
                storageEntered.countDown()
                releaseStorage.awaitSignal()
            }) { storageDispatcher ->
                lateinit var fixture: NotificationBootstrapTestFixture
                fixture =
                    NotificationBootstrapTestFixture(
                        context = context,
                        pushWakeStorageDispatcher = storageDispatcher,
                        emitStartupNotification = false,
                        onCatchUpAccounts = { fixture.emitNotification() },
                    )
                fixture.useWithWakeCleanup(store, beforeClose = { releaseStorage.countDown() }) {
                    fixture.bootstrap()
                    store.recordPendingPushWakeCatchUp()
                    val recovery = async { fixture.runPushWakeRecovery() }
                    awaitLatch(storageEntered)
                    var mainResponded = false
                    fixture.onMain { mainResponded = true }
                    assertTrue(mainResponded)
                    assertFalse(recovery.isCompleted)
                    releaseStorage.countDown()
                    withTimeout(WAIT_MS) { recovery.await() }
                    assertFalse(store.pushWakeCatchUpPending())
                    assertEquals(0, store.pushWakeAttempts())
                }
            }
        }

    /** A network change suspended inside completion bookkeeping leaves the wake pending. */
    @Test
    fun networkChangeDuringCompletionCannotAcknowledgeOldCatchUp() = assertNetworkChangeLeavesWakePending(1)

    /** A network change suspended inside marker acknowledgement restores the cleared wake. */
    @Test
    fun networkChangeDuringAcknowledgementCannotClearOldCatchUp() = assertNetworkChangeLeavesWakePending(2)

    /** Cancellation after the clear commit still restores a wake whose network identity became stale. */
    @Test
    fun cancellationAfterAcknowledgementClearPreservesPendingWake() =
        runBlocking {
            val preferences = context.getSharedPreferences("push-wake-clear-cancellation", Context.MODE_PRIVATE)
            preferences.edit().clear().commit()
            val baseStore = PushTokenStore(preferences)
            baseStore.recordPendingPushWakeCatchUp()
            val clearCommitted = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            try {
                withPushWakeFixture(
                    wakeStore = baseStore,
                    onCatchUpAccounts = {},
                    beforeClose = { releaseClear.countDown() },
                ) { fixture ->
                    fixture.bootstrap()
                    fixture.replacePushTokenStore(
                        PushTokenStore(BlockingClearCommitPreferences(preferences, clearCommitted, releaseClear)),
                    )
                    val recovery = async { fixture.awaitPushDrain(100L) }
                    awaitLatch(clearCommitted)
                    fixture.onMain { fixture.advanceNetworkIdentity() }
                    recovery.cancel()
                    releaseClear.countDown()
                    withTimeout(WAIT_MS) { recovery.join() }
                    assertTrue(recovery.isCancelled)
                    assertTrue(baseStore.pushWakeCatchUpPending())
                }
            } finally {
                preferences.edit().clear().commit()
            }
        }

    /** Cancellation while restoration is queued cannot suppress the replacement durable generation. */
    @Test
    fun cancellationDuringAcknowledgementRestorePreservesPendingWake() =
        runBlocking {
            val nativeReturned = AtomicBoolean(false)
            val postNativeDispatches = AtomicInteger()
            val clearQueued = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            val restoreQueued = CountDownLatch(1)
            val releaseRestore = CountDownLatch(1)
            try {
                withInterceptedStorage("push-wake-cancellation-test", {
                    when {
                        !nativeReturned.get() -> Unit
                        postNativeDispatches.incrementAndGet() == 2 -> {
                            clearQueued.countDown()
                            releaseClear.awaitSignal()
                        }
                        postNativeDispatches.get() == 3 -> {
                            restoreQueued.countDown()
                            releaseRestore.awaitSignal()
                        }
                    }
                }) { storageDispatcher ->
                    withPushWakeFixture(
                        storageDispatcher = storageDispatcher,
                        onCatchUpAccounts = { nativeReturned.set(true) },
                        beforeClose = {
                            releaseClear.countDown()
                            releaseRestore.countDown()
                        },
                    ) { fixture ->
                        fixture.bootstrap()
                        store.recordPendingPushWakeCatchUp()
                        val recovery = async { fixture.awaitPushDrain(100L) }
                        awaitLatch(clearQueued)
                        fixture.onMain { fixture.advanceNetworkIdentity() }
                        releaseClear.countDown()
                        awaitLatch(restoreQueued)
                        recovery.cancel()
                        releaseRestore.countDown()
                        withTimeout(WAIT_MS) { recovery.join() }
                        assertTrue(recovery.isCancelled)
                        assertTrue(store.pushWakeCatchUpPending())
                    }
                }
            } finally {
                releaseClear.countDown()
                releaseRestore.countDown()
            }
        }

    /** A stale FCM wake must not tear down a healthy user-enabled persistent receiver after a failed fetch. */
    @Test
    fun catchUpFailurePreservesKeepConnectedService() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabled(context, true)
            var fetches = 0
            try {
                withPushWakeFixture(
                    nowMs = { recoveryNowMs },
                    onCatchUpAccounts = {
                        fetches++
                        throw IOException("relay unavailable")
                    },
                ) { fixture ->
                    fixture.bootstrap()
                    store.recordPendingPushWakeCatchUp()
                    val generation = store.pendingPushWakeCatchUpGeneration()
                    ShadowLog.clear()
                    PerformanceDiagnostics.start()
                    PushWakeDiagnostics.received(PushWakePriority.High, PushWakePriority.High, deleted = false)
                    val outcome = supervise { fixture.awaitPushDrain(100L) }
                    assertEquals(NotificationRuntimeSupervisionOutcome.Started(1), outcome)
                    assertEquals(1, fetches)
                    assertEquals(generation, store.pendingPushWakeCatchUpGeneration())
                    val diagnostics = ShadowLog.getLogsForTag("WNPerf").map { it.msg }
                    assertTrue(diagnostics.any { "phase=push_attempt_failed" in it })
                    assertFalse(diagnostics.any { "phase=push_attempt_succeeded" in it })
                    assertFalse(
                        shouldStopAfterOneShotForegroundStart(
                            oneShotRequested = true,
                            backgroundConnectionEnabled = fixture.appState.backgroundConnectionEnabled,
                        ),
                    )
                }
            } finally {
                PerformanceDiagnostics.stop()
                PushWakeDiagnostics.complete()
            }
        }

    /** A warm background process must recover from a relay failure before releasing its wake. */
    @Test
    fun warmWakeRetriesFailedFetchAndPostsMessageAndReaction() = runBlocking { assertTransientRecovery(warm = true) }

    /** The same retry contract applies when FCM is the first caller to bootstrap the process. */
    @Test
    fun coldWakeRetriesFailedFetchAndPostsMessageAndReaction() = runBlocking { assertTransientRecovery(warm = false) }

    /** A successful decoy or muted wake needs no visible update and must not trigger retries. */
    @Test
    fun successfulQuietCatchUpCompletesOnceWithoutNotification() =
        runBlocking {
            var fetches = 0
            withPushWakeFixture(nowMs = { recoveryNowMs }, onCatchUpAccounts = { fetches++ }) { fixture ->
                store.recordPendingPushWakeCatchUp()
                var drained: Boolean? = null
                val outcome = supervise { drained = fixture.awaitPushDrain(100L) }
                assertEquals(NotificationRuntimeSupervisionOutcome.Started(1), outcome)
                assertEquals(1, fetches)
                assertEquals(false, drained)
                assertFalse(store.pushWakeCatchUpPending())
                assertTrue(manager.activeNotifications.isEmpty())
            }
        }

    /** Offline catch-up exhausts the existing retry budget and retains the wake for later recovery. */
    @Test
    fun repeatedFetchFailureRetainsDurableWakeAfterFourAttempts() =
        runBlocking {
            var fetches = 0
            withPushWakeFixture(
                nowMs = { recoveryNowMs },
                onCatchUpAccounts = {
                    fetches++
                    throw IOException("relay unavailable")
                },
            ) { fixture ->
                store.recordPendingPushWakeCatchUp()
                val generation = store.pendingPushWakeCatchUpGeneration()
                val outcome = supervise { fixture.awaitPushDrain(100L) }
                assertTrue(outcome is NotificationRuntimeSupervisionOutcome.Exhausted)
                assertEquals(4, fetches)
                assertEquals(generation, store.pendingPushWakeCatchUpGeneration())
                assertTrue(manager.activeNotifications.isEmpty())
            }
        }

    /** Successful work for an older wake must leave a concurrently received wake pending. */
    @Test
    fun newerWakeSurvivesSuccessfulCatchUp() =
        runBlocking {
            withPushWakeFixture(
                nowMs = { recoveryNowMs },
                onCatchUpAccounts = { store.recordPendingPushWakeCatchUp() },
            ) { fixture ->
                store.recordPendingPushWakeCatchUp()
                val generation = store.pendingPushWakeCatchUpGeneration()
                val outcome = supervise { fixture.awaitPushDrain(100L) }
                assertEquals(NotificationRuntimeSupervisionOutcome.Started(1), outcome)
                assertTrue(store.pendingPushWakeCatchUpGeneration() > generation)
            }
        }

    /** Recovers a failed fetch and posts the native activity preview through reaction first-post resolution. */
    private suspend fun assertTransientRecovery(warm: Boolean) {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var fetches = 0
        lateinit var fixture: NotificationBootstrapTestFixture
        fixture =
            NotificationBootstrapTestFixture(
                context,
                pushWakeNowMs = { recoveryNowMs },
                onCatchUpAccounts = {
                    if (++fetches == 1) throw IOException("transient relay failure")
                    fixture.emitNotification()
                    fixture.emitNotification(
                        fixture.update.copy(
                            notificationKey = "reaction:account-a:message-a",
                            reactionEmoji = "👍",
                            previewText = "{\"kind\":1210,\"op\":\"add_member\"}",
                            reactedToPreview = "Alice added Bob",
                        ),
                    )
                },
                emitStartupNotification = false,
            )
        try {
            fixture.useWithWakeCleanup(store) {
                if (warm) fixture.bootstrap()
                store.recordPendingPushWakeCatchUp()
                val outcome = supervise { fixture.awaitPushDrain(1_000L) }
                assertEquals(NotificationRuntimeSupervisionOutcome.Started(2), outcome)
                assertEquals(2, fetches)
                assertFalse(store.pushWakeCatchUpPending())
                awaitMainLooper(WAIT_MS) {
                    manager.activeNotifications
                        .filterNot {
                            it.tag == UserEventNotificationGroup.SUMMARY_TAG &&
                                it.id == UserEventNotificationGroup.SUMMARY_ID
                        }.map { it.id }
                        .toSet() == setOf(0, 1)
                }
                assertActivityReactionNotification()
            }
        } finally {
            manager.cancelAll()
        }
    }

    /** Checks the producer's posted text and channel, so raw kind-1210 fallback cannot pass. */
    private fun assertActivityReactionNotification() {
        val reaction =
            manager.activeNotifications
                .single { it.id == LocalNotificationFormatter.REACTION_NOTIFICATION_ID }
                .notification
        assertEquals(
            "reacted 👍 to: \"Alice added Bob\"",
            reaction.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        assertEquals(NotificationChannelSpec.REACTIONS.id, reaction.channelId)
    }

    /** Keeps production retry limits while removing wall-clock backoff from the regression. */
    private suspend fun supervise(startRuntime: suspend () -> Unit) =
        NotificationRuntimeSupervisor(waitBeforeRetry = { recoveryNowMs += 240_000L })
            .supervise(recoveryAllowed = { true }, startRuntime = startRuntime)

    /** Holds a selected durable dispatch after native success and invalidates its network identity. */
    private fun assertNetworkChangeLeavesWakePending(heldPostNativeDispatch: Int) =
        runBlocking {
            val nativeReturned = AtomicBoolean(false)
            val postNativeDispatches = AtomicInteger()
            val settlementEntered = CountDownLatch(1)
            val releaseSettlement = CountDownLatch(1)
            try {
                withInterceptedStorage("push-wake-settlement-test", {
                    val shouldHold =
                        nativeReturned.get() && postNativeDispatches.incrementAndGet() == heldPostNativeDispatch
                    if (shouldHold) {
                        settlementEntered.countDown()
                        releaseSettlement.awaitSignal()
                    }
                }) { storageDispatcher ->
                    withPushWakeFixture(
                        storageDispatcher = storageDispatcher,
                        onCatchUpAccounts = { nativeReturned.set(true) },
                        beforeClose = { releaseSettlement.countDown() },
                    ) { fixture ->
                        fixture.bootstrap()
                        store.recordPendingPushWakeCatchUp()
                        val recovery = async { runCatching { fixture.awaitPushDrain(100L) } }
                        awaitLatch(settlementEntered)
                        fixture.onMain { fixture.advanceNetworkIdentity() }
                        releaseSettlement.countDown()
                        assertTrue(withTimeout(WAIT_MS) { recovery.await() }.isFailure)
                        assertTrue(store.pushWakeCatchUpPending())
                        assertFalse(fixture.startupRelayCatchUpRecorded())
                    }
                }
            } finally {
                releaseSettlement.countDown()
            }
        }

    private suspend fun NotificationBootstrapTestFixture.runPushWakeRecovery() {
        runWithMainLooperPumping { appState.runPushWakeRecoveryAttempt() }
    }

    private suspend fun awaitLatch(latch: CountDownLatch) = awaitConditionPolling(WAIT_MS) { latch.count == 0L }

    private suspend fun withPushWakeFixture(
        wakeStore: PushTokenStore = store,
        nowMs: () -> Long = System::currentTimeMillis,
        storageDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onCatchUpAccounts: (() -> Unit)? = null,
        beforeClose: () -> Unit = {},
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        NotificationBootstrapTestFixture(
            context = context,
            pushWakeNowMs = nowMs,
            pushWakeStorageDispatcher = storageDispatcher,
            onCatchUpAccounts = onCatchUpAccounts,
            emitStartupNotification = false,
        ).useWithWakeCleanup(wakeStore, beforeClose, block)
    }

    private suspend fun NotificationBootstrapTestFixture.useWithWakeCleanup(
        wakeStore: PushTokenStore,
        beforeClose: () -> Unit = {},
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        try {
            block(this)
        } finally {
            try {
                beforeClose()
            } finally {
                wakeStore.clearPendingPushWakeCatchUp()
                close()
            }
        }
    }

    private suspend fun withInterceptedStorage(
        threadName: String,
        onDispatch: () -> Unit,
        block: suspend (CoroutineDispatcher) -> Unit,
    ) {
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, threadName) }
        val delegate = executor.asCoroutineDispatcher()
        val dispatcher =
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    delegate.dispatch(context) {
                        onDispatch()
                        block.run()
                    }
                }
            }
        try {
            block(dispatcher)
        } finally {
            delegate.close()
            executor.shutdownNow()
        }
    }

    /** Blocks immediately after the observed marker clear has committed. */
    private class BlockingClearCommitPreferences(
        private val delegate: SharedPreferences,
        private val clearCommitted: CountDownLatch,
        private val releaseClear: CountDownLatch,
    ) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                private var clearingObservedGeneration = false

                override fun remove(key: String?): SharedPreferences.Editor {
                    if (key == "pending_push_wake_catch_up_generation") clearingObservedGeneration = true
                    editor.remove(key)
                    return this
                }

                override fun commit(): Boolean {
                    val committed = editor.commit()
                    if (clearingObservedGeneration) {
                        clearCommitted.countDown()
                        releaseClear.awaitSignal()
                    }
                    return committed
                }
            }
        }
    }

    private companion object {
        const val WAIT_MS = 5_000L
    }
}
