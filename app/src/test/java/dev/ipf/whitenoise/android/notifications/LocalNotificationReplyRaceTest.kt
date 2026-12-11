package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalNotificationReplyRaceTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        ConversationCardPostedRegistry.resetForTests()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
        manager.createNotificationChannel(
            NotificationChannel(TEST_CHANNEL, "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
        LocalNotificationPresenter(context, groupReconciliation = {}).ensureChannels()
    }

    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        manager.cancelAll()
        manager.deleteNotificationChannel(TEST_CHANNEL)
    }

    @Test
    fun replyHandledRepostCannotOverwriteNewerCardPostedDuringCriticalSection() {
        val conversation = conversationKey()
        manager.notify(conversation.tag, conversation.id, context.messagingNotification("msg-a", "hello" to 1_000L))
        val replyPresenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val appStatePresenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val replyReadCardA = CountDownLatch(1)
        val showAwaitingLock = CountDownLatch(1)
        val allowReplyWrite = CountDownLatch(1)
        val replyFinished = CountDownLatch(1)
        val showFinished = CountDownLatch(1)
        val replyFailure = AtomicReference<Throwable>()
        val showFailure = AtomicReference<Throwable>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                /** Holds the successful platform write open until dismissal owns the generation. */
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.MARK_REPLY_HANDLED &&
                        barrier == ConversationCardBarrier.AFTER_READ &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        replyReadCardA.countDown()
                        allowReplyWrite.awaitSignal()
                    }
                }

                /** Signals when the cleanup is serialized behind the completed write. */
                override fun onAwaitingLock(
                    op: ConversationCardOp,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        showAwaitingLock.countDown()
                    }
                }
            }

        Thread {
            try {
                assertTrue(replyPresenter.markDirectReplyHandled(conversation.tag, conversation.id, "reply"))
            } catch (throwable: Throwable) {
                replyFailure.set(throwable)
            } finally {
                replyFinished.countDown()
            }
        }.start()
        replyReadCardA.awaitSignal()

        Thread {
            try {
                runBlocking {
                    assertTrue(
                        appStatePresenter.show(
                            messageUpdate("msg-b", previewText = "new during window", timestampMs = 2_000L),
                            shortNpub = { "npub1test" },
                        ),
                    )
                }
            } catch (throwable: Throwable) {
                showFailure.set(throwable)
            } finally {
                showFinished.countDown()
            }
        }.start()
        showAwaitingLock.awaitSignal()

        allowReplyWrite.countDown()
        replyFinished.awaitSignal()
        showFinished.awaitSignal()
        replyFailure.get()?.let { throw it }
        showFailure.get()?.let { throw it }

        replyPresenter.cancelRepliedConversationCardIfSameGeneration(conversation.tag, conversation.id, "msg-a")

        context.assertActiveConversationCard(
            conversation = conversation,
            expectedMessageIdHex = "msg-b",
            exactMessageTexts = listOf("hello", "new during window"),
        )
    }

    @Test
    fun concurrentShowCannotDropCarriedHistoryReadOutsideLock() {
        val conversation = conversationKey()
        manager.notify(conversation.tag, conversation.id, context.messagingNotification("msg-a", "hello" to 1_000L))
        val presenterB = LocalNotificationPresenter(context, groupReconciliation = {})
        val presenterC = LocalNotificationPresenter(context, groupReconciliation = {})
        val showBReadCarried = CountDownLatch(1)
        val showCAwaitingLock = CountDownLatch(1)
        val allowShowBContinue = CountDownLatch(1)
        val showBFinished = CountDownLatch(1)
        val showCFinished = CountDownLatch(1)
        val showBFailure = AtomicReference<Throwable>()
        val showCFailure = AtomicReference<Throwable>()
        val showBHoldingAfterRead = AtomicBoolean(false)
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        barrier == ConversationCardBarrier.AFTER_READ &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        showBHoldingAfterRead.set(true)
                        showBReadCarried.countDown()
                        allowShowBContinue.awaitSignal()
                        showBHoldingAfterRead.set(false)
                    }
                }

                override fun onAwaitingLock(
                    op: ConversationCardOp,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id &&
                        showBHoldingAfterRead.get()
                    ) {
                        showCAwaitingLock.countDown()
                    }
                }
            }

        Thread {
            try {
                runBlocking {
                    assertTrue(
                        presenterB.show(
                            messageUpdate("msg-b", previewText = "message-b", timestampMs = 2_000L),
                            shortNpub = { "npub1test" },
                        ),
                    )
                }
            } catch (throwable: Throwable) {
                showBFailure.set(throwable)
            } finally {
                showBFinished.countDown()
            }
        }.start()
        showBReadCarried.awaitSignal()

        Thread {
            try {
                runBlocking {
                    assertTrue(
                        presenterC.show(
                            messageUpdate("msg-c", previewText = "message-c", timestampMs = 3_000L),
                            shortNpub = { "npub1test" },
                        ),
                    )
                }
            } catch (throwable: Throwable) {
                showCFailure.set(throwable)
            } finally {
                showCFinished.countDown()
            }
        }.start()
        showCAwaitingLock.awaitSignal()

        allowShowBContinue.countDown()
        showBFinished.awaitSignal()
        showCFinished.awaitSignal()
        showBFailure.get()?.let { throw it }
        showCFailure.get()?.let { throw it }

        context.assertActiveConversationCard(
            conversation = conversation,
            expectedMessageIdHex = "msg-c",
            exactMessageTexts = listOf("hello", "message-b", "message-c"),
        )
    }

    @Test
    fun replyCancelCannotDropNewerCardPostedDuringCriticalSection() {
        val conversation = conversationKey()
        manager.notify(conversation.tag, conversation.id, context.messagingNotification("msg-a", "hello" to 1_000L))
        val replyPresenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val appStatePresenter = LocalNotificationPresenter(context, groupReconciliation = {})
        assertTrue(replyPresenter.markDirectReplyHandled(conversation.tag, conversation.id, "reply"))

        val cancelReadCardA = CountDownLatch(1)
        val showAwaitingLock = CountDownLatch(1)
        val allowCancel = CountDownLatch(1)
        val cancelFinished = CountDownLatch(1)
        val showFinished = CountDownLatch(1)
        val cancelFailure = AtomicReference<Throwable>()
        val showFailure = AtomicReference<Throwable>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.CANCEL_IF_SAME_GENERATION &&
                        barrier == ConversationCardBarrier.AFTER_READ &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        cancelReadCardA.countDown()
                        allowCancel.awaitSignal()
                    }
                }

                override fun onAwaitingLock(
                    op: ConversationCardOp,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        showAwaitingLock.countDown()
                    }
                }
            }

        Thread {
            try {
                replyPresenter.cancelRepliedConversationCardIfSameGeneration(conversation.tag, conversation.id, "msg-a")
            } catch (throwable: Throwable) {
                cancelFailure.set(throwable)
            } finally {
                cancelFinished.countDown()
            }
        }.start()
        cancelReadCardA.awaitSignal()

        Thread {
            try {
                runBlocking {
                    assertTrue(
                        appStatePresenter.show(
                            messageUpdate("msg-b", previewText = "new during window", timestampMs = 2_000L),
                            shortNpub = { "npub1test" },
                        ),
                    )
                }
            } catch (throwable: Throwable) {
                showFailure.set(throwable)
            } finally {
                showFinished.countDown()
            }
        }.start()
        showAwaitingLock.awaitSignal()

        allowCancel.countDown()
        cancelFinished.awaitSignal()
        showFinished.awaitSignal()
        cancelFailure.get()?.let { throw it }
        showFailure.get()?.let { throw it }

        context.assertActiveConversationCard(
            conversation = conversation,
            expectedMessageIdHex = "msg-b",
            requiredMessageTexts = listOf("new during window"),
        )
    }

    /** Rejects a notification whose foreground-conversation eligibility changes during show. */
    @Test
    fun visibleConversationChangeAfterShowRegistrationPreventsThePost() {
        val presenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val postEpoch = StalenessGuard()
        val capturedEpoch = postEpoch.capture()
        val showRegistered = CountDownLatch(1)
        val releaseShow = CountDownLatch(1)
        val showFinished = CountDownLatch(1)
        val showResult = AtomicReference<Boolean>()
        val showFailure = AtomicReference<Throwable>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_REGISTER) {
                        showRegistered.countDown()
                        releaseShow.awaitSignal()
                    }
                }
            }

        Thread {
            try {
                showResult.set(
                    runBlocking {
                        presenter.show(
                            messageUpdate("msg-after-open", previewText = "do not resurrect", timestampMs = 2_000L),
                            isPostStillAllowed = { postEpoch.isCurrent(capturedEpoch) },
                            shortNpub = { "npub1test" },
                        )
                    },
                )
            } catch (throwable: Throwable) {
                showFailure.set(throwable)
            } finally {
                showFinished.countDown()
            }
        }.start()

        showRegistered.awaitSignal()
        postEpoch.advance()
        postEpoch.advance()
        releaseShow.countDown()
        showFinished.awaitSignal()
        showFailure.get()?.let { throw it }
        assertFalse(showResult.get())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Conversation opening waits for a registered write, then cancels that write before completion. */
    @Test
    fun conversationDismissWaitsForInFlightPostThenCancelsIt() {
        val conversation = conversationKey()
        val presenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val showBeforeWrite = CountDownLatch(1)
        val dismissAwaitingLock = CountDownLatch(1)
        val allowShowWrite = CountDownLatch(1)
        val showFinished = CountDownLatch(1)
        val dismissFinished = CountDownLatch(1)
        val showFailure = AtomicReference<Throwable>()
        val dismissFailure = AtomicReference<Throwable>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        barrier == ConversationCardBarrier.BEFORE_WRITE &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        showBeforeWrite.countDown()
                        allowShowWrite.awaitSignal()
                    }
                }

                override fun onAwaitingLock(
                    op: ConversationCardOp,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.DISMISS_CANCEL &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        dismissAwaitingLock.countDown()
                    }
                }
            }

        Thread {
            try {
                runBlocking {
                    assertFalse(
                        presenter.show(
                            messageUpdate("msg-a", previewText = "new", timestampMs = 1_000L),
                            shortNpub = { "npub1test" },
                        ),
                    )
                }
            } catch (throwable: Throwable) {
                showFailure.set(throwable)
            } finally {
                showFinished.countDown()
            }
        }.start()
        showBeforeWrite.awaitSignal()

        Thread {
            try {
                assertTrue(runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) })
            } catch (throwable: Throwable) {
                dismissFailure.set(throwable)
            } finally {
                dismissFinished.countDown()
            }
        }.start()
        dismissAwaitingLock.awaitSignal()

        allowShowWrite.countDown()
        showFinished.awaitSignal()
        dismissFinished.awaitSignal()
        showFailure.get()?.let { throw it }
        dismissFailure.get()?.let { throw it }
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** A platform write that overlaps conversation opening cancels itself before releasing the card lock. */
    @Test
    fun conversationDismissDuringCompletedWriteMakesShowCancelItsCard() {
        val conversation = conversationKey()
        val presenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val showAfterWrite = CountDownLatch(1)
        val dismissAwaitingLock = CountDownLatch(1)
        val allowShowToFinish = CountDownLatch(1)
        val showFinished = CountDownLatch(1)
        val dismissFinished = CountDownLatch(1)
        val showResult = AtomicBoolean(true)
        val showFailure = AtomicReference<Throwable>()
        val dismissFailure = AtomicReference<Throwable>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        barrier == ConversationCardBarrier.AFTER_WRITE
                    ) {
                        if (notificationTag == conversation.tag && notificationId == conversation.id) {
                            showAfterWrite.countDown()
                            allowShowToFinish.awaitSignal()
                        }
                    }
                }

                override fun onAwaitingLock(
                    op: ConversationCardOp,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.DISMISS_CANCEL &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        dismissAwaitingLock.countDown()
                    }
                }
            }

        Thread {
            try {
                showResult.set(
                    runBlocking {
                        presenter.show(
                            messageUpdate("msg-a", previewText = "new", timestampMs = 1_000L),
                            shortNpub = { "npub1test" },
                        )
                    },
                )
            } catch (throwable: Throwable) {
                showFailure.set(throwable)
            } finally {
                showFinished.countDown()
            }
        }.start()
        showAfterWrite.awaitSignal()

        Thread {
            try {
                assertTrue(runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) })
            } catch (throwable: Throwable) {
                dismissFailure.set(throwable)
            } finally {
                dismissFinished.countDown()
            }
        }.start()
        dismissAwaitingLock.awaitSignal()

        allowShowToFinish.countDown()
        showFinished.awaitSignal()
        dismissFinished.awaitSignal()
        showFailure.get()?.let { throw it }
        dismissFailure.get()?.let { throw it }
        assertFalse(showResult.get())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** A nickname rewrite that loses dismissal ownership cannot repost its stale card. */
    @Suppress("LongMethod") // The complete latch ordering is the regression contract for this race.
    @Test
    fun conversationDismissOwnsNicknameRewriteThatLandsAfterItsCutoff() {
        val conversation = conversationKey()
        manager.notify(conversation.tag, conversation.id, context.messagingNotification("msg-a", "hello" to 1_000L))
        val refreshReadyToWrite = CountDownLatch(1)
        val allowRefreshWrite = CountDownLatch(1)
        val refreshFinished = CountDownLatch(1)
        val dismissalReadStarted = CountDownLatch(1)
        val allowDismissalRead = CountDownLatch(1)
        val dismissFinished = CountDownLatch(1)
        val dismissalInspectionClaimed = AtomicBoolean()
        val dismissalReadStartedAtMs = AtomicLong()
        val refreshFailure = AtomicReference<Throwable>()
        val dismissFailure = AtomicReference<Throwable>()
        val presenter =
            LocalNotificationPresenter(
                context = context,
                groupReconciliation = {},
                notificationPoster = { _, tag, id, notification ->
                    refreshReadyToWrite.countDown()
                    allowRefreshWrite.awaitSignal()
                    manager.notify(tag, id, notification)
                },
                dismissalRetryDelay = {},
                activeNotificationsProvider = {
                    if (
                        refreshReadyToWrite.count == 0L &&
                        allowRefreshWrite.count == 1L &&
                        dismissalInspectionClaimed.compareAndSet(false, true)
                    ) {
                        dismissalReadStartedAtMs.set(System.currentTimeMillis())
                        dismissalReadStarted.countDown()
                        allowDismissalRead.awaitSignal()
                        manager.activeNotifications
                            .map { live ->
                                StatusBarNotification(
                                    context.packageName,
                                    context.packageName,
                                    live.id,
                                    live.tag,
                                    1_000,
                                    0,
                                    0,
                                    live.notification,
                                    Process.myUserHandle(),
                                    Long.MAX_VALUE,
                                )
                            }.toTypedArray()
                    } else {
                        manager.activeNotifications
                    }
                },
            )

        Thread {
            try {
                assertEquals(1, runBlocking { presenter.refreshContactSenderName(ACCOUNT, SENDER, "Ally") })
            } catch (throwable: Throwable) {
                refreshFailure.set(throwable)
            } finally {
                refreshFinished.countDown()
            }
        }.start()
        refreshReadyToWrite.awaitSignal()

        Thread {
            try {
                assertTrue(runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) })
            } catch (throwable: Throwable) {
                dismissFailure.set(throwable)
            } finally {
                dismissFinished.countDown()
            }
        }.start()
        dismissalReadStarted.awaitSignal()
        while (System.currentTimeMillis() <= dismissalReadStartedAtMs.get()) Thread.yield()
        allowRefreshWrite.countDown()
        refreshFinished.awaitSignal()
        allowDismissalRead.countDown()
        dismissFinished.awaitSignal()
        refreshFailure.get()?.let { throw it }
        dismissFailure.get()?.let { throw it }

        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Dismissal invalidates a show that registered before it could enter the card lock. */
    @Test
    fun conversationDismissInvalidatesPostThatHasRegisteredButNotReachedTheLock() {
        val conversation = conversationKey()
        val presenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val showRegistered = CountDownLatch(1)
        val allowShowToContinue = CountDownLatch(1)
        val showFinished = CountDownLatch(1)
        val showResult = AtomicBoolean(true)
        val showFailure = AtomicReference<Throwable>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                /** Holds the registered post so opening can invalidate it before the card lock. */
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        barrier == ConversationCardBarrier.AFTER_REGISTER &&
                        notificationTag == conversation.tag &&
                        notificationId == conversation.id
                    ) {
                        showRegistered.countDown()
                        allowShowToContinue.awaitSignal()
                    }
                }
            }

        Thread {
            try {
                showResult.set(
                    runBlocking {
                        presenter.show(
                            messageUpdate("msg-a", previewText = "stale", timestampMs = 1_000L),
                            shortNpub = { "npub1test" },
                        )
                    },
                )
            } catch (throwable: Throwable) {
                showFailure.set(throwable)
            } finally {
                showFinished.countDown()
            }
        }.start()
        showRegistered.awaitSignal()

        assertTrue(runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) })
        allowShowToContinue.countDown()

        showFinished.awaitSignal()
        showFailure.get()?.let { throw it }
        assertTrue(!showResult.get())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Opening a conversation invalidates an opaque invite registered before the opening boundary. */
    @Test
    fun conversationDismissInvalidatesOpaqueInviteRegisteredBeforeTheOpen() {
        val presenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val invite = groupInviteUpdate()
        val showRegistered = CountDownLatch(1)
        val allowShowToContinue = CountDownLatch(1)
        val showFinished = CountDownLatch(1)
        val showResult = AtomicBoolean(true)
        val showFailure = AtomicReference<Throwable>()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                /** Holds the opaque invite after registration so opening can invalidate it deterministically. */
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.SHOW_NOTIFY &&
                        barrier == ConversationCardBarrier.AFTER_REGISTER &&
                        notificationTag == invite.notificationKey
                    ) {
                        showRegistered.countDown()
                        allowShowToContinue.awaitSignal()
                    }
                }
            }

        Thread {
            try {
                showResult.set(
                    runBlocking {
                        presenter.show(invite, shortNpub = { "npub1test" })
                    },
                )
            } catch (throwable: Throwable) {
                showFailure.set(throwable)
            } finally {
                showFinished.countDown()
            }
        }.start()
        showRegistered.awaitSignal()

        assertTrue(runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) })
        allowShowToContinue.countDown()

        showFinished.awaitSignal()
        showFailure.get()?.let { throw it }
        assertFalse(showResult.get())
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Off-lock preparation neither mints an action token for a rejected show nor overwrites a published card. */
    @Test
    fun offLockPreparationLeavesPublishedActionsUntouchedAndSkipsRejectedTokenMint() =
        runBlocking {
            val conversation = conversationKey()
            val presenter = LocalNotificationPresenter(context, groupReconciliation = {})
            NotificationTapTokens.create(context).removeAction(conversation.tag)
            val actionKey = NotificationTapTokens.storageKey(NotificationTapTokens.actionTokenKey(conversation.tag))
            val prefs = context.getSharedPreferences("notification_tap_tokens", Context.MODE_PRIVATE)

            val allowPost = AtomicBoolean(true)
            ConversationCardPostSynchronizer.testHook = rejectBeforeCardLock(conversation.tag, allowPost)
            assertFalse(
                presenter.show(
                    messageUpdate("msg-rejected", previewText = "rejected", timestampMs = 1_000L),
                    isPostStillAllowed = { allowPost.get() },
                    shortNpub = { "npub1test" },
                ),
            )
            assertTrue(manager.activeNotifications.isEmpty())
            assertTrue(prefs.getString(actionKey, null) == null)

            ConversationCardPostSynchronizer.testHook = null
            assertTrue(
                presenter.show(
                    messageUpdate("msg-a", previewText = "published", timestampMs = 2_000L),
                    shortNpub = { "npub1test" },
                ),
            )
            context.assertActiveConversationCard(conversation, "msg-a", exactMessageTexts = listOf("published"))

            allowPost.set(true)
            ConversationCardPostSynchronizer.testHook = rejectBeforeCardLock(conversation.tag, allowPost)
            assertFalse(
                presenter.show(
                    messageUpdate("msg-b", previewText = "stale off-lock", timestampMs = 3_000L),
                    isPostStillAllowed = { allowPost.get() },
                    shortNpub = { "npub1test" },
                ),
            )
            context.assertActiveConversationCard(conversation, "msg-a", exactMessageTexts = listOf("published"))
        }
}

private const val ACCOUNT = "account-a"
private const val GROUP = "group-a"
private const val SENDER = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
private const val TEST_CHANNEL = "reply-race-test"

private fun rejectBeforeCardLock(
    tag: String,
    allowPost: AtomicBoolean,
): ConversationCardTestHook =
    object : ConversationCardTestHook {
        override fun onAwaitingLock(
            op: ConversationCardOp,
            notificationTag: String,
            notificationId: Int,
        ) {
            if (op == ConversationCardOp.SHOW_NOTIFY && notificationTag == tag) allowPost.set(false)
        }
    }

private fun Context.assertActiveConversationCard(
    conversation: NotificationDismissalKey,
    expectedMessageIdHex: String,
    exactMessageTexts: List<String>? = null,
    requiredMessageTexts: List<String> = emptyList(),
) {
    val manager = getSystemService(NotificationManager::class.java)
    assertEquals(
        listOf(conversation.tag to conversation.id),
        manager.activeNotifications.map { it.tag to it.id },
    )
    val active = manager.activeNotifications.single().notification
    assertEquals(
        expectedMessageIdHex,
        active.extras.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX),
    )
    val messageTexts = messagingMessageTexts(active)
    if (exactMessageTexts != null) {
        assertEquals(exactMessageTexts, messageTexts)
    }
    requiredMessageTexts.forEach { required ->
        assertTrue("$required missing from $messageTexts", messageTexts.contains(required))
    }
    val tokens = NotificationTapTokens.create(this)
    val parsedActions =
        active.actions.orEmpty().mapNotNull { action ->
            NotificationActions.parse(Shadows.shadowOf(action.actionIntent).savedIntent, tokens::isValidAction)
        }
    assertEquals(
        listOf(NotificationActionKind.REPLY, NotificationActionKind.MARK_READ),
        parsedActions.map { it.kind },
    )
    assertTrue(parsedActions.all { it.target.messageIdHex == expectedMessageIdHex })
}

/** Builds a keyed MessagingStyle card so rename races can identify the sender without text matching. */
private fun Context.messagingNotification(
    messageIdHex: String?,
    vararg lines: Pair<String, Long>,
): android.app.Notification {
    val style = NotificationCompat.MessagingStyle(Person.Builder().setName("Me").build())
    lines.forEach { (text, timestampMs) ->
        style.addMessage(
            text,
            timestampMs,
            Person
                .Builder()
                .setName("Alice")
                .setKey(SENDER)
                .build(),
        )
    }
    return NotificationCompat
        .Builder(this, TEST_CHANNEL)
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setStyle(style)
        .apply {
            messageIdHex?.let {
                addExtras(
                    Bundle().apply {
                        putString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX, it)
                    },
                )
            }
        }.build()
}

private fun messagingMessageTexts(notification: android.app.Notification): List<String> {
    val style =
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            ?: error("expected MessagingStyle")
    return style.messages.map { it.text?.toString().orEmpty() }
}

private fun conversationKey() = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT, GROUP)

/** Builds a new-message notification update with the given id, preview and timestamp. */
private fun messageUpdate(
    messageIdHex: String,
    previewText: String,
    timestampMs: Long,
) = NotificationUpdateFfi(
    notificationKey = "key",
    conversationKey = "conversation",
    trigger = NotificationTriggerFfi.NEW_MESSAGE,
    trafficClass = dev.ipf.marmotkit.NotificationTrafficClassFfi.STANDARD,
    accountRef = ACCOUNT,
    accountIdHex = ACCOUNT,
    groupIdHex = GROUP,
    groupName = "General",
    isDm = false,
    isMention = false,
    messageIdHex = messageIdHex,
    sender = user(displayName = "Alice"),
    receiver = user(accountIdHex = "self", displayName = "Me"),
    previewText = previewText,
    reactionEmoji = null,
    reactedToPreview = null,
    timestampMs = timestampMs,
    isFromSelf = false,
    sticker = null,
)

/** Builds the stable opaque-invite fixture shared by dismissal race tests. */
private fun groupInviteUpdate() =
    NotificationUpdateFfi(
        notificationKey = "opaque-invite-key",
        conversationKey = "conversation",
        trigger = NotificationTriggerFfi.GROUP_INVITE,
        trafficClass = dev.ipf.marmotkit.NotificationTrafficClassFfi.STANDARD,
        accountRef = ACCOUNT,
        accountIdHex = ACCOUNT,
        groupIdHex = GROUP,
        groupName = "General",
        isDm = false,
        isMention = false,
        messageIdHex = null,
        sender = user(displayName = "Alice"),
        receiver = user(accountIdHex = "self", displayName = "Me"),
        previewText = null,
        reactionEmoji = null,
        reactedToPreview = null,
        timestampMs = 1_000L,
        isFromSelf = false,
        sticker = null,
    )

/** Builds a notification identity with a stable sender key for reconciliation tests. */
private fun user(
    accountIdHex: String = SENDER,
    displayName: String? = null,
) = NotificationUserFfi(
    accountIdHex = accountIdHex,
    displayName = displayName,
    pictureUrl = null,
)
