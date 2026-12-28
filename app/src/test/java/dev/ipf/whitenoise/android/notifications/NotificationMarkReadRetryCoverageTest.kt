package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.eraseEveryAccount
import dev.ipf.whitenoise.android.state.isNotificationMarkReadRetrySuppressed
import dev.ipf.whitenoise.android.state.markNotificationMessageReadIfAllowed
import dev.ipf.whitenoise.android.state.withRevokedPinnedTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies that a transient mark-read failure after an accepted notification Reply or
 * Quick-Reaction enqueues a durable cursor-only [NotificationMarkReadWorker] retry
 * (`dismissCard = false`) rather than silently dropping the read-cursor update, and that
 * executing the persisted retry recovers the cursor without dismissing newer cards (#5389).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.WorkerHostTestApplication::class)
class NotificationMarkReadRetryCoverageTest {
    private lateinit var realContext: Context
    private lateinit var cipher: NotificationReplyCipher

    @Volatile
    private var markReadFailure: Throwable? = null

    @Volatile
    private var onMarkReadAttempt: (() -> Unit)? = null

    @Volatile
    private var runtimeStartHook: (() -> Unit)? = null

    @Volatile
    private var onReactHook: (() -> Unit)? = null

    private lateinit var fixture: NotificationBootstrapTestFixture
    private lateinit var workerContext: NotificationWorkerTestApplication

    /** Initializes WorkManager and locks the host app state so queued work stays unfinished. */
    @Before
    fun setUp() {
        NotificationReplyDismissTiming.retryDelayMillis = 1L
        NotificationReplyDismissTiming.settleMillis = 1L
        NotificationReplyDismissTiming.nowMillis = ShadowSystemClock::currentTimeMillis
        realContext = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(realContext)
        // Prevent synchronous test WorkManager from starting a real runtime on the host application.
        (realContext.applicationContext as? WhiteNoiseApplication)?.appState?.setAppLockScreenVisibleForTest(true)
        cipher = seedNotificationReplyCipherForTests()
        initializeFixture()
    }

    /** Creates a worker with a selectable dispatcher for the fake notification receiver. */
    private fun initializeFixture(notificationDispatcher: CoroutineDispatcher = Dispatchers.IO) {
        fixture =
            NotificationBootstrapTestFixture(
                context = realContext,
                accounts =
                    listOf(
                        signingAccount(ACCOUNT_A, "aa".repeat(32)),
                        signingAccount(ACCOUNT_B, "bb".repeat(32)),
                    ),
                onSendText = { _, _, _ -> sentSummary() },
                onReactToMessage = {
                    onReactHook?.invoke()
                    sentSummary()
                },
                onRuntimeStart = { runtimeStartHook?.invoke() },
                onMarkTimelineMessageRead = {
                    onMarkReadAttempt?.invoke()
                    markReadFailure?.let { throw it }
                    null
                },
                notificationDispatcher = notificationDispatcher,
            )
        workerContext = NotificationWorkerTestApplication(realContext, fixture.appState)
    }

    /** Restores shared test timing hooks, host app-lock state, and the fixture. */
    @After
    fun tearDown() {
        NotificationReplyDismissTiming.retryDelayMillis = REPLY_DISMISS_RETRY_DELAY_MS
        NotificationReplyDismissTiming.settleMillis = REPLY_DISMISS_SETTLE_MS
        NotificationReplyDismissTiming.nowMillis = System::currentTimeMillis
        (realContext.applicationContext as? WhiteNoiseApplication)?.appState?.setAppLockScreenVisibleForTest(false)
        if (::fixture.isInitialized) fixture.close()
    }

    /** Transient reply mark-read failure enqueues a cursor-only retry that later recovers without card dismissal. */
    @Test
    fun replyTransientMarkReadFailureEnqueuesCursorOnlyRetryAndRecoversWithoutDismissingNewerCards() =
        runTest {
            fixture.bootstrap()
            markReadFailure = IllegalStateException("storage busy")
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val workId = UUID.randomUUID()
            val worker = buildReplyWorker(action, workId, text = "on my way")

            val result = pumpingMainLooper { worker.doWork() }

            assertEquals(Result.success(), result)
            assertEquals(1, fixture.sendTextCalls.get())
            assertEquals(1, fixture.markReadCalls.get())
            val persistedInput = assertCursorOnlyRetryEnqueued(action)

            markReadFailure = null
            assertPersistedCursorRetryRecoversWithoutDismissingNewerCards(action, persistedInput)
        }

    /** Transient reaction mark-read failure enqueues a cursor-only retry that later recovers without card dismissal. */
    @Test
    fun quickReactionTransientMarkReadFailureEnqueuesCursorOnlyRetryAndRecoversWithoutDismissingNewerCards() =
        runTest {
            fixture.bootstrap()
            markReadFailure = IllegalStateException("storage busy")
            val action = testNotificationAction(NotificationActionKind.REACT)
            val workId = UUID.randomUUID()
            val worker = buildReactionWorker(action, workId, reaction = "👍")

            val result = pumpingMainLooper { worker.doWork() }

            assertEquals(Result.success(), result)
            assertEquals(1, fixture.reactToMessageCalls.get())
            assertEquals(1, fixture.markReadCalls.get())
            val persistedInput = assertCursorOnlyRetryEnqueued(action)

            markReadFailure = null
            assertPersistedCursorRetryRecoversWithoutDismissingNewerCards(action, persistedInput)
        }

    /** A sibling notification posted while post-reply mark-read runs is spared by reply cleanup. */
    @Test
    fun replyCleanupPreservesSiblingNotificationArrivingDuringMarkReadRetryEnqueue() =
        runTest {
            fixture.bootstrap()
            markReadFailure = IllegalStateException("storage busy")
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val manager = notificationManagerWithChannel()
            val siblingKey =
                LocalNotificationFormatter.reactionDismissalKey(action.target.accountRef, action.target.groupIdHex)
            onMarkReadAttempt = {
                ShadowSystemClock.advanceBy(1, TimeUnit.SECONDS)
                manager.notify(siblingKey.tag, siblingKey.id, conversationCard(realContext, NEWER_MESSAGE_ID_HEX))
            }
            try {
                val workId = UUID.randomUUID()
                val result = pumpingMainLooper { buildReplyWorker(action, workId, text = "hi").doWork() }

                assertEquals(Result.success(), result)
                assertCursorOnlyRetryEnqueued(action)
                assertTrue(
                    "sibling posted during post-reply mark-read must survive reply cleanup",
                    manager.activeNotifications.any { it.tag == siblingKey.tag && it.id == siblingKey.id },
                )
            } finally {
                manager.cancelAll()
            }
        }

    /** An already-committed reply replay whose runtime start fails clears the client and queues a cursor retry. */
    @Test
    fun replayedReplyEnqueuesCursorOnlyRetryWhenRuntimeStartFails() =
        runTest {
            runtimeStartHook = { throw IllegalStateException("runtime start unavailable") }
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            NotificationReplyCompletionStore.create(realContext).markCompleted(completionKey)
            val worker = buildReplyWorker(action, workId, text = "replayed")

            val result = pumpingMainLooper { worker.doWork() }

            assertEquals(Result.success(), result)
            assertEquals(0, fixture.sendTextCalls.get())
            assertEquals(0, fixture.markReadCalls.get())
            assertCursorOnlyRetryEnqueued(action)
        }

    /** Stopped workers do not enqueue new follow-up mark-read work after a transient failure. */
    @Test
    fun markReadAfterSendSkipsRetryEnqueueWhenWorkerStopped() =
        runTest {
            fixture.bootstrap()
            markReadFailure = IllegalStateException("storage busy")
            val stoppedAction = testNotificationAction(NotificationActionKind.REACT)

            val stoppedHandled =
                pumpingMainLooper {
                    markReadAfterNotificationSend(
                        context = workerContext,
                        appState = fixture.appState,
                        action = stoppedAction,
                        allowRetryEnqueue = { false },
                    )
                }

            assertFalse("stopped worker must not enqueue follow-up mark-read work", stoppedHandled)
            assertNoCursorRetryEnqueued(stoppedAction)
        }

    /** Wiping active account A suppresses A's retry while B's App-Lock-blocked reaction retry still queues. */
    @Test
    fun wipeOfActiveAccountDoesNotSuppressSecondaryAccountCursorRetry() =
        runTest {
            fixture.bootstrap()
            val accountAAction = testNotificationAction(NotificationActionKind.REACT, accountRef = ACCOUNT_A)
            val accountBAction =
                testNotificationAction(
                    kind = NotificationActionKind.REACT,
                    accountRef = ACCOUNT_B,
                    messageIdHex = "22".repeat(32),
                )
            val reactionInFlight = CountDownLatch(1)
            val releaseReaction = CountDownLatch(1)
            onReactHook = {
                reactionInFlight.countDown()
                check(releaseReaction.await(10, TimeUnit.SECONDS)) { "timed out waiting for active wipe setup" }
            }

            pumpingMainLooper {
                coroutineScope {
                    val bWork =
                        async(Dispatchers.Default) {
                            buildReactionWorker(accountBAction, UUID.randomUUID(), reaction = "👍").doWork()
                        }
                    try {
                        assertTrue("reaction worker must reach MDK send", reactionInFlight.await(10, TimeUnit.SECONDS))
                        fixture.appState.withRevokedPinnedTarget(ACCOUNT_A) {
                            fixture.appState.networkNotificationRecoverySuppressed = true
                            fixture.appState.setAppLockScreenVisibleForTest(true)
                            try {
                                releaseReaction.countDown()
                                assertEquals(Result.success(), bWork.await())
                                assertEquals(1, fixture.reactToMessageCalls.get())
                                assertEquals(0, fixture.markReadCalls.get())
                                assertCursorOnlyRetryEnqueued(accountBAction)

                                val aHandled =
                                    markReadAfterNotificationSend(workerContext, fixture.appState, accountAAction)
                                assertFalse("departing account A must not enqueue follow-up mark-read work", aHandled)
                                assertNoCursorRetryEnqueued(accountAAction)
                            } finally {
                                fixture.appState.networkNotificationRecoverySuppressed = false
                            }
                        }
                    } finally {
                        releaseReaction.countDown()
                    }
                }
            }

            // Suppression clears cleanly even when a teardown bracket throws before completion.
            pumpingMainLooper {
                runCatching {
                    fixture.appState.withRevokedPinnedTarget(ACCOUNT_A) {
                        throw IllegalStateException("wipe aborted")
                    }
                }
                assertFalse(fixture.appState.isNotificationMarkReadRetrySuppressed(ACCOUNT_A))
            }
        }

    /** Full erase-all-app-data suppresses retries for every account and clears suppression on exit. */
    @Test
    fun eraseAllAppDataSuppressesRetriesForEveryAccountAndClearsOnExit() =
        runTest {
            fixture.bootstrap()
            fixture.appState.setAppLockScreenVisibleForTest(true)
            val accountAAction = testNotificationAction(NotificationActionKind.REPLY, accountRef = ACCOUNT_A)
            val accountBAction =
                testNotificationAction(
                    kind = NotificationActionKind.REACT,
                    accountRef = ACCOUNT_B,
                    messageIdHex = "33".repeat(32),
                )

            pumpingMainLooper {
                fixture.appState.eraseEveryAccount(
                    wipe = { account ->
                        if (account.label == ACCOUNT_B) {
                            assertFalse(markReadAfterNotificationSend(workerContext, fixture.appState, accountAAction))
                            assertFalse(markReadAfterNotificationSend(workerContext, fixture.appState, accountBAction))
                        }
                        null
                    },
                )
                assertFalse(fixture.appState.isNotificationMarkReadRetrySuppressed(ACCOUNT_A))
                assertFalse(fixture.appState.isNotificationMarkReadRetrySuppressed(ACCOUNT_B))
            }
            assertNoCursorRetryEnqueued(accountAAction)
            assertNoCursorRetryEnqueued(accountBAction)

            fixture.appState.eraseAllAppData.running = true
            try {
                assertFalse(
                    pumpingMainLooper {
                        markReadAfterNotificationSend(workerContext, fixture.appState, accountBAction)
                    },
                )
                assertNoCursorRetryEnqueued(accountBAction)
            } finally {
                fixture.appState.eraseAllAppData.running = false
            }
        }

    /** A signed-out or removed account in a loaded inventory stays suppressed without affecting other accounts. */
    @Test
    fun signedOutOrRemovedAccountInLoadedInventorySuppressesRetryWithoutAffectingOtherAccount() =
        runTest {
            fixture.bootstrap()
            fixture.appState.setAppLockScreenVisibleForTest(true)
            val accountAAction = testNotificationAction(NotificationActionKind.REPLY, accountRef = ACCOUNT_A)
            val accountBAction =
                testNotificationAction(
                    kind = NotificationActionKind.REACT,
                    accountRef = ACCOUNT_B,
                    messageIdHex = "44".repeat(32),
                )

            pumpingMainLooper {
                fixture.appState.publishRefreshedAccountList(
                    kotlin.Result.success(
                        listOf(
                            signingAccount(ACCOUNT_A, "aa".repeat(32), signedOut = true),
                            signingAccount(ACCOUNT_B, "bb".repeat(32)),
                        ),
                    ),
                )
                assertFalse(markReadAfterNotificationSend(workerContext, fixture.appState, accountAAction))
                assertTrue(markReadAfterNotificationSend(workerContext, fixture.appState, accountBAction))
            }
            assertNoCursorRetryEnqueued(accountAAction)
            assertCursorOnlyRetryEnqueued(accountBAction)
        }

    /** App Lock engaging during runtime startup defers on the lock budget without burning failure attempts. */
    @Test
    fun markReadWorkerDefersOnLockBudgetWhenAppLockEngagesDuringRuntimeStart() =
        runBlocking {
            fixture.close()
            // Attach the fake receiver on the same looper that drives the bootstrap deadline.
            initializeFixture(notificationDispatcher = Dispatchers.Main.immediate)
            runtimeStartHook = { fixture.appState.setAppLockScreenVisibleForTest(true) }
            val workId = UUID.randomUUID()
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val worker = buildMarkReadWorker(NotificationActionWorkData.encode(action), workId)

            // Pace the paused main looper with real IO so virtual time cannot expire bootstrap first.
            val result = withTimeout(30_000L) { pumpingMainLooper { worker.doWork() } }

            assertEquals(1, fixture.runtimeStartCalls.get())
            assertFalse(fixture.appState.appLock.notificationActionsAllowed)
            assertTrue(fixture.appState.bootstrapCompleted)
            assertTrue(fixture.appState.appLock.screenVisible)
            assertEquals(Result.retry(), result)
            assertEquals(0, fixture.markReadCalls.get())
            assertEquals(
                0,
                NotificationActionRetryStore.create(realContext).operationFailureCount(workId.toString()),
            )
        }

    /** Invalid targets never enqueue a cursor-only retry worker after a send. */
    @Test
    fun markReadAfterSendDoesNotEnqueueRetryForInvalidTarget() =
        runTest {
            fixture.bootstrap()
            val invalidActions =
                listOf(
                    testNotificationAction(NotificationActionKind.REPLY, messageIdHex = "not-a-hex-id"),
                    testNotificationAction(NotificationActionKind.REPLY, accountRef = "   "),
                    testNotificationAction(NotificationActionKind.REACT, groupIdHex = ""),
                )

            invalidActions.forEach { action ->
                val handled =
                    pumpingMainLooper {
                        markReadAfterNotificationSend(workerContext, fixture.appState, action)
                    }
                assertFalse("invalid target must not report success or enqueue retry", handled)
                assertNoCursorRetryEnqueued(action)
            }
            assertEquals(0, fixture.markReadCalls.get())
        }

    /** A successful immediate mark-read does not enqueue a redundant follow-up worker. */
    @Test
    fun markReadAfterSendDoesNotEnqueueRetryWhenImmediateMarkReadSucceeds() =
        runTest {
            fixture.bootstrap()
            val action = testNotificationAction(NotificationActionKind.REPLY)

            val handled =
                pumpingMainLooper {
                    markReadAfterNotificationSend(workerContext, fixture.appState, action)
                }

            assertTrue(handled)
            assertEquals(1, fixture.markReadCalls.get())
            assertNoCursorRetryEnqueued(action)
        }

    /** App Lock denial after a send enqueues a cursor-only retry without touching the engine. */
    @Test
    fun markReadAfterSendEnqueuesCursorOnlyRetryWhenAppLockDeniesAdmission() =
        runTest {
            fixture.bootstrap()
            fixture.appState.setAppLockScreenVisibleForTest(true)
            val action = testNotificationAction(NotificationActionKind.REACT)

            val handled =
                pumpingMainLooper {
                    markReadAfterNotificationSend(workerContext, fixture.appState, action)
                }

            assertTrue(handled)
            assertEquals(0, fixture.markReadCalls.get())
            assertCursorOnlyRetryEnqueued(action)
        }

    /** Coroutine cancellation propagates out of mark-read without enqueuing a retry worker. */
    @Test
    fun markReadAfterSendPropagatesCancellationWithoutEnqueuingRetry() =
        runTest {
            fixture.bootstrap()
            markReadFailure = CancellationException("cancelled")
            val action = testNotificationAction(NotificationActionKind.REPLY)

            val outcome =
                pumpingMainLooper {
                    runCatching { markReadAfterNotificationSend(workerContext, fixture.appState, action) }
                }

            assertTrue(
                "cancellation must propagate instead of enqueuing a retry",
                outcome.exceptionOrNull() is CancellationException,
            )
            assertNoCursorRetryEnqueued(action)
        }

    /** Direct outcome classification separates Marked, Locked, RetryableFailure, and Invalid. */
    @Test
    fun markNotificationMessageReadIfAllowedReturnsDistinctOutcomes() =
        runTest {
            fixture.bootstrap()
            val account = "account-a"
            val group = "cd".repeat(32)
            val message = "ef".repeat(32)

            assertEquals(
                NotificationMarkReadOutcome.Invalid,
                pumpingMainLooper { fixture.appState.markNotificationMessageReadIfAllowed(account, group, "bad-id") },
            )
            assertEquals(
                NotificationMarkReadOutcome.Invalid,
                pumpingMainLooper { fixture.appState.markNotificationMessageReadIfAllowed(" ", group, message) },
            )
            assertEquals(
                NotificationMarkReadOutcome.Invalid,
                pumpingMainLooper { fixture.appState.markNotificationMessageReadIfAllowed(account, "", message) },
            )

            fixture.appState.setAppLockScreenVisibleForTest(true)
            assertEquals(
                NotificationMarkReadOutcome.RetryableOrLocked.Locked,
                pumpingMainLooper { fixture.appState.markNotificationMessageReadIfAllowed(account, group, message) },
            )
            fixture.appState.setAppLockScreenVisibleForTest(false)

            markReadFailure = IllegalStateException("storage busy")
            assertEquals(
                NotificationMarkReadOutcome.RetryableOrLocked.RetryableFailure,
                pumpingMainLooper { fixture.appState.markNotificationMessageReadIfAllowed(account, group, message) },
            )

            markReadFailure = null
            assertEquals(
                NotificationMarkReadOutcome.Marked,
                pumpingMainLooper { fixture.appState.markNotificationMessageReadIfAllowed(account, group, message) },
            )
        }

    /** Malformed message IDs fail immediately when unlocked, behind App Lock, or when runtime startup fails. */
    @Test
    fun markReadWorkerFailsImmediatelyForInvalidTargetAcrossLockAndStartupStates() =
        runTest {
            val invalidAction = testNotificationAction(NotificationActionKind.MARK_READ, messageIdHex = "not-hex")

            fixture.appState.setAppLockScreenVisibleForTest(true)
            val lockedWorkId = UUID.randomUUID()
            val lockedResult =
                pumpingMainLooper {
                    buildMarkReadWorker(NotificationActionWorkData.encode(invalidAction), lockedWorkId).doWork()
                }
            assertEquals("invalid input must fail instead of deferring behind App Lock", Result.failure(), lockedResult)

            fixture.appState.setAppLockScreenVisibleForTest(false)
            runtimeStartHook = { throw IllegalStateException("runtime start unavailable") }
            val startupFailWorkId = UUID.randomUUID()
            val startupFailResult =
                pumpingMainLooper {
                    buildMarkReadWorker(NotificationActionWorkData.encode(invalidAction), startupFailWorkId).doWork()
                }
            assertEquals(
                "invalid input must fail without starting runtime or burning attempts",
                Result.failure(),
                startupFailResult,
            )
            assertEquals(0, fixture.markReadCalls.get())
            assertEquals(
                0,
                NotificationActionRetryStore.create(realContext).operationFailureCount(startupFailWorkId.toString()),
            )
        }

    /** Verifies one unfinished cursor-only WorkSpec is persisted with MARK_READ action and dismiss_card = false. */
    @SuppressLint("RestrictedApi")
    private fun assertCursorOnlyRetryEnqueued(action: NotificationAction): Data {
        val expectedReadAction = action.copy(kind = NotificationActionKind.MARK_READ)
        val cursorWorkName =
            NotificationMarkReadWorker.notificationMarkReadWorkName(expectedReadAction, dismissCard = false)
        val dismissWorkName =
            NotificationMarkReadWorker.notificationMarkReadWorkName(expectedReadAction, dismissCard = true)
        val workManager = WorkManager.getInstance(realContext)
        val cursorInfos = workManager.getWorkInfosForUniqueWork(cursorWorkName).get()
        val unfinished = cursorInfos.filterNot { it.state.isFinished }
        assertEquals("transient mark-read failure must enqueue one unfinished cursor-only retry", 1, unfinished.size)
        assertEquals(
            "post-send mark-read retry must not enqueue card-dismissing work",
            0,
            workManager.getWorkInfosForUniqueWork(dismissWorkName).get().size,
        )
        val spec =
            (workManager as WorkManagerImpl)
                .workDatabase
                .workSpecDao()
                .getWorkSpec(unfinished.single().id.toString())
        assertNotNull("persisted cursor retry WorkSpec must exist", spec)
        val persisted = requireNotNull(spec)
        assertEquals(NotificationMarkReadWorker::class.java.name, persisted.workerClassName)
        assertEquals(expectedReadAction, NotificationActionWorkData.decode(persisted.input))
        assertFalse(
            "persisted retry input must keep dismiss_card = false",
            persisted.input.getBoolean("dismiss_card", true),
        )
        return persisted.input
    }

    /** Verifies that no cursor-only retry work was enqueued for [action]. */
    private fun assertNoCursorRetryEnqueued(action: NotificationAction) {
        val readAction = action.copy(kind = NotificationActionKind.MARK_READ)
        val workName = NotificationMarkReadWorker.notificationMarkReadWorkName(readAction, dismissCard = false)
        assertEquals(
            0,
            WorkManager
                .getInstance(realContext)
                .getWorkInfosForUniqueWork(workName)
                .get()
                .size,
        )
    }

    /** Executes [persistedInput] after recovery and verifies both a newer conversation card and sibling survive. */
    private suspend fun assertPersistedCursorRetryRecoversWithoutDismissingNewerCards(
        originalAction: NotificationAction,
        persistedInput: Data,
    ) {
        val manager = notificationManagerWithChannel()
        val siblingKey =
            LocalNotificationFormatter.reactionDismissalKey(
                originalAction.target.accountRef,
                originalAction.target.groupIdHex,
            )
        manager.notify(
            originalAction.notificationTag,
            originalAction.notificationId,
            conversationCard(realContext, NEWER_MESSAGE_ID_HEX),
        )
        manager.notify(siblingKey.tag, siblingKey.id, conversationCard(realContext, NEWER_MESSAGE_ID_HEX))
        try {
            val markReadCallsBefore = fixture.markReadCalls.get()
            val retryResult = pumpingMainLooper { buildMarkReadWorker(persistedInput).doWork() }

            assertEquals(Result.success(), retryResult)
            assertEquals(markReadCallsBefore + 1, fixture.markReadCalls.get())
            assertTrue(
                "cursor-only retry must preserve a newer conversation card",
                manager.activeNotifications.any {
                    it.tag == originalAction.notificationTag && it.id == originalAction.notificationId
                },
            )
            assertTrue(
                "cursor-only retry must preserve an active sibling notification",
                manager.activeNotifications.any { it.tag == siblingKey.tag && it.id == siblingKey.id },
            )
        } finally {
            manager.cancelAll()
        }
    }

    /** Ensures the test notification channel exists and returns the system [NotificationManager]. */
    private fun notificationManagerWithChannel(): NotificationManager {
        val manager = realContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(TEST_CHANNEL_ID, "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
        return manager
    }

    /** Builds a [NotificationReplyWorker] wired to the fixture application context. */
    private fun buildReplyWorker(
        action: NotificationAction,
        workId: UUID,
        text: String,
    ): NotificationReplyWorker =
        TestListenableWorkerBuilder
            .from<NotificationReplyWorker>(workerContext, NotificationReplyWorker::class.java)
            .setId(workId)
            .setInputData(
                NotificationReplyWorker.notificationReplyInputData(
                    action = action,
                    encryptedReply = cipher.encrypt(text, workId, action),
                ),
            ).build()

    /** Builds a [NotificationReactionWorker] wired to the fixture application context. */
    private fun buildReactionWorker(
        action: NotificationAction,
        workId: UUID,
        reaction: String,
    ): NotificationReactionWorker =
        TestListenableWorkerBuilder
            .from<NotificationReactionWorker>(workerContext, NotificationReactionWorker::class.java)
            .setId(workId)
            .setInputData(
                NotificationReactionWorker.reactionInputData(
                    action = action,
                    encryptedReaction = cipher.encrypt(reaction, workId, action),
                    actionStartedAtMs = System.currentTimeMillis(),
                ),
            ).build()

    /** Builds a [NotificationMarkReadWorker] wired to the fixture application context. */
    private fun buildMarkReadWorker(
        inputData: Data,
        workId: UUID? = null,
    ): NotificationMarkReadWorker {
        val builder =
            TestListenableWorkerBuilder
                .from<NotificationMarkReadWorker>(workerContext, NotificationMarkReadWorker::class.java)
                .setInputData(inputData)
        if (workId != null) builder.setId(workId)
        return builder.build()
    }
}

private const val ACCOUNT_A = "account-a"
private const val ACCOUNT_B = "account-b"
private const val TEST_CHANNEL_ID = "mark-read-retry-test"
private val NEWER_MESSAGE_ID_HEX = "99".repeat(32)

/** Builds a synthetic conversation card stamped with [messageIdHex]. */
private fun conversationCard(
    context: Context,
    messageIdHex: String,
): Notification =
    NotificationCompat
        .Builder(context, TEST_CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setStyle(
            NotificationCompat
                .MessagingStyle(Person.Builder().setName("Me").build())
                .addMessage("newer message", 2_000L, Person.Builder().setName("Alice").build()),
        ).addExtras(
            Bundle().apply {
                putString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX, messageIdHex)
            },
        ).build()

/** Builds a local-signing test account with [label], [accountIdHex], and [signedOut] status. */
private fun signingAccount(
    label: String = ACCOUNT_A,
    accountIdHex: String = "aa".repeat(32),
    signedOut: Boolean = false,
) = AccountSummaryFfi(
    label = label,
    accountIdHex = accountIdHex,
    localSigning = true,
    externalSigning = false,
    signedOut = signedOut,
    running = !signedOut,
    unlinked = false,
)

/** Builds a published MDK send summary for reply and reaction worker tests. */
private fun sentSummary() =
    SendSummaryFfi(
        published = 1u,
        messageIds = listOf("ab".repeat(32)),
        acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
        maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
    )
