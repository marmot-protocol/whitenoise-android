package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FORWARD_PUBLISH_ADMISSION_MILLIS
import dev.ipf.whitenoise.android.state.FORWARD_PUBLISH_STATUS_POLL_MILLIS
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.NotificationReplyHandoffTiming
import dev.ipf.whitenoise.android.state.handoffDraftRepository
import dev.ipf.whitenoise.android.state.sendNotificationReply
import dev.ipf.whitenoise.android.state.stateBTimelineRecord
import dev.ipf.whitenoise.android.state.wholeHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies deterministic MDK client-token recovery, per-group commit-lock narrowing, mixed-upgrade
 * legacy timeline isolation, and per-completionKey serialization for inline notification replies (#1752).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.WorkerHostTestApplication::class)
class NotificationReplyClientTokenWorkerTest {
    private lateinit var realContext: Context
    private lateinit var cipher: NotificationReplyCipher

    @Volatile
    private var onTimelineMessagesOverride: ((account: String, group: String) -> TimelinePageFfi?)? = null

    @Volatile
    private var onLocalSendStatusOverride: ((account: String, group: String, token: String) -> LocalSendStatusFfi?)? =
        null

    @Volatile
    private var onSendTextWithTokenOverride: (
        (account: String, group: String, text: String, token: String) -> LocalSendAcceptanceFfi
    )? = null

    private lateinit var fixture: NotificationBootstrapTestFixture
    private lateinit var workerContext: NotificationWorkerTestApplication

    /** Sets up WorkManager, sealed reply cipher, and controllable native fixture before each test. */
    @Before
    fun setUp() {
        NotificationReplyDismissTiming.retryDelayMillis = 1L
        NotificationReplyDismissTiming.settleMillis = 1L
        NotificationReplyHandoffTiming.pollMillis = 1L
        NotificationReplyHandoffTiming.timeoutMillis = FORWARD_PUBLISH_ADMISSION_MILLIS
        realContext = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(realContext)
        cipher = seedNotificationReplyCipherForTests()
        fixture =
            NotificationBootstrapTestFixture(
                context = realContext,
                accounts = listOf(signingAccount()),
                emitStartupNotification = false,
                onTimelineMessages = { account, group ->
                    onTimelineMessagesOverride?.invoke(account, group)
                },
                onLocalSendStatus = { account, group, token ->
                    onLocalSendStatusOverride?.invoke(account, group, token)
                },
                onSendTextWithClientToken = { account, group, text, token ->
                    val custom = onSendTextWithTokenOverride
                    if (custom != null) {
                        custom(account, group, text, token)
                    } else {
                        LocalSendAcceptanceFfi(token, "ab".repeat(32))
                    }
                },
                messageDraftRepository = handoffDraftRepository(),
            )
        workerContext = NotificationWorkerTestApplication(realContext, fixture.appState)
    }

    /** Restores shade timing defaults, closes the fixture, and cancels queued test work. */
    @After
    fun tearDown() {
        NotificationReplyDismissTiming.retryDelayMillis = REPLY_DISMISS_RETRY_DELAY_MS
        NotificationReplyDismissTiming.settleMillis = REPLY_DISMISS_SETTLE_MS
        NotificationReplyHandoffTiming.pollMillis = FORWARD_PUBLISH_STATUS_POLL_MILLIS
        NotificationReplyHandoffTiming.timeoutMillis = FORWARD_PUBLISH_ADMISSION_MILLIS
        if (::fixture.isInitialized) fixture.close()
        WorkManager.getInstance(realContext).cancelAllWork()
    }

    /** Token-keyed crash recovery completes behind App Lock via localSendStatus without timeline scans or resends. */
    @Test
    fun crashedTokenAttemptRecoversViaLocalSendStatusWhileLockedWithoutResending() =
        runTest {
            fixture.bootstrap()
            fixture.appState.setAppLockScreenVisibleForTest(true)
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(completionKey)
            val store = NotificationReplyCompletionStore.create(realContext)
            assertTrue(store.markStartedWithToken(completionKey, token))
            onLocalSendStatusOverride = { _, _, queried ->
                if (queried == token) LocalSendStatusFfi.EngineOwned("cd".repeat(32)) else null
            }

            val result = pumpingMainLooper { buildWorker(inputData = encryptedInput(workId), id = workId).doWork() }

            assertEquals(Result.success(), result)
            assertTrue(store.isCompleted(completionKey))
            assertEquals(0, fixture.sendTextCalls.get())
            assertEquals(0, fixture.notificationTimelineCalls.get())
            assertEquals(1, fixture.localSendStatusCalls.get())
        }

    /** Ambiguous native failure after MDK accepts the token recovers on the same attempt without duplicating. */
    @Test
    fun ambiguousNativeFailureAfterTokenAcceptanceRecoversWithoutResending() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(completionKey)
            val committedId = "ef".repeat(32)
            val statusReads = AtomicInteger(0)
            onSendTextWithTokenOverride = { _, _, _, sentToken ->
                assertEquals(token, sentToken)
                onLocalSendStatusOverride = { _, _, queried ->
                    when {
                        queried != token -> null
                        statusReads.incrementAndGet() == 1 -> LocalSendStatusFfi.Queued(committedId)
                        else -> LocalSendStatusFfi.EngineOwned(committedId)
                    }
                }
                throw MarmotKitException.Publish("connection reset after admission")
            }

            val result = pumpingMainLooper { buildWorker(inputData = encryptedInput(workId), id = workId).doWork() }

            assertEquals(Result.success(), result)
            assertEquals(1, fixture.sendTextCalls.get())
            assertTrue(NotificationReplyCompletionStore.create(realContext).isCompleted(completionKey))
        }

    /** Terminal MDK token rejection fails without retrying or resending under the spent token. */
    @Test
    fun terminalTokenRejectionFailsWithoutResending() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(completionKey)
            val store = NotificationReplyCompletionStore.create(realContext)
            assertTrue(store.markStartedWithToken(completionKey, token))
            onLocalSendStatusOverride = { _, _, queried ->
                if (queried == token) LocalSendStatusFfi.RefusedNewMembers else null
            }

            val result = pumpingMainLooper { buildWorker(inputData = encryptedInput(workId), id = workId).doWork() }

            assertEquals(Result.failure(), result)
            assertEquals(0, fixture.sendTextCalls.get())
            assertEquals(NotificationReplyAbandonedOutcome.DraftPending, store.abandonedOutcome(completionKey))
        }

    /** Recovery probes run outside the commit lock so concurrent foreground sends proceed unimpeded (#1752). */
    @Test
    fun recoveryProbeDoesNotHoldGroupCommitLock() =
        runTest {
            fixture.bootstrap()
            val action = replyAction()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(completionKey)
            assertTrue(NotificationReplyCompletionStore.create(realContext).markStartedWithToken(completionKey, token))

            val probeEntered = CountDownLatch(1)
            val releaseProbe = CountDownLatch(1)
            onLocalSendStatusOverride = { _, _, _ ->
                probeEntered.countDown()
                check(releaseProbe.await(10, TimeUnit.SECONDS)) {
                    "timed out waiting for concurrent commit lock check"
                }
                null
            }

            pumpingMainLooper {
                coroutineScope {
                    val replyJob =
                        async(Dispatchers.Default) {
                            buildWorker(inputData = encryptedInput(workId), id = workId).doWork()
                        }
                    try {
                        assertTrue(probeEntered.await(10, TimeUnit.SECONDS))
                        val foregroundEnteredLock =
                            fixture.appState.withGroupCommitLock(action.target.accountRef, action.target.groupIdHex) {
                                true
                            }
                        assertTrue(
                            "foreground sends must acquire the per-group commit lock while reply recovery probes",
                            foregroundEnteredLock,
                        )
                    } finally {
                        releaseProbe.countDown()
                    }
                    assertEquals(Result.success(), replyJob.await())
                }
            }
            assertEquals(1, fixture.sendTextCalls.get())
            assertEquals(0, fixture.notificationTimelineCalls.get())
        }

    /** Native admission still serializes with foreground sends at the per-group MLS commit boundary (#1752). */
    @Test
    fun nativeReplyAdmissionStillSerializesAtGroupCommitLock() =
        runTest {
            fixture.bootstrap()
            val action = replyAction()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val foregroundHoldsLock = CountDownLatch(1)
            val releaseForegroundLock = CountDownLatch(1)
            val sendCalledWhileForegroundHeldLock = AtomicBoolean(false)

            onSendTextWithTokenOverride = { _, _, _, token ->
                if (releaseForegroundLock.count > 0L) sendCalledWhileForegroundHeldLock.set(true)
                LocalSendAcceptanceFfi(token, "ab".repeat(32))
            }

            pumpingMainLooper {
                coroutineScope {
                    val foregroundJob =
                        async(Dispatchers.Default) {
                            fixture.appState.withGroupCommitLock(action.target.accountRef, action.target.groupIdHex) {
                                foregroundHoldsLock.countDown()
                                check(releaseForegroundLock.await(10, TimeUnit.SECONDS)) {
                                    "timed out holding foreground group commit lock"
                                }
                            }
                        }
                    assertTrue(foregroundHoldsLock.await(10, TimeUnit.SECONDS))
                    val replyJob =
                        async(Dispatchers.Default) {
                            buildWorker(inputData = encryptedInput(workId), id = workId).doWork()
                        }
                    try {
                        val store = NotificationReplyCompletionStore.create(realContext)
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!store.hasStarted(completionKey) && System.nanoTime() < deadline) {
                            Thread.sleep(5)
                        }
                        assertTrue(
                            "off-lock start marker must persist while commit lock is held",
                            store.hasStarted(completionKey),
                        )
                        // Allow the coroutine past markStartedWithToken to hit withGroupCommitLock while still held.
                        Thread.sleep(50)
                        assertEquals(
                            "native admission must wait for the foreground commit lock holder",
                            0,
                            fixture.sendTextCalls.get(),
                        )
                    } finally {
                        releaseForegroundLock.countDown()
                    }
                    foregroundJob.await()
                    assertEquals(Result.success(), replyJob.await())
                }
            }
            assertFalse(sendCalledWhileForegroundHeldLock.get())
            assertEquals(1, fixture.sendTextCalls.get())
        }

    /** An uncommitted token attempt denied by App Lock retires its started marker so locked retries defer fast. */
    @Test
    fun appLockAfterTokenStartRetiresUnsentMarker() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(completionKey)
            val store = NotificationReplyCompletionStore.create(realContext)
            assertTrue(store.markStartedWithToken(completionKey, token))
            fixture.appState.setAppLockScreenVisibleForTest(true)

            val firstResult =
                pumpingMainLooper {
                    buildWorker(inputData = encryptedInput(workId), id = workId).doWork()
                }

            assertEquals(Result.retry(), firstResult)
            assertFalse(
                "confirmed uncommitted locked attempt must retire its started marker",
                store.hasStarted(completionKey),
            )
            assertEquals(1, fixture.localSendStatusCalls.get())
            assertEquals(0, fixture.sendTextCalls.get())
        }

    /** A legacy started attempt ignores a newer tokenized reply with identical text and still sends once. */
    @Test
    fun legacyStartedAttemptIgnoresNewerTokenizedSameTextReplyAndSendsOnce() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val store = NotificationReplyCompletionStore.create(realContext)
            val boundary = NotificationReplyRecoveryBoundary(10uL, "0".repeat(64))
            checkNotNull(store.markStarted(completionKey, "legacy-scope", boundary))
            val newerToken = notificationReplyClientToken("newer-attempt-key")
            onTimelineMessagesOverride = { _, group ->
                // Recovery pages from the message replied to, so the stored history must still have it.
                val replied = stateBTimelineRecord().copy(messageIdHex = boundary.messageIdHex, groupIdHex = group)
                wholeHistory(
                    replied.copy(timelineAt = boundary.timelineAt),
                    stateBTimelineRecord().copy(
                        messageIdHex = "cd".repeat(32),
                        sourceMessageIdHex = "cd".repeat(32),
                        direction = "sent",
                        groupIdHex = group,
                        plaintext = "hello",
                        timelineAt = 11uL,
                        receivedAt = 11uL,
                        clientToken = newerToken,
                    ),
                )
            }

            val result = pumpingMainLooper { buildWorker(inputData = encryptedInput(workId), id = workId).doWork() }

            assertEquals(Result.success(), result)
            assertEquals(1, fixture.notificationTimelineCalls.get())
            assertEquals(1, fixture.sendTextCalls.get())
            assertEquals(listOf(notificationReplyClientToken(completionKey)), fixture.sentClientTokens)
            assertTrue(store.isCompleted(completionKey))
        }

    /** Overlapping attempts for the same completionKey serialize so an active admission cannot be retired mid-send. */
    @Test
    fun overlappingAttemptsForSameCompletionKeySerializeAndSendOnce() =
        runTest {
            fixture.bootstrap()
            val action = replyAction()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val store = NotificationReplyCompletionStore.create(realContext)
            val admissionEntered = CountDownLatch(1)
            val releaseAdmission = CountDownLatch(1)
            onSendTextWithTokenOverride = { _, _, _, token ->
                admissionEntered.countDown()
                check(releaseAdmission.await(10, TimeUnit.SECONDS)) {
                    "timed out waiting for overlapping attempt check"
                }
                LocalSendAcceptanceFfi(token, "ab".repeat(32))
            }

            pumpingMainLooper {
                coroutineScope {
                    val first =
                        async(Dispatchers.Default) {
                            fixture.appState.sendNotificationReply(
                                accountRef = action.target.accountRef,
                                groupIdHex = action.target.groupIdHex,
                                afterMessageIdHex = action.target.messageIdHex.orEmpty(),
                                text = "hello",
                                completionStore = store,
                                completionKey = completionKey,
                                refusalAfterRecovery = { null },
                            )
                        }
                    assertTrue(admissionEntered.await(10, TimeUnit.SECONDS))
                    val second =
                        async(Dispatchers.Default) {
                            fixture.appState.sendNotificationReply(
                                accountRef = action.target.accountRef,
                                groupIdHex = action.target.groupIdHex,
                                afterMessageIdHex = action.target.messageIdHex.orEmpty(),
                                text = "hello",
                                completionStore = store,
                                completionKey = completionKey,
                                refusalAfterRecovery = { NotificationReplySendOutcome.BlockedByAppLock },
                            )
                        }
                    // Give the second attempt time to reach the per-completionKey mutex before releasing the first.
                    Thread.sleep(50)
                    releaseAdmission.countDown()

                    assertEquals(NotificationReplySendOutcome.AcceptedPending, first.await())
                    assertEquals(NotificationReplySendOutcome.AlreadyCommitted, second.await())
                }
            }
            assertEquals(1, fixture.sendTextCalls.get())
            assertEquals("ab".repeat(32), store.committedMessageId(completionKey))
        }

    /** A waiting attempt recognizes a durable completed marker written after its initial worker check. */
    @Test
    fun completedMarkerUnderAttemptLockReturnsAlreadyCommittedWithoutResending() =
        runTest {
            fixture.bootstrap()
            val action = replyAction()
            val workId = UUID.randomUUID()
            val completionKey = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val store = NotificationReplyCompletionStore.create(realContext)
            store.markCompleted(completionKey)

            val outcome =
                pumpingMainLooper {
                    fixture.appState.sendNotificationReply(
                        accountRef = action.target.accountRef,
                        groupIdHex = action.target.groupIdHex,
                        afterMessageIdHex = action.target.messageIdHex.orEmpty(),
                        text = "hello",
                        completionStore = store,
                        completionKey = completionKey,
                        refusalAfterRecovery = { NotificationReplySendOutcome.BlockedByAppLock },
                    )
                }

            assertEquals(NotificationReplySendOutcome.AlreadyCommitted, outcome)
            assertEquals(0, fixture.sendTextCalls.get())
            assertEquals(0, fixture.localSendStatusCalls.get())
        }

    /** A reply that transitions Queued -> Rejected takes the notification failure path instead of succeeding. */
    @Test
    fun queuedReplyThatLaterRejectsTakesFailurePathWithoutMarkingCompleted() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            val key = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(key)
            val reads = AtomicInteger(0)
            onLocalSendStatusOverride = { _, _, q ->
                when {
                    q != token -> null
                    reads.incrementAndGet() == 1 -> LocalSendStatusFfi.Queued("ef".repeat(32))
                    else -> LocalSendStatusFfi.Rejected
                }
            }
            val result = pumpingMainLooper { buildWorker(encryptedInput(workId), workId).doWork() }
            val store = NotificationReplyCompletionStore.create(realContext)
            assertEquals(Result.failure(), result)
            assertFalse(store.isCompleted(key))
            assertEquals(NotificationReplyAbandonedOutcome.DraftPending, store.abandonedOutcome(key))
            assertEquals(1, fixture.sendTextCalls.get())
            assertEquals(0, fixture.markReadCalls.get())
        }

    /** A reply still Queued at handoff timeout retries with the same token and completes once engine-owned. */
    @Test
    fun queuedReplyPastHandoffDeadlineRetriesWithSameTokenAndCompletesOnEngineOwnership() =
        runTest {
            fixture.bootstrap()
            NotificationReplyHandoffTiming.timeoutMillis = 20L
            val workId = UUID.randomUUID()
            val key = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(key)
            val id = "ef".repeat(32)
            onLocalSendStatusOverride = { _, _, q -> if (q == token) LocalSendStatusFfi.Queued(id) else null }
            assertEquals(Result.retry(), pumpingMainLooper { buildWorker(encryptedInput(workId), workId).doWork() })
            val store = NotificationReplyCompletionStore.create(realContext)
            assertFalse(store.isCompleted(key))
            assertNull(store.abandonedOutcome(key))
            assertEquals(1, fixture.sendTextCalls.get())
            onLocalSendStatusOverride = { _, _, q -> if (q == token) LocalSendStatusFfi.EngineOwned(id) else null }
            assertEquals(Result.success(), pumpingMainLooper { buildWorker(encryptedInput(workId), workId).doWork() })
            assertTrue(store.isCompleted(key))
            assertEquals(1, fixture.sendTextCalls.get())
        }

    /** Cancelling during ambiguous recovery propagates CancellationException without abandoning the reply. */
    @Test
    fun cancellingDuringAmbiguousRecoveryPropagatesCancellationWithoutAbandoning() =
        runTest {
            fixture.bootstrap()
            val action = replyAction()
            val key = NotificationReplyWorker.notificationReplyCompletionKey(UUID.randomUUID())
            val store = NotificationReplyCompletionStore.create(realContext)
            val probeEntered = CountDownLatch(1)
            val releaseProbe = CountDownLatch(1)
            onSendTextWithTokenOverride = { _, _, _, _ -> throw MarmotKitException.Publish("reset after admission") }
            onLocalSendStatusOverride = { _, _, _ ->
                probeEntered.countDown()
                releaseProbe.await(10, TimeUnit.SECONDS)
                null
            }
            var caught: CancellationException? = null
            pumpingMainLooper {
                coroutineScope {
                    val job =
                        launch(Dispatchers.Default) {
                            try {
                                fixture.appState.sendNotificationReply(
                                    action.target.accountRef,
                                    action.target.groupIdHex,
                                    action.target.messageIdHex.orEmpty(),
                                    "hello",
                                    store,
                                    key,
                                ) { null }
                            } catch (cancelled: CancellationException) {
                                caught = cancelled
                                throw cancelled
                            }
                        }
                    assertTrue(probeEntered.await(10, TimeUnit.SECONDS))
                    job.cancel()
                    releaseProbe.countDown()
                    job.join()
                }
            }
            assertTrue(caught != null)
            assertNull(store.abandonedOutcome(key))
            assertFalse(store.isCompleted(key))
        }

    /** An unreadable status probe during ambiguous recovery retries instead of abandoning a non-transient error. */
    @Test
    fun unreadableAmbiguousRecoveryProbeRetriesWithoutAbandoningNonTransientSendError() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            val key = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            onSendTextWithTokenOverride = { _, _, _, _ -> throw MarmotKitException.Publish("reset after admission") }
            onLocalSendStatusOverride = { _, _, _ -> error("local-send ledger busy") }
            assertEquals(Result.retry(), pumpingMainLooper { buildWorker(encryptedInput(workId), workId).doWork() })
            val store = NotificationReplyCompletionStore.create(realContext)
            assertNull(store.abandonedOutcome(key))
            assertFalse(store.isCompleted(key))
        }

    /** A reply still Queued through the last attempt surfaces Delivery not confirmed and keeps its token. */
    @Test
    fun queuedReplyThroughLastAttemptSurfacesDeliveryNotConfirmedAndPreservesToken() =
        runTest {
            fixture.bootstrap()
            NotificationReplyHandoffTiming.timeoutMillis = 10L
            val workId = UUID.randomUUID()
            val key = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val token = notificationReplyClientToken(key)
            val id = "ef".repeat(32)
            onLocalSendStatusOverride = { _, _, q -> if (q == token) LocalSendStatusFfi.Queued(id) else null }
            repeat(NOTIFICATION_ACTION_MAX_ATTEMPTS - 1) {
                assertEquals(Result.retry(), pumpingMainLooper { buildWorker(encryptedInput(workId), workId).doWork() })
            }
            assertEquals(Result.failure(), pumpingMainLooper { buildWorker(encryptedInput(workId), workId).doWork() })
            val store = NotificationReplyCompletionStore.create(realContext)
            assertNull(store.abandonedOutcome(key))
            assertFalse(store.isCompleted(key))
            assertEquals(NotificationReplyRecoveryLookup.TokenAttempt(token, null), store.recoveryLookup(key))
            assertEquals(1, fixture.sendTextCalls.get())
            assertEquals(realContext.getString(R.string.delivery_not_confirmed), ShadowToast.getTextOfLatestToast())
        }

    /** Returns the test inline-reply action targeting the fixture chat. */
    private fun replyAction() = testNotificationAction(NotificationActionKind.REPLY)

    /** Encrypts [text] into WorkManager input data authenticated to [requestId]. */
    private fun encryptedInput(
        requestId: UUID,
        text: String = "hello",
    ): Data {
        val action = replyAction()
        return NotificationReplyWorker.notificationReplyInputData(action, cipher.encrypt(text, requestId, action))
    }

    /** Builds a [NotificationReplyWorker] bound to [workerContext] and [inputData]. */
    private fun buildWorker(
        inputData: Data,
        id: UUID? = null,
    ): NotificationReplyWorker =
        TestListenableWorkerBuilder
            .from<NotificationReplyWorker>(workerContext, NotificationReplyWorker::class.java)
            .setInputData(inputData)
            .apply { if (id != null) setId(id) }
            .build()

    /** A running account `account-a` that signs locally. */
    private fun signingAccount() = AccountSummaryFfi("account-a", "aa".repeat(32), true, false, false, true, false)
}
