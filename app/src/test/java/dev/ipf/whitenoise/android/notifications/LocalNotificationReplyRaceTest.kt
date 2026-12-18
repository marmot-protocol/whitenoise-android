package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.os.Process
import android.service.notification.StatusBarNotification
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalNotificationReplyRaceTest : LocalNotificationPresenterConversationHarness() {
    @Test
    fun replyHandledRepostCannotOverwriteNewerCardPostedDuringCriticalSection() {
        val conversation =
            seedCarriedCard(
                "hello" to 1_000L,
                messageIdHex = "msg-a",
                senderKey = DEFAULT_NOTIFICATION_SENDER_ID,
            )
        val replyPresenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val appStatePresenter = LocalNotificationPresenter(context, groupReconciliation = {})

        val (replyHandled, showPosted) =
            ConversationCardRaceFixture.runSerializedRace(
                firstBarrier =
                    CardBarrierSpec(
                        op = ConversationCardOp.MARK_REPLY_HANDLED,
                        barrier = ConversationCardBarrier.AFTER_READ,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                waiterLock =
                    CardLockWaitSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                first = { replyPresenter.markDirectReplyHandled(conversation.tag, conversation.id, "reply") },
                second = {
                    runBlocking {
                        appStatePresenter.show(
                            messageUpdate("msg-b", previewText = "new during window", timestampMs = 2_000L),
                            shortNpub = { "npub1test" },
                        )
                    }
                },
            )
        assertTrue(replyHandled)
        assertTrue(showPosted)

        replyPresenter.cancelRepliedConversationCardIfSameGeneration(conversation.tag, conversation.id, "msg-a")

        assertActiveConversationCard(
            conversation = conversation,
            expectedMessageIdHex = "msg-b",
            exactMessageTexts = listOf("hello", "new during window"),
        )
    }

    @Test
    fun concurrentShowCannotDropCarriedHistoryReadOutsideLock() {
        val conversation =
            seedCarriedCard(
                "hello" to 1_000L,
                messageIdHex = "msg-a",
                senderKey = DEFAULT_NOTIFICATION_SENDER_ID,
            )
        val presenterB = LocalNotificationPresenter(context, groupReconciliation = {})
        val presenterC = LocalNotificationPresenter(context, groupReconciliation = {})

        val (showB, showC) =
            ConversationCardRaceFixture.runSerializedRace(
                firstBarrier =
                    CardBarrierSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        barrier = ConversationCardBarrier.AFTER_READ,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                waiterLock =
                    CardLockWaitSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                first = {
                    runBlocking {
                        presenterB.show(
                            messageUpdate("msg-b", previewText = "message-b", timestampMs = 2_000L),
                            shortNpub = { "npub1test" },
                        )
                    }
                },
                second = {
                    runBlocking {
                        presenterC.show(
                            messageUpdate("msg-c", previewText = "message-c", timestampMs = 3_000L),
                            shortNpub = { "npub1test" },
                        )
                    }
                },
            )
        assertTrue(showB)
        assertTrue(showC)

        assertActiveConversationCard(
            conversation = conversation,
            expectedMessageIdHex = "msg-c",
            exactMessageTexts = listOf("hello", "message-b", "message-c"),
        )
    }

    @Test
    fun replyCancelCannotDropNewerCardPostedDuringCriticalSection() {
        val conversation =
            seedCarriedCard(
                "hello" to 1_000L,
                messageIdHex = "msg-a",
                senderKey = DEFAULT_NOTIFICATION_SENDER_ID,
            )
        val replyPresenter = LocalNotificationPresenter(context, groupReconciliation = {})
        val appStatePresenter = LocalNotificationPresenter(context, groupReconciliation = {})
        assertTrue(replyPresenter.markDirectReplyHandled(conversation.tag, conversation.id, "reply"))

        val (_, showPosted) =
            ConversationCardRaceFixture.runSerializedRace(
                firstBarrier =
                    CardBarrierSpec(
                        op = ConversationCardOp.CANCEL_IF_SAME_GENERATION,
                        barrier = ConversationCardBarrier.AFTER_READ,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                waiterLock =
                    CardLockWaitSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                first = {
                    replyPresenter.cancelRepliedConversationCardIfSameGeneration(
                        conversation.tag,
                        conversation.id,
                        "msg-a",
                    )
                },
                second = {
                    runBlocking {
                        appStatePresenter.show(
                            messageUpdate("msg-b", previewText = "new during window", timestampMs = 2_000L),
                            shortNpub = { "npub1test" },
                        )
                    }
                },
            )
        assertTrue(showPosted)

        assertActiveConversationCard(
            conversation = conversation,
            expectedMessageIdHex = "msg-b",
            requiredMessageTexts = listOf("new during window"),
        )
    }

    /** Rejects a notification whose foreground-conversation eligibility changes during show. */
    @Test
    fun visibleConversationChangeAfterShowRegistrationPreventsThePost() {
        val postEpoch = StalenessGuard()
        val capturedEpoch = postEpoch.capture()

        val posted =
            ConversationCardRaceFixture.runPausedAtBarrier(
                spec =
                    CardBarrierSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        barrier = ConversationCardBarrier.AFTER_REGISTER,
                    ),
                whilePaused = {
                    postEpoch.advance()
                    postEpoch.advance()
                },
            ) {
                runBlocking {
                    presenter.show(
                        messageUpdate("msg-after-open", previewText = "do not resurrect", timestampMs = 2_000L),
                        isPostStillAllowed = { postEpoch.isCurrent(capturedEpoch) },
                        shortNpub = { "npub1test" },
                    )
                }
            }

        assertFalse(posted)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Conversation opening waits for a registered write, then cancels that write before completion. */
    @Test
    fun conversationDismissWaitsForInFlightPostThenCancelsIt() {
        val conversation = conversationKey()

        val (showPosted, dismissed) =
            ConversationCardRaceFixture.runSerializedRace(
                firstBarrier =
                    CardBarrierSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        barrier = ConversationCardBarrier.BEFORE_WRITE,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                waiterLock =
                    CardLockWaitSpec(
                        op = ConversationCardOp.DISMISS_CANCEL,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                first = {
                    runBlocking {
                        presenter.show(
                            messageUpdate("msg-a", previewText = "new", timestampMs = 1_000L),
                            shortNpub = { "npub1test" },
                        )
                    }
                },
                second = { runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) } },
            )

        assertFalse(showPosted)
        assertTrue(dismissed)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** A platform write that overlaps conversation opening cancels itself before releasing the card lock. */
    @Test
    fun conversationDismissDuringCompletedWriteMakesShowCancelItsCard() {
        val conversation = conversationKey()

        val (showPosted, dismissed) =
            ConversationCardRaceFixture.runSerializedRace(
                firstBarrier =
                    CardBarrierSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        barrier = ConversationCardBarrier.AFTER_WRITE,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                waiterLock =
                    CardLockWaitSpec(
                        op = ConversationCardOp.DISMISS_CANCEL,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                first = {
                    runBlocking {
                        presenter.show(
                            messageUpdate("msg-a", previewText = "new", timestampMs = 1_000L),
                            shortNpub = { "npub1test" },
                        )
                    }
                },
                second = { runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) } },
            )

        assertFalse(showPosted)
        assertTrue(dismissed)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** A nickname rewrite that loses dismissal ownership cannot repost its stale card. */
    @Test
    fun conversationDismissOwnsNicknameRewriteThatLandsAfterItsCutoff() {
        seedCarriedCard("hello" to 1_000L, messageIdHex = "msg-a", senderKey = DEFAULT_NOTIFICATION_SENDER_ID)
        val refreshReadyToWrite = CountDownLatch(1)
        val allowRefreshWrite = CountDownLatch(1)
        val dismissalReadStarted = CountDownLatch(1)
        val allowDismissalRead = CountDownLatch(1)
        val dismissalReadStartedAtMs = AtomicLong()
        val racingPresenter =
            nicknameRefreshRacePresenter(
                refreshReadyToWrite = refreshReadyToWrite,
                allowRefreshWrite = allowRefreshWrite,
                dismissalReadStarted = dismissalReadStarted,
                allowDismissalRead = allowDismissalRead,
                dismissalReadStartedAtMs = dismissalReadStartedAtMs,
            )

        val refreshWorker =
            ConversationCardRaceFixture.startWorker {
                runBlocking {
                    racingPresenter.refreshContactSenderName(ACCOUNT, DEFAULT_NOTIFICATION_SENDER_ID, "Ally")
                }
            }
        try {
            refreshReadyToWrite.awaitSignal()
            val dismissWorker =
                ConversationCardRaceFixture.startWorker {
                    runBlocking { racingPresenter.dismissConversationMessages(ACCOUNT, GROUP) }
                }
            dismissalReadStarted.awaitSignal()
            while (System.currentTimeMillis() <= dismissalReadStartedAtMs.get()) Thread.yield()
            allowRefreshWrite.countDown()
            assertEquals(1, refreshWorker.awaitResult())
            allowDismissalRead.countDown()
            assertTrue(dismissWorker.awaitResult())
        } finally {
            allowRefreshWrite.countDown()
            allowDismissalRead.countDown()
        }

        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Dismissal invalidates a show that registered before it could enter the card lock. */
    @Test
    fun conversationDismissInvalidatesPostThatHasRegisteredButNotReachedTheLock() {
        val conversation = conversationKey()

        val posted =
            ConversationCardRaceFixture.runPausedAtBarrier(
                spec =
                    CardBarrierSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        barrier = ConversationCardBarrier.AFTER_REGISTER,
                        tag = conversation.tag,
                        id = conversation.id,
                    ),
                whilePaused = { assertTrue(runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) }) },
            ) {
                runBlocking {
                    presenter.show(
                        messageUpdate("msg-a", previewText = "stale", timestampMs = 1_000L),
                        shortNpub = { "npub1test" },
                    )
                }
            }

        assertFalse(posted)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Opening a conversation invalidates an opaque invite registered before the opening boundary. */
    @Test
    fun conversationDismissInvalidatesOpaqueInviteRegisteredBeforeTheOpen() {
        val invite = groupInviteUpdate(notificationKey = "opaque-invite-key")

        val posted =
            ConversationCardRaceFixture.runPausedAtBarrier(
                spec =
                    CardBarrierSpec(
                        op = ConversationCardOp.SHOW_NOTIFY,
                        barrier = ConversationCardBarrier.AFTER_REGISTER,
                        tag = invite.notificationKey,
                    ),
                whilePaused = { assertTrue(runBlocking { presenter.dismissConversationMessages(ACCOUNT, GROUP) }) },
            ) {
                runBlocking { presenter.show(invite, shortNpub = { "npub1test" }) }
            }

        assertFalse(posted)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** Off-lock preparation neither mints an action token for a rejected show nor overwrites a published card. */
    @Test
    fun offLockPreparationLeavesPublishedActionsUntouchedAndSkipsRejectedTokenMint() =
        runBlocking {
            val conversation = conversationKey()
            NotificationTapTokens.create(context).removeAction(conversation.tag)
            val actionKey = NotificationTapTokens.storageKey(NotificationTapTokens.actionTokenKey(conversation.tag))
            val prefs = context.getSharedPreferences("notification_tap_tokens", Context.MODE_PRIVATE)

            val allowPost = AtomicBoolean(true)
            ConversationCardPostSynchronizer.testHook =
                ConversationCardRaceFixture.onAwaitingLockHook(
                    CardLockWaitSpec(ConversationCardOp.SHOW_NOTIFY, tag = conversation.tag),
                ) { allowPost.set(false) }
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
            assertActiveConversationCard(conversation, "msg-a", exactMessageTexts = listOf("published"))

            allowPost.set(true)
            ConversationCardPostSynchronizer.testHook =
                ConversationCardRaceFixture.onAwaitingLockHook(
                    CardLockWaitSpec(ConversationCardOp.SHOW_NOTIFY, tag = conversation.tag),
                ) { allowPost.set(false) }
            assertFalse(
                presenter.show(
                    messageUpdate("msg-b", previewText = "stale off-lock", timestampMs = 3_000L),
                    isPostStillAllowed = { allowPost.get() },
                    shortNpub = { "npub1test" },
                ),
            )
            assertActiveConversationCard(conversation, "msg-a", exactMessageTexts = listOf("published"))
        }

    private fun nicknameRefreshRacePresenter(
        refreshReadyToWrite: CountDownLatch,
        allowRefreshWrite: CountDownLatch,
        dismissalReadStarted: CountDownLatch,
        allowDismissalRead: CountDownLatch,
        dismissalReadStartedAtMs: AtomicLong,
    ): LocalNotificationPresenter {
        val dismissalInspectionClaimed = AtomicBoolean()
        return LocalNotificationPresenter(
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
                    staleMaxPostTimeSnapshot()
                } else {
                    manager.activeNotifications
                }
            },
        )
    }

    private fun staleMaxPostTimeSnapshot(): Array<StatusBarNotification> =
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

    private fun assertActiveConversationCard(
        conversation: NotificationDismissalKey,
        expectedMessageIdHex: String,
        exactMessageTexts: List<String>? = null,
        requiredMessageTexts: List<String> = emptyList(),
    ) {
        assertEquals(
            listOf(conversation.tag to conversation.id),
            manager.activeNotifications.map { it.tag to it.id },
        )
        val active = activeNotification()
        assertEquals(
            expectedMessageIdHex,
            active.extras.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX),
        )
        val messageTexts = active.messagingTexts()
        if (exactMessageTexts != null) {
            assertEquals(exactMessageTexts, messageTexts)
        }
        requiredMessageTexts.forEach { required ->
            assertTrue("$required missing from $messageTexts", messageTexts.contains(required))
        }
        val tokens = NotificationTapTokens.create(context)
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

    private fun conversationKey() = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT, GROUP)

    private fun messageUpdate(
        messageIdHex: String,
        previewText: String,
        timestampMs: Long,
    ) = notificationUpdate(
        messageIdHex = messageIdHex,
        notificationKey = "key",
        conversationKey = "conversation",
        previewText = previewText,
        timestampMs = timestampMs,
    )

    private companion object {
        const val ACCOUNT = NotificationFixtureDefaults.ACCOUNT_REF
        const val GROUP = NotificationFixtureDefaults.GROUP_ID_HEX
    }
}
