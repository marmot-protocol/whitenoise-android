package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.annotation.StringRes
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.audio.opensWithinHangGuard
import dev.ipf.whitenoise.android.state.FORWARD_PUBLISH_ADMISSION_MILLIS
import dev.ipf.whitenoise.android.state.FORWARD_PUBLISH_STATUS_POLL_MILLIS
import dev.ipf.whitenoise.android.state.HandoffDraftGateway
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.NotificationReplyHandoffTiming
import dev.ipf.whitenoise.android.state.handoffDraftRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/**
 * A notification reply that will not be sent ends in its chat's draft, and only the user can send it (#5977).
 * Runs the real receiver, WorkManager queue, worker and draft writer over a fake draft store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.WorkerHostTestApplication::class)
class NotificationReplySavedAsDraftTest {
    private lateinit var context: Context
    private lateinit var fixture: NotificationBootstrapTestFixture
    private lateinit var host: NotificationWorkerTestApplication
    private val drafts = HandoffDraftGateway()
    private val action = testNotificationAction(NotificationActionKind.REPLY)
    private val chat = action.target.accountRef to action.target.groupIdHex
    private val notifications: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)

    @Volatile
    private var sendFailure: Throwable? = null

    @Volatile
    private var sendStatus: LocalSendStatusFfi? = null

    @Volatile
    private var onSent: () -> Unit = {}

    @Volatile
    private var onRuntimeStart: () -> Unit = {}

    /** Runs queued work against the fixture app, with shade waits and handoff polls shortened. */
    @Before
    fun setUp() {
        NotificationReplyDismissTiming.retryDelayMillis = 1L
        NotificationReplyDismissTiming.settleMillis = 1L
        NotificationReplyHandoffTiming.pollMillis = 1L
        ShadowToast.reset()
        ConversationCardPostedRegistry.resetForTests()
        context = ApplicationProvider.getApplicationContext()
        seedNotificationReplyCipherForTests()
        fixture = appFixture()
        host = NotificationWorkerTestApplication(context, fixture.appState)
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(
                    object : WorkerFactory() {
                        override fun createWorker(
                            appContext: Context,
                            workerClassName: String,
                            workerParameters: WorkerParameters,
                        ): ListenableWorker = NotificationReplyWorker(host, workerParameters)
                    },
                ).build(),
        )
    }

    /** Restores process-wide timing and cancels queued work. */
    @After
    fun tearDown() {
        NotificationReplyDismissTiming.retryDelayMillis = REPLY_DISMISS_RETRY_DELAY_MS
        NotificationReplyDismissTiming.settleMillis = REPLY_DISMISS_SETTLE_MS
        NotificationReplyHandoffTiming.pollMillis = FORWARD_PUBLISH_STATUS_POLL_MILLIS
        NotificationReplyHandoffTiming.timeoutMillis = FORWARD_PUBLISH_ADMISSION_MILLIS
        fixture.close()
        seedNotificationReplyCipherForTests()
        notifications.cancelAll()
        ConversationCardPostedRegistry.resetForTests()
        WorkManager.getInstance(context).cancelAllWork()
    }

    /** App Lock refuses the send, and the text joins what the chat's draft already holds, without a network. */
    @Test
    fun appLockRefusalAddsTheReplyToTheExistingDraftWithoutSending() =
        runTest {
            val attachment =
                MessageDraftAttachmentFfi(
                    "file",
                    "note.txt",
                    "text/plain",
                    byteArrayOf(1),
                    null,
                    null,
                    null,
                    emptyList(),
                )
            drafts.drafts[chat] =
                MessageDraftFfi(chat.second, "already here", "quoted", listOf(attachment), 1L, 2L)
            fixture.appState.setAppLockScreenVisibleForTest(true)

            submitReply("typed in the shade")
            awaitQueuedReply()

            val saved = drafts.drafts.getValue(chat)
            assertEquals("already here\ntyped in the shade", saved.content)
            assertEquals("quoted", saved.replyToMessageIdHex)
            assertEquals(listOf(attachment), saved.mediaAttachments)
            assertEquals(1, drafts.saves)
            assertEquals(0, fixture.sendTextCalls.get())
            assertNotice(R.string.notification_reply_saved_as_draft)
        }

    /**
     * A reply queued before App Lock gives up after the lock wait. If the work stops right after the save, a rerun in
     * an unlocked new process does not send the reply. It cannot know about the save, so it adds the text again.
     */
    @Test
    fun workStoppedAfterTheSaveNeverSendsTheReply() =
        runTest {
            fixture.bootstrap()
            fixture.appState.setAppLockScreenVisibleForTest(true)
            val workId = UUID.randomUUID()
            expireLockWait(workId)
            val saved = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            drafts.onSaved = {
                saved.countDown()
                stopped.awaitSignal()
            }
            val firstRun = async(Dispatchers.Default) { queuedReplyWorker(host, "not sent", workId).doWork() }
            awaitCondition("the reply must reach the draft") {
                shadowOf(Looper.getMainLooper()).idle()
                saved.count == 0L
            }
            pumpingMainLooper { firstRun.cancelAndJoin() }
            stopped.countDown()

            appFixture().use { restarted ->
                restarted.bootstrap()
                val newProcess = NotificationWorkerTestApplication(context, restarted.appState)
                val rerun = queuedReplyWorker(newProcess, "not sent", workId)
                assertEquals(Result.failure(), pumpingMainLooper { rerun.doWork() })
                assertEquals(0, restarted.sendTextCalls.get())
            }

            assertEquals("not sent\nnot sent", drafts.drafts.getValue(chat).content)
            assertNotice(R.string.notification_reply_saved_as_draft)
        }

    /** Work that stopped before its save adds the reply on the rerun, also when the draft already ends in that text. */
    @Test
    fun workStoppedBeforeTheSaveKeepsAReplyThatMatchesTheDraft() =
        runTest {
            drafts.drafts[chat] = MessageDraftFfi(chat.second, "yes", null, emptyList(), 1L, 2L)
            val workId = UUID.randomUUID()
            val key = NotificationReplyWorker.notificationReplyCompletionKey(workId)
            val store = NotificationReplyCompletionStore.create(context)
            assertTrue(store.markAbandoned(key, NotificationReplyAbandonedOutcome.DraftPending))

            assertEquals(Result.failure(), runAcceptedReply("yes", workId))

            assertEquals("yes\nyes", drafts.drafts.getValue(chat).content)
            assertNotice(R.string.notification_reply_saved_as_draft)
        }

    /** A save that fails is tried again later, and the reply is then in the draft once. */
    @Test
    fun failedSaveIsRetried() =
        runTest {
            drafts.failBeforeSaveCount = SAVES_PER_ATTEMPT
            val workId = UUID.randomUUID()

            assertEquals(Result.retry(), runRefusedReply("try again", workId))
            assertNull(ShadowToast.getTextOfLatestToast())
            assertEquals(Result.failure(), runRefusedReply("try again", workId))

            assertEquals("try again", drafts.drafts.getValue(chat).content)
            assertNotice(R.string.notification_reply_saved_as_draft)
        }

    /** When the draft can never be saved, the retries end and the user still gets the unlock instruction. */
    @Test
    fun lastFailedSaveKeepsTheUnlockNotice() =
        runTest {
            drafts.failBeforeSaveCount = Int.MAX_VALUE
            val workId = UUID.randomUUID()

            val results = List(NOTIFICATION_ACTION_MAX_ATTEMPTS) { runRefusedReply("lost", workId) }

            assertEquals(listOf(Result.retry(), Result.retry(), Result.failure()), results)
            assertTrue(drafts.drafts.isEmpty())
            assertNotice(R.string.notification_action_unlock_required)
        }

    /** A reply queued by a build without the length limit is refused for its length, never saved. */
    @Test
    fun overLimitReplyFromAnOlderBuildIsNeverStored() =
        runTest {
            fixture.appState.setAppLockScreenVisibleForTest(true)
            val workId = UUID.randomUUID()
            expireLockWait(workId)

            assertEquals(Result.failure(), runAcceptedReply("x".repeat(8_001), workId))

            assertTrue(drafts.drafts.isEmpty())
            assertNotice(R.string.toast_message_too_long)
        }

    /** A private key is dropped before anything is queued, also while App Lock refuses the send. */
    @Test
    fun refusedReplyWithAPrivateKeyIsNeverStored() =
        runTest {
            fixture.appState.setAppLockScreenVisibleForTest(true)

            submitReply("nsec1vl029mgpspedva04g90vltkh6fvh240zqtv9k0t9af8935ke9laqsnlfe5")

            assertTrue(queuedReplies().isEmpty())
            assertTrue(drafts.drafts.isEmpty())
            assertNotice(R.string.notification_reply_secret_blocked)
        }

    /** An accepted reply that MDK rejects for good is kept the same way. */
    @Test
    fun finallyRejectedReplyMovesToTheDraft() =
        runTest {
            fixture.bootstrap()
            sendFailure = MarmotKitException.Publish("rejected")
            sendStatus = LocalSendStatusFfi.RefusedNewMembers

            assertEquals(Result.failure(), runAcceptedReply("never sent"))

            assertEquals("never sent", drafts.drafts.getValue(chat).content)
            assertNotice(R.string.notification_reply_saved_as_draft)
        }

    /** A reply that may have been delivered is not offered again. */
    @Test
    fun unconfirmedDeliveryLeavesTheDraftAlone() =
        runTest {
            fixture.bootstrap()
            // Only this reply never settles. For the others a short limit could end the wait on a slow machine.
            NotificationReplyHandoffTiming.timeoutMillis = 20L
            sendStatus = LocalSendStatusFfi.Queued("ab".repeat(32))
            val workId = UUID.randomUUID()

            val results = List(NOTIFICATION_ACTION_MAX_ATTEMPTS) { runAcceptedReply("maybe sent", workId) }

            assertEquals(Result.failure(), results.last())
            assertNull(drafts.drafts[chat])
            assertNotice(R.string.delivery_not_confirmed)
        }

    /** MDK took the reply on the last attempt, so a receipt that could not be stored does not make it unsent. */
    @Test
    fun acceptedReplyWithoutAReceiptLeavesTheDraftAlone() =
        runTest {
            fixture.bootstrap()
            val workId = UUID.randomUUID()
            sendFailure = RuntimeException("connection refused")
            repeat(NOTIFICATION_ACTION_MAX_ATTEMPTS - 1) { runAcceptedReply("sent", workId) }
            sendFailure = null
            onSent = { sendStatus = LocalSendStatusFfi.EngineOwned("not a message id") }

            assertEquals(Result.failure(), runAcceptedReply("sent", workId))

            assertNull(drafts.drafts[chat])
            assertNotice(R.string.toast_send_failed)
        }

    /** A reply that cannot be queued goes to the draft at once, and its card can be replied to again. */
    @Test
    fun unqueuedReplyMovesToTheDraftAndRestoresTheCard() =
        runTest {
            fixture.bootstrap()
            postRepliableCard()
            rejectQueueing()

            submitReply("never queued")

            assertTrue(queuedReplies().isEmpty())
            assertEquals("never queued", drafts.drafts[chat]?.content)
            assertEquals(0, fixture.sendTextCalls.get())
            assertCardFailed(R.string.notification_reply_saved_as_draft)
        }

    /** When the draft cannot be saved either, the card says so, and opening the chat tries the save again. */
    @Test
    fun unqueuedReplyThatCannotBeSavedRestoresTheCard() =
        runTest {
            fixture.bootstrap()
            drafts.failBeforeSaveCount = Int.MAX_VALUE
            postRepliableCard()
            rejectQueueing()

            submitReply("kept for later")

            assertTrue(drafts.drafts.isEmpty())
            assertCardFailed(R.string.toast_send_failed)

            drafts.failBeforeSaveCount = 0
            fixture.appState.loadDraft(chat.first, chat.second)
            awaitWorkerCondition("the kept reply must reach the draft") {
                drafts.drafts[chat]?.content == "kept for later"
            }
        }

    /** The broadcast's deadline can pass during a slow save. The card must not keep looking sent then. */
    @Test
    fun broadcastDeadlineDuringTheSaveStillRestoresTheCard() =
        runTest {
            fixture.bootstrap()
            assertDeadlineRestoresTheCard("slow") { hold -> drafts.onSaved = hold }
        }

    /** On a cold start the save can outlast the broadcast before it reaches the draft. It must still finish. */
    @Test
    fun replyOutlivesABroadcastThatEndsDuringASlowStart() =
        runTest {
            assertDeadlineRestoresTheCard("typed before the start") { hold -> onRuntimeStart = hold }

            awaitWorkerCondition("the reply must reach the draft") {
                drafts.drafts[chat]?.content == "typed before the start"
            }
            assertEquals(0, fixture.sendTextCalls.get())
        }

    /** A reply that App Lock refuses reaches the draft without the queue too, and is not sent. */
    @Test
    fun unqueuedReplyRefusedByAppLockMovesToTheDraft() =
        runTest {
            fixture.bootstrap()
            fixture.appState.setAppLockScreenVisibleForTest(true)
            postRepliableCard()
            rejectQueueing()

            submitReply("typed while locked")

            assertEquals("typed while locked", drafts.drafts[chat]?.content)
            assertEquals(0, fixture.sendTextCalls.get())
            assertCardFailed(R.string.notification_reply_saved_as_draft)
        }

    /** One app process over the shared draft store. */
    private fun appFixture() =
        NotificationBootstrapTestFixture(
            context = context,
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = "account-a",
                        accountIdHex = "aa".repeat(32),
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            emitStartupNotification = false,
            onRuntimeStart = { onRuntimeStart() },
            onSendTextWithClientToken = { _, _, _, token ->
                sendFailure?.let { throw it }
                onSent()
                LocalSendAcceptanceFfi(token, "ab".repeat(32))
            },
            onLocalSendStatus = { _, _, _ -> sendStatus },
            messageDraftRepository = handoffDraftRepository(drafts),
        )

    /** Shows the card that the reply was typed on. */
    private fun postRepliableCard() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifications.createNotificationChannel(
            NotificationChannel(CARD_CHANNEL, "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val card = repliableConversationCard(context, CARD_CHANNEL, action.target.messageIdHex.orEmpty())
        notifications.notify(action.notificationTag, action.notificationId, card)
    }

    /** Ends the broadcast while the hook that [install] places holds the save. The card must then look failed. */
    private suspend fun assertDeadlineRestoresTheCard(
        text: String,
        install: (() -> Unit) -> Unit,
    ) {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        install {
            reached.countDown()
            release.awaitSignal()
        }
        postRepliableCard()
        rejectQueueing()
        try {
            submitReplyUntilDeadlineIn(reached, text)
            assertEquals("the save must be running when the broadcast ends", 0L, reached.count)
            val notice = context.getString(R.string.toast_send_failed)
            awaitWorkerCondition("the card must be restored") { ShadowToast.getTextOfLatestToast() == notice }
            assertCardFailed(R.string.toast_send_failed)
        } finally {
            reached.countDown()
            release.countDown()
        }
    }

    /** Makes every reply fail to be sealed for the queue, like a broken keystore. */
    private fun rejectQueueing() = cacheNotificationReplyCipherForTests(SecretKeySpec(ByteArray(1), "AES"))

    /** The card shows [notice] and still takes a reply, and the user was told the same. */
    private fun assertCardFailed(
        @StringRes notice: Int,
    ) {
        val card = notifications.activeNotifications.single { it.tag == action.notificationTag }.notification
        assertEquals(listOf(context.getString(notice)), remoteInputHistoryTexts(card))
        assertEquals(1, card.actions.orEmpty().size)
        assertNotice(notice)
    }

    /** The intent that the shade sends for a direct reply of [text]. */
    private fun replyIntent(text: String): Intent {
        val intent = Intent(context, NotificationActionReceiver::class.java)
        NotificationActions.applyToIntent(
            intent,
            action.kind,
            NotificationActionTarget(action.target, action.notificationTag, action.notificationId),
        )
        val key = NotificationActions.KEY_TEXT_REPLY
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(key).build()),
            intent,
            Bundle().apply { putCharSequence(key, text) },
        )
        return intent
    }

    /** Delivers a direct reply from an unlocked phone through the production receiver. */
    private suspend fun submitReply(text: String) {
        val finished = CompletableDeferred<Unit>()
        NotificationActionReceiver().launchActionOrchestration(
            appContext = host,
            action = action,
            intent = replyIntent(text),
            finish = { finished.complete(Unit) },
            deviceLocked = { false },
        )
        pumpingMainLooper { finished.await() }
    }

    /**
     * Like [submitReply], but the broadcast's deadline passes as soon as [saving] opens, however slow the machine is.
     * The action is held back until the deadline watcher has read the clock, so that read is always the second one.
     */
    private suspend fun submitReplyUntilDeadlineIn(
        saving: CountDownLatch,
        text: String,
    ) {
        val finished = CompletableDeferred<Unit>()
        val watching = CountDownLatch(1)
        val clockReads = AtomicInteger()
        NotificationActionReceiver().launchInboundActionOrchestration(
            appContext = host,
            intent = replyIntent(text),
            finish = { finished.complete(Unit) },
            parseAction = { _, _ ->
                watching.awaitSignal()
                action
            },
            deviceLocked = { false },
            monotonicClockNanos = {
                if (clockReads.incrementAndGet() == WATCHER_CLOCK_READ) {
                    watching.countDown()
                    saving.opensWithinHangGuard()
                    TimeUnit.DAYS.toNanos(1)
                } else {
                    0L
                }
            },
        )
        pumpingMainLooper { finished.await() }
    }

    /** Waits for the single queued reply to end. */
    private suspend fun awaitQueuedReply() {
        assertEquals("the refused reply must be queued", 1, queuedReplies().size)
        awaitWorkerCondition("the queued reply must finish") { queuedReplies().single().state.isFinished }
    }

    /** Every reply request in the queue, finished or not. */
    private fun queuedReplies(): List<WorkInfo> {
        val replies = WorkManager.getInstance(context).getWorkInfosByTag(NotificationReplyWorker::class.java.name)
        return replies.get()
    }

    /** The user was last told [notice], which never contains the reply text. */
    private fun assertNotice(
        @StringRes notice: Int,
    ) = assertEquals(context.getString(notice), ShadowToast.getTextOfLatestToast())

    /** Dates the start of [workId]'s lock wait far enough back that its next locked run gives up. */
    private fun expireLockWait(workId: UUID) {
        val wait = NotificationActionRetryStore.MAXIMUM_LOCK_WAIT_MILLIS
        val preferences = context.getSharedPreferences("whitenoise.notification_action_retries", Context.MODE_PRIVATE)
        val longAgo = System.currentTimeMillis() - wait - 60_000L
        NotificationActionRetryStore(preferences) { longAgo }.shouldDeferForLock(workId.toString(), wait)
    }

    /** Runs one attempt of a reply that was accepted while the app was unlocked. */
    private suspend fun runAcceptedReply(
        text: String,
        id: UUID = UUID.randomUUID(),
    ): Result {
        val worker = queuedReplyWorker(host, text, id)
        return pumpingMainLooper { worker.doWork() }
    }

    /** Runs one attempt of a reply that App Lock refused when it was submitted. */
    private suspend fun runRefusedReply(
        text: String,
        id: UUID,
    ): Result {
        val worker = queuedReplyWorker(host, text, id, draftOnly = true)
        return pumpingMainLooper { worker.doWork() }
    }

    /** The worker for a queued reply, running in [app]. App Lock had accepted the reply unless it is [draftOnly]. */
    private fun queuedReplyWorker(
        app: NotificationWorkerTestApplication,
        text: String,
        id: UUID,
        draftOnly: Boolean = false,
    ): NotificationReplyWorker {
        val sealed = NotificationReplyCipher.create().encrypt(text, id, action)
        return TestListenableWorkerBuilder
            .from<NotificationReplyWorker>(app, NotificationReplyWorker::class.java)
            .setId(id)
            .setInputData(NotificationReplyWorker.notificationReplyInputData(action, sealed, draftOnly))
            .build()
    }

    private companion object {
        /** Writes the handoff tries before one attempt fails. */
        const val SAVES_PER_ATTEMPT = 3
        const val CARD_CHANNEL = "unqueued-reply-test"

        /** The receiver reads the clock once to set the deadline; its deadline watcher makes the next read. */
        const val WATCHER_CLOCK_READ = 2
    }
}
