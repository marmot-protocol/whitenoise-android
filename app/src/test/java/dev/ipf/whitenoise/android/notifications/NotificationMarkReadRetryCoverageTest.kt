package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.NotificationReplySendClock
import dev.ipf.whitenoise.android.state.markNotificationMessageReadIfAllowed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies that a transient mark-read failure after an accepted notification Reply or
 * Quick-Reaction enqueues a durable cursor-only [NotificationMarkReadWorker] retry
 * (`dismissCard = false`) rather than silently dropping the read-cursor update (#5389).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationMarkReadRetryCoverageTest {
    private lateinit var realContext: Context
    private lateinit var cipher: NotificationReplyCipher

    @Volatile
    private var markReadFailure: Throwable? = null

    @Volatile
    private var runtimeStartHook: (() -> Unit)? = null

    private lateinit var fixture: NotificationBootstrapTestFixture
    private lateinit var workerContext: NotificationWorkerTestApplication

    @Before
    fun setUp() {
        NotificationReplyDismissTiming.retryDelayMillis = 1L
        NotificationReplyDismissTiming.settleMillis = 1L
        val sendClock = AtomicLong(System.currentTimeMillis())
        NotificationReplySendClock.nowMillis = { sendClock.addAndGet(1_000L) }
        realContext = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(realContext)
        cipher = seedNotificationReplyCipherForTests()
        fixture =
            NotificationBootstrapTestFixture(
                context = realContext,
                accounts = listOf(signingAccount()),
                onSendText = { _, _, _ -> sentSummary() },
                onReactToMessage = { sentSummary() },
                onRuntimeStart = { runtimeStartHook?.invoke() },
                onMarkTimelineMessageRead = {
                    markReadFailure?.let { throw it }
                    null
                },
            )
        workerContext = NotificationWorkerTestApplication(realContext, fixture.appState)
    }

    @After
    fun tearDown() {
        NotificationReplyDismissTiming.retryDelayMillis = REPLY_DISMISS_RETRY_DELAY_MS
        NotificationReplyDismissTiming.settleMillis = REPLY_DISMISS_SETTLE_MS
        NotificationReplySendClock.nowMillis = System::currentTimeMillis
        if (::fixture.isInitialized) fixture.close()
    }

    /** A transient native mark-read error after an accepted Reply enqueues a cursor-only retry. */
    @Test
    fun replyTransientMarkReadFailureEnqueuesCursorOnlyRetryWorker() =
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
            assertCursorOnlyRetryEnqueued(action)
        }

    /** A transient native mark-read error after an accepted Quick-Reaction enqueues a cursor-only retry. */
    @Test
    fun quickReactionTransientMarkReadFailureEnqueuesCursorOnlyRetryWorker() =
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
            assertCursorOnlyRetryEnqueued(action)
        }

    /** An already-committed reply replay whose runtime start fails still enqueues a cursor-only retry. */
    @Test
    fun replayedReplyEnqueuesCursorOnlyRetryWhenRuntimeStartFails() =
        runTest {
            runtimeStartHook = { throw IllegalStateException("runtime start unavailable") }
            markReadFailure = IllegalStateException("runtime not started")
            val action = testNotificationAction(NotificationActionKind.REPLY)
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            NotificationReplyCompletionStore.create(realContext).markCompleted(completionKey)
            val worker = buildReplyWorker(action, workId, text = "replayed")

            val result = pumpingMainLooper { worker.doWork() }

            assertEquals(Result.success(), result)
            assertEquals(0, fixture.sendTextCalls.get())
            assertEquals(1, fixture.markReadCalls.get())
            assertCursorOnlyRetryEnqueued(action)
        }

    /** App Lock engaging during runtime startup defers on the lock budget without burning failure attempts. */
    @Test
    fun markReadWorkerDefersOnLockBudgetWhenAppLockEngagesDuringRuntimeStart() =
        runTest {
            runtimeStartHook = { fixture.appState.setAppLockScreenVisibleForTest(true) }
            val workId = UUID.randomUUID()
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val worker =
                TestListenableWorkerBuilder
                    .from<NotificationMarkReadWorker>(workerContext, NotificationMarkReadWorker::class.java)
                    .setId(workId)
                    .setInputData(NotificationActionWorkData.encode(action))
                    .build()

            val result = pumpingMainLooper { worker.doWork() }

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
                val readAction = action.copy(kind = NotificationActionKind.MARK_READ)
                assertEquals(
                    0,
                    WorkManager
                        .getInstance(realContext)
                        .getWorkInfosForUniqueWork(
                            NotificationMarkReadWorker.notificationMarkReadWorkName(readAction, dismissCard = false),
                        ).get()
                        .size,
                )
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
            val readAction = action.copy(kind = NotificationActionKind.MARK_READ)
            assertEquals(
                0,
                WorkManager
                    .getInstance(realContext)
                    .getWorkInfosForUniqueWork(
                        NotificationMarkReadWorker.notificationMarkReadWorkName(readAction, dismissCard = false),
                    ).get()
                    .size,
            )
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
            val readAction = action.copy(kind = NotificationActionKind.MARK_READ)
            assertEquals(
                0,
                WorkManager
                    .getInstance(realContext)
                    .getWorkInfosForUniqueWork(
                        NotificationMarkReadWorker.notificationMarkReadWorkName(readAction, dismissCard = false),
                    ).get()
                    .size,
            )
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

    /** A mark-read worker with a malformed message ID fails immediately without burning retry attempts. */
    @Test
    fun markReadWorkerFailsImmediatelyForInvalidTargetWithoutBurningRetries() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            val invalidAction = testNotificationAction(NotificationActionKind.MARK_READ, messageIdHex = "not-hex")
            val worker =
                TestListenableWorkerBuilder
                    .from<NotificationMarkReadWorker>(workerContext, NotificationMarkReadWorker::class.java)
                    .setId(workId)
                    .setInputData(NotificationActionWorkData.encode(invalidAction))
                    .build()

            val result = pumpingMainLooper { worker.doWork() }

            assertEquals(Result.failure(), result)
            assertEquals(0, fixture.markReadCalls.get())
            assertEquals(
                0,
                NotificationActionRetryStore.create(realContext).operationFailureCount(workId.toString()),
            )
        }

    /** A follow-up cursor-only worker updates the read cursor without dismissing an active card. */
    @Test
    fun cursorOnlyFollowUpWorkerMarksMessageReadWithoutDismissingNewerCard() =
        runTest {
            fixture.bootstrap()
            val action = testNotificationAction(NotificationActionKind.MARK_READ)
            val manager = realContext.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel("mark-read-retry-test", "Test", NotificationManager.IMPORTANCE_DEFAULT),
            )
            manager.notify(action.notificationTag, action.notificationId, conversationCard(action))
            try {
                val request = NotificationMarkReadWorker.notificationMarkReadRequest(action, dismissCard = false)
                val worker =
                    TestListenableWorkerBuilder
                        .from<NotificationMarkReadWorker>(workerContext, NotificationMarkReadWorker::class.java)
                        .setInputData(request.workSpec.input)
                        .build()

                val result = pumpingMainLooper { worker.doWork() }

                assertEquals(Result.success(), result)
                assertEquals(1, fixture.markReadCalls.get())
                assertTrue(
                    "cursor-only retry must not dismiss an active notification card",
                    manager.activeNotifications.any {
                        it.tag == action.notificationTag && it.id == action.notificationId
                    },
                )
            } finally {
                manager.cancelAll()
            }
        }

    private fun assertCursorOnlyRetryEnqueued(action: NotificationAction) {
        val readAction = action.copy(kind = NotificationActionKind.MARK_READ)
        val cursorWorkName = NotificationMarkReadWorker.notificationMarkReadWorkName(readAction, dismissCard = false)
        val dismissWorkName = NotificationMarkReadWorker.notificationMarkReadWorkName(readAction, dismissCard = true)
        val workManager = WorkManager.getInstance(realContext)
        assertEquals(
            "transient mark-read failure must enqueue cursor-only retry work",
            1,
            workManager.getWorkInfosForUniqueWork(cursorWorkName).get().size,
        )
        assertEquals(
            "post-send mark-read retry must not enqueue card-dismissing work",
            0,
            workManager.getWorkInfosForUniqueWork(dismissWorkName).get().size,
        )
    }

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

    private fun conversationCard(action: NotificationAction): Notification =
        NotificationCompat
            .Builder(realContext, "mark-read-retry-test")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(
                NotificationCompat
                    .MessagingStyle(Person.Builder().setName("Me").build())
                    .addMessage("newer message", 2_000L, Person.Builder().setName("Alice").build()),
            ).addExtras(
                Bundle().apply {
                    putString(
                        LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX,
                        action.target.messageIdHex,
                    )
                },
            ).build()

    private fun signingAccount() =
        AccountSummaryFfi(
            label = "account-a",
            accountIdHex = "aa".repeat(32),
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private fun sentSummary() =
        SendSummaryFfi(
            published = 1u,
            messageIds = listOf("ab".repeat(32)),
            acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
            maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
        )
}
