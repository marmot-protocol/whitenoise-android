package dev.ipf.whitenoise.android.state

import android.app.Notification
import androidx.core.app.NotificationCompat
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.AgentFailureRegistry
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.EXTRA_CONTENT_REDACTED
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NotificationAction
import dev.ipf.whitenoise.android.notifications.NotificationActionKind
import dev.ipf.whitenoise.android.notifications.NotificationActions
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationMarkReadWorker
import dev.ipf.whitenoise.android.notifications.NotificationPreviewMode
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.notifications.NotificationWorkerTestApplication
import dev.ipf.whitenoise.android.notifications.isValidAction
import dev.ipf.whitenoise.android.notifications.markReadAfterNotificationSend
import dev.ipf.whitenoise.android.notifications.notificationActionTargetDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #5569: a failed agent run reaches the tray through the production delivery path, once and without the agent's own
 * text. The turn's row sits below more messages than either candidate page holds and behind the read marker, where
 * MDK leaves it when a later version fails it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class AgentFailureNotificationTest : NotificationContentRetractionTestBase() {
    private val turn = AtomicReference(turnRow())
    private val request = AtomicReference(chatMessage(REQUEST_ID, ME))
    private val marker = AtomicReference(readRow(NEWEST_ID))
    private val failReads = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val writes = AtomicInteger(0)
    private val failureText get() = context.getString(R.string.agent_run_failed)

    /** Starts from a known agent sender and no alerted failure, counting card writes. */
    @Before
    fun startClean() {
        AgentFailureRegistry.clearForTest()
        AgentSenderRegistry.clearForTest()
        ConversationCardPostSynchronizer.testHook = countWrites(writes)
    }

    /** Forgets the process state a test left behind. */
    @After
    fun forgetAgents() {
        AgentFailureRegistry.clearForTest()
        AgentSenderRegistry.clearForTest()
    }

    /** An old, already-read turn that fails posts the fixed sentence on the chat's channel, never provider text. */
    @Test
    fun anOldFailedTurnAlertsWithOnlyTheFixedSentence() =
        withFixture { fixture ->
            AgentSenderRegistry.remember(ACCOUNT_REF, GROUP_ID, AGENT)
            val update = failure(fixture)
            assertEquals(NotificationChannelSpec.AGENT_REPLIES, NotificationChannelSpec.forUpdate(update))
            deliver(fixture, update)
            assertEquals(NotificationChannelSpec.GROUP_MESSAGES, NotificationChannelSpec.forUpdate(update))
            assertCardShowsOnlyFixedSentence()
            // Late content work would resolve the update's own text again.
            pumpFor(NO_POST_WINDOW_MS)
            assertCardShowsOnlyFixedSentence()
        }

    /** An agent failure waits for delivery choices and alerts when the recorded predecessor can be read. */
    @Test
    fun failedTurnSurvivesAWaitingUpgradeReceipt() {
        installLocalStoreTestKeys()
        val previous = "a3b4"
        val resources = ChatUpgradeResources(context)
        resources.remember(ACCOUNT_REF, listOf(previous)) { true }
        assertEquals(GROUP_ID, resources.begin(ACCOUNT_REF, previous, GROUP_ID) { true })
        val attempts = AtomicInteger()
        withFixture(predecessor = previous, verificationReads = attempts) { fixture ->
            deliver(fixture, failure(fixture))
            awaitMainLooper { cardActive() || !fixture.appState.notificationCandidateGate.retries.hasPending }
            assertTrue("the failure survived its first waiting attempt", attempts.get() >= 3)
            assertCardShowsOnlyFixedSentence()
        }
    }

    /** A verified turn still gets a quiet card if its recorded settings remain unavailable at the final wait. */
    @Test
    fun failedTurnUsesAQuietRedactedCardOnTheLastRetry() {
        installLocalStoreTestKeys()
        val predecessor = "a3b4"
        val resources = ChatUpgradeResources(context)
        assertEquals(GROUP_ID, resources.begin(ACCOUNT_REF, predecessor, GROUP_ID) { true })
        val delays = notificationCandidateRetryDelaysMillis
        val reads = AtomicInteger()
        try {
            notificationCandidateRetryDelaysMillis = listOf(20L, 200L)
            withFixture(predecessor = predecessor, verificationReads = reads, firstSuccessfulRead = 4) { fixture ->
                deliver(fixture, failure(fixture))
                awaitMainLooper { reads.get() >= 2 }
                assertFalse(cardActive())
                awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
                assertEquals(3, reads.get())
                val card = checkNotNull(fixture.activeCardNotificationOrNull()) { "expected a verified turn to notify" }
                assertTrue(card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
                assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
                assertFalse(activeCardText().orEmpty().contains(PROVIDER_TEXT))
                assertFalse(activeCardText().orEmpty().contains(failureText))
                turn.set(turnRow(version = 3uL))
                deliver(fixture, failure(fixture).copy(timestampMs = 9_000L))
                assertEquals(1, writes.get())
            }
        } finally {
            notificationCandidateRetryDelaysMillis = delays
        }
    }

    /** A platform write consumes the turn's retry claim even if the posting wait is cancelled. */
    @Test
    fun cancellationAfterTheRedactedCardWriteKeepsTheTurnClaim() =
        withFixture { fixture ->
            val update = failure(fixture)
            val app = fixture.appState
            val first =
                NotificationFirstPost(
                    epoch = app.notificationPostEpoch.capture(),
                    accountCacheEpoch = app.profileCacheLifetime.capture(),
                    engineMuted = false,
                    shouldPost = true,
                    content = null,
                    presentation = NotificationContentPresentation(null, null),
                )
            try {
                fixture.runOnMainLooperPumping {
                    val posting = currentCoroutineContext().job
                    ConversationCardPostSynchronizer.testHook =
                        object : ConversationCardTestHook {
                            override fun onBarrier(
                                op: ConversationCardOp,
                                barrier: ConversationCardBarrier,
                                notificationTag: String,
                                notificationId: Int,
                            ) {
                                if (op == ConversationCardOp.SHOW_NOTIFY &&
                                    barrier == ConversationCardBarrier.AFTER_WRITE
                                ) {
                                    writes.incrementAndGet()
                                    posting.cancel()
                                }
                            }
                        }
                    app.postAgentFailure(
                        update = update,
                        firstPost = first,
                        receivedAtElapsedMs = 0L,
                        failure = NotificationCandidateState.AgentFailure(null, null),
                        redactForUpgrade = true,
                    )
                }
                error("the platform-write barrier did not cancel the caller")
            } catch (_: CancellationException) {
                assertEquals(1, writes.get())
                val card = checkNotNull(fixture.activeCardNotificationOrNull())
                assertTrue(card.extras.getBoolean(EXTRA_CONTENT_REDACTED))
                assertNotNull(AgentFailureRegistry.receipt(ACCOUNT_REF, GROUP_ID, MESSAGE_ID))
            }
        }

    /** A repeated delivery and a later failed version of the same turn stay quiet; another turn alerts. */
    @Test
    fun oneTurnAlertsOnce() =
        withFixture { fixture ->
            deliver(fixture, failure(fixture))
            deliver(fixture, failure(fixture))
            turn.set(turnRow(version = 3uL))
            deliver(fixture, failure(fixture).copy(timestampMs = 9_000L))
            assertEquals(1, writes.get())
            turn.set(turnRow(id = OTHER_TURN_ID))
            deliver(fixture, failure(fixture, OTHER_TURN_ID))
            assertEquals(2, writes.get())
        }

    /** An open chat, a muted chat and an unreadable timeline post nothing and use up no alert. */
    @Test
    fun withheldFailuresCanStillAlertLater() =
        withFixture { fixture ->
            val app = fixture.appState
            fixture.onMain {
                app.setAppInForeground(true)
                app.setActiveConversation(ACCOUNT_REF, GROUP_ID)
            }
            deliver(fixture, failure(fixture))
            assertFalse("the chat is open", cardActive())
            fixture.onMain { app.clearActiveConversation() }

            muted.set(true)
            deliver(fixture, failure(fixture))
            assertFalse("the chat is muted", cardActive())
            muted.set(false)

            failReads.set(true)
            deliver(fixture, failure(fixture))
            assertFalse("an unreadable row proves nothing", cardActive())
            failReads.set(false)

            deliver(fixture, failure(fixture))
            assertCardShowsOnlyFixedSentence()
        }

    /** #6351: with the lock screen in front, the failure is announced without saying what happened. */
    @Test
    fun appLockInFrontHidesTheSentence() =
        withFixture { fixture ->
            fixture.onMain { fixture.appState.setAppInForeground(true) }
            setLockScreen(fixture, true)
            deliver(fixture, failure(fixture))
            assertTrue(cardActive())
            val text = activeCardText().orEmpty()
            assertFalse(text, text.contains(failureText) || text.contains(PROVIDER_TEXT))
        }

    /** The name-only and no-preview settings keep even the fixed sentence off the card. */
    @Test
    fun hiddenPreviewsHideTheSentence() =
        withFixture { fixture ->
            val turns =
                mapOf(NotificationPreviewMode.NAME_ONLY to MESSAGE_ID, NotificationPreviewMode.NONE to OTHER_TURN_ID)
            try {
                turns.forEach { (mode, id) ->
                    assertTrue(NotificationPreviewPreferences.setMode(context, mode) { true })
                    turn.set(turnRow(id = id))
                    deliver(fixture, failure(fixture, id))
                    assertTrue("$mode still shows a card", cardActive())
                    val text = activeCardText().orEmpty()
                    assertFalse(text, text.contains(failureText) || text.contains(PROVIDER_TEXT))
                    manager().cancelAll()
                }
            } finally {
                NotificationPreviewPreferences.setMode(context, NotificationPreviewMode.FULL) { true }
            }
        }

    /** Only the account whose request started the run is alerted in a group. */
    @Test
    fun onlyTheRequesterIsAlertedInAGroup() =
        withFixture { fixture ->
            request.set(chatMessage(REQUEST_ID, OTHER_MEMBER))
            deliver(fixture, failure(fixture))
            assertFalse(cardActive())
            request.set(chatMessage(REQUEST_ID, ME))
            deliver(fixture, failure(fixture))
            assertCardShowsOnlyFixedSentence()
        }

    /**
     * The card's actions mark read everything the chat held when the card was posted, although the turn sits far above
     * it, and nothing that arrived later. Reply still answers the turn itself. The card outlives this process's memory.
     */
    @Test
    fun cardActionsMarkReadWhatTheChatHeldWhenPosted() =
        withFixture { fixture ->
            marker.set(readRow(REQUEST_ID, unread = 251uL).copy(lastMessage = StateRecords.chatListPreview(NEWEST_ID)))
            deliver(fixture, failure(fixture))
            marker.set(readRow(REQUEST_ID, unread = 252uL).copy(lastMessage = StateRecords.chatListPreview(LATER_ID)))
            AgentFailureRegistry.clearForTest()

            val markRead = cardAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            val reply = cardAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            val worker =
                TestListenableWorkerBuilder
                    .from<NotificationMarkReadWorker>(
                        NotificationWorkerTestApplication(context, fixture.appState),
                        NotificationMarkReadWorker::class.java,
                    ).setInputData(NotificationMarkReadWorker.notificationMarkReadRequest(markRead).workSpec.input)
                    .build()
            assertEquals(Result.success(), fixture.runWithMainLooperPumping { worker.doWork() })
            assertEquals(NEWEST_ID, fixture.markReadRequests.last().third)

            fixture.markReadRequests.clear()
            assertEquals(MESSAGE_ID, reply.target.messageIdHex)
            assertTrue(
                fixture.runWithMainLooperPumping { markReadAfterNotificationSend(context, fixture.appState, reply) },
            )
            assertEquals(NEWEST_ID, fixture.markReadRequests.last().third)
        }

    /** An older chat-list message or the failed run itself leaves read-through unset so actions mark the run. */
    @Test
    fun olderChatListMessageAndSameRunFallbackToFailedRun() =
        runBlocking {
            val update = bootstrapNotificationUpdate(GROUP_ID, MESSAGE_ID, PROVIDER_TEXT).copy(accountIdHex = ME)
            val failedTurn = turn.get().copy(timelineAt = 100uL)
            val rows = listOf(request.get(), failedTurn)

            val olderPreview = StateRecords.chatListPreview(REQUEST_ID).copy(timelineAt = failedTurn.timelineAt - 1uL)
            val olderState =
                agentTurnState(update, MESSAGE_ID, rows, readRow(REQUEST_ID).copy(lastMessage = olderPreview)) {
                    error("not on the page")
                }
            assertEquals(NotificationCandidateState.AgentFailure(REQUEST_ID, newestMessageIdHex = null), olderState)

            val sameRunPreview = StateRecords.chatListPreview(MESSAGE_ID).copy(timelineAt = failedTurn.timelineAt)
            val sameRunState =
                agentTurnState(update, MESSAGE_ID, rows, readRow(REQUEST_ID).copy(lastMessage = sameRunPreview)) {
                    error("not on the page")
                }
            assertEquals(NotificationCandidateState.AgentFailure(REQUEST_ID, newestMessageIdHex = null), sameRunState)

            val laterEpochRow =
                chatMessage(NEWEST_ID, OTHER_MEMBER).copy(timelineAt = failedTurn.timelineAt - 5uL)
            val laterEpochPreview =
                StateRecords.chatListPreview(NEWEST_ID).copy(timelineAt = laterEpochRow.timelineAt)
            val laterEpochState =
                agentTurnState(
                    update,
                    MESSAGE_ID,
                    rows + laterEpochRow,
                    readRow(REQUEST_ID).copy(lastMessage = laterEpochPreview),
                ) { error("not on the page") }
            assertEquals(
                NotificationCandidateState.AgentFailure(REQUEST_ID, newestMessageIdHex = NEWEST_ID),
                laterEpochState,
            )

            val target =
                NotificationTarget(
                    accountRef = "alice",
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    kind = NotificationTargetKind.MESSAGE,
                )
            val firstAction =
                NotificationAction(
                    kind = NotificationActionKind.MARK_READ,
                    target = target,
                    notificationTag = "tag",
                    notificationId = 1,
                    readThroughMessageIdHex = NEWEST_ID,
                )
            val sameAction = firstAction.copy()
            val secondAction = firstAction.copy(readThroughMessageIdHex = LATER_ID)
            assertEquals(notificationActionTargetDigest(firstAction), notificationActionTargetDigest(sameAction))
            assertFalse(notificationActionTargetDigest(firstAction) == notificationActionTargetDigest(secondAction))

            val firstReaction = firstAction.copy(kind = NotificationActionKind.REACT)
            val secondReaction = secondAction.copy(kind = NotificationActionKind.REACT)
            assertEquals(notificationActionTargetDigest(firstReaction), notificationActionTargetDigest(secondReaction))
        }

    /**
     * When the initial 30-row timeline page holds the failed turn but misses a newer later-epoch chat head whose
     * wall-clock timestamp is earlier, the candidate gate refreshes before deciding the read-through cursor.
     */
    @Test
    fun staleInitialPageMissingLaterEpochHeadRefreshesBeforeResolvingCursor() =
        runBlocking {
            val failedTurn = turnRow().copy(timelineAt = 100uL)
            val laterEpochHead = chatMessage(NEWEST_ID, OTHER_MEMBER).copy(timelineAt = 95uL)
            val row =
                readRow(REQUEST_ID, unread = 2uL).copy(
                    lastMessage = StateRecords.chatListPreview(NEWEST_ID).copy(timelineAt = 95uL),
                )
            NotificationBootstrapTestFixture(
                context = context,
                groupIdHex = GROUP_ID,
                messageIdHex = MESSAGE_ID,
                emitStartupNotification = false,
                accounts = listOf(stateBAccount(ACCOUNT_REF, ME)),
                onChatListRow = { _, _ -> row },
                onTimelineQuery = { _, query ->
                    val rows =
                        if (query.limit == 30u) {
                            listOf(request.get(), failedTurn)
                        } else {
                            listOf(request.get(), failedTurn, laterEpochHead)
                        }
                    TimelinePageFfi(rows, hasMoreBefore = false, hasMoreAfter = false)
                },
                onChatNotificationSettings = { account, group ->
                    ChatNotificationSettingsFfi(account, ME, group, false, null, 0L, ChatNotificationModeFfi.ALL)
                },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                deliver(fixture, failure(fixture))
                val markRead = cardAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                assertEquals(NEWEST_ID, markRead.markReadMessageIdHex)
            }
        }

    /** Two local accounts in one chat are decided by their own requests and remembered separately. */
    @Test
    fun eachLocalAccountHasItsOwnAlert() =
        runBlocking {
            val update = bootstrapNotificationUpdate(GROUP_ID, MESSAGE_ID, PROVIDER_TEXT)
            val rows = listOf(request.get(), turn.get())

            /** The decision for the local account [id]. */
            suspend fun stateFor(id: String): NotificationCandidateState? {
                val own = update.copy(accountIdHex = id)
                return agentTurnState(own, MESSAGE_ID, rows, null) { error("not on the page") }
            }
            assertEquals(NotificationCandidateState.AgentFailure(null), stateFor(ME))
            assertEquals(NotificationCandidateState.Removed, stateFor(OTHER_MEMBER))

            val emptyReceipt = AgentFailureRegistry.Receipt(null)
            assertTrue(AgentFailureRegistry.claim(ACCOUNT_REF, GROUP_ID, MESSAGE_ID, emptyReceipt))
            assertFalse(AgentFailureRegistry.claim(ACCOUNT_REF, GROUP_ID, MESSAGE_ID.uppercase(), emptyReceipt))
            assertTrue(AgentFailureRegistry.claim("account-b", GROUP_ID, MESSAGE_ID, emptyReceipt))
        }

    /** A turn that a retry finished, or that was cancelled or removed after delivery, posts nothing. */
    @Test
    fun aTurnThatIsNoLongerFailedStaysQuiet() =
        withFixture { fixture ->
            val finished = listOf(AgentItemStateFfi.RUNNING, AgentItemStateFfi.DONE, AgentItemStateFfi.CANCELLED)
            val quiet =
                finished.map { turnRow(state = it, alerts = false) } +
                    turnRow().copy(deleted = true) +
                    turnRow().copy(invalidationStatus = "invalidated")
            quiet.forEach {
                turn.set(it)
                deliver(fixture, failure(fixture))
            }
            assertEquals(0, writes.get())
        }

    /** Other failed items and plain messages keep the ordinary read-state rules, whatever their text says. */
    @Test
    fun onlyATypedTurnIsAFailure() =
        withFixture { fixture ->
            turn.set(turnRow(type = "tool"))
            deliver(fixture, failure(fixture))
            turn.set(chatMessage(MESSAGE_ID, AGENT))
            deliver(fixture, failure(fixture))
            assertFalse(AgentFailureRegistry.isFailure(failure(fixture)))
            assertFalse(activeCardText().orEmpty().contains(failureText))
        }

    /** The next stream open keeps an unseen failure, and a read in the chat after the alert removes it. */
    @Test
    fun reconciliationKeepsAFailureUntilTheChatIsRead() =
        withFixture(subscribe = false) { fixture ->
            // An earlier process left this card; the new one has no memory of having alerted.
            val shown = failure(fixture).copy(previewText = failureText)
            assertTrue(LocalNotificationPresenter(context).show(shown, shortNpub = { "sender" }))
            fixture.bootstrap()
            fixture.awaitRuntimeEventSubscription()
            awaitMainLooper { AgentFailureRegistry.isFailure(failure(fixture)) }
            pumpFor(NO_POST_WINDOW_MS)
            assertCardShowsOnlyFixedSentence()
            deliver(fixture, failure(fixture))
            assertEquals("a restart does not repeat a shown failure", 1, writes.get())

            marker.set(readRow("ee".repeat(32)))
            fixture.emitRuntimeEvent(readStateChanged())
            awaitCardGone()
        }

    /** A failed turn that mentions the user sits on the mention card and stays there until the chat is read. */
    @Test
    fun reconciliationKeepsAFailureOnTheMentionCard() =
        withFixture(subscribe = false) { fixture ->
            // Cleanup keeps any card shown within the last second, so these cards have to be older than that.
            val shownAtMs = System.currentTimeMillis() - 60_000L
            val presenter = LocalNotificationPresenter(context, nowMillis = { shownAtMs })
            val mention = failure(fixture).copy(previewText = failureText, isMention = true)
            assertTrue(presenter.show(mention, shortNpub = { "sender" }))
            // A read message on the ordinary card shows when the cleanup has run.
            assertTrue(presenter.show(failure(fixture, NEWEST_ID), shortNpub = { "sender" }))
            assertTrue(mentionCardActive())
            fixture.bootstrap()
            fixture.awaitRuntimeEventSubscription()
            awaitCardGone()
            pumpFor(NO_POST_WINDOW_MS)
            assertTrue("the user has not seen the failure", mentionCardActive())

            marker.set(readRow("ee".repeat(32)))
            fixture.emitRuntimeEvent(readStateChanged())
            awaitMainLooper { !mentionCardActive() }
        }

    /** The kept entry's rule for each later change, with and without this process's receipt. */
    @Test
    fun aShownFailureLeavesOnceSeenHiddenOrOver() {
        val id = MESSAGE_ID
        val state = NotificationReconciliationState(readRow(NEWEST_ID), emptyList(), emptySet(), mapOf(id to turnRow()))

        fun shows(
            state: NotificationReconciliationState,
            shownAtMs: Long = 60_000L,
            shownDuringRead: Boolean = false,
        ) = isAgentFailureEntryShowable(ACCOUNT_REF, GROUP_ID, id, shownAtMs, shownDuringRead, state)

        assertEquals("shown before the last read message", false, shows(state, shownAtMs = 11_999L))
        assertEquals("not remembered when it leaves", null, AgentFailureRegistry.receipt(ACCOUNT_REF, GROUP_ID, id))
        assertEquals("shown after it", true, shows(state))
        assertNotNull(AgentFailureRegistry.receipt(ACCOUNT_REF, GROUP_ID, id))
        val read = state.copy(row = readRow(REQUEST_ID))
        assertEquals("read since the alert", false, shows(read))
        assertEquals("posted while the marker was read", true, shows(read, shownDuringRead = true))
        assertEquals("hidden here", false, shows(state.copy(hidden = setOf(id))))
        val over = turnRow(state = AgentItemStateFfi.DONE, alerts = false)
        assertEquals("no longer failed", false, shows(state.copy(agentTurns = mapOf(id to over))))
        assertEquals("not a turn", null, shows(state.copy(agentTurns = emptyMap())))
    }

    /** Runs [block] against a started app whose timeline is this test's rows. */
    private fun withFixture(
        subscribe: Boolean = true,
        predecessor: String? = null,
        verificationReads: AtomicInteger = AtomicInteger(),
        firstSuccessfulRead: Int = 3,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) = runBlocking {
        NotificationBootstrapTestFixture(
            context = context,
            groupIdHex = GROUP_ID,
            messageIdHex = MESSAGE_ID,
            emitStartupNotification = false,
            // Startup forgets remembered agents of accounts that are not on this device.
            accounts = listOf(stateBAccount(ACCOUNT_REF, ME)),
            onChatListRow = { _, _ -> marker.get() },
            onPresentedChatListRow = { account, group ->
                if (account == ACCOUNT_REF && group == predecessor) {
                    if (verificationReads.incrementAndGet() < firstSuccessfulRead) error("predecessor read unavailable")
                    MarmotWindowTestFakes
                        .windowSnapshot(ChatListViewFfi.CHATS, listOf(marker.get()))
                        .rows
                        .single()
                } else {
                    null
                }
            },
            onTimelineQuery = { _, query -> page(query) },
            onChatNotificationSettings = { account, group ->
                ChatNotificationSettingsFfi(account, ME, group, muted.get(), null, 0L, ChatNotificationModeFfi.ALL)
            },
        ).use { fixture ->
            if (subscribe) {
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
            }
            block(fixture)
        }
    }

    /** MDK's page for [query]: group cursors ordered by position, and the newest rows without one. */
    private fun page(query: TimelineMessageQueryFfi): TimelinePageFfi {
        val limit = query.limit?.toInt() ?: Int.MAX_VALUE
        if (failReads.get() && limit == 1) throw MarmotKitException.Publish("offline")
        val newer = List(NEWER_ROWS) { chatMessage("c" + it.toString().padStart(63, '0'), OTHER_MEMBER) }
        val rows = listOf(request.get(), turn.get()) + newer + chatMessage(NEWEST_ID, OTHER_MEMBER)

        requireStoredCursor(query, rows)

        /** Where the row [id] sits. */
        fun at(id: String) = rows.indexOfFirst { it.messageIdHex == id }
        val after = query.afterMessageId?.let { rows.drop(at(it) + 1).take(limit) }
        val found = after ?: rows.take(query.beforeMessageId?.let(::at) ?: rows.size).takeLast(limit)
        return TimelinePageFfi(found, hasMoreBefore = false, hasMoreAfter = false)
    }

    /** MDK's update for the failed turn [id], previewing the agent's own text. */
    private fun failure(
        fixture: NotificationBootstrapTestFixture,
        id: String = MESSAGE_ID,
    ): NotificationUpdateFfi =
        fixture.update.copy(
            accountIdHex = ME,
            messageIdHex = id,
            notificationKey = "startup:$ACCOUNT_REF:$id",
            previewText = PROVIDER_TEXT,
            sender = fixture.update.sender.copy(accountIdHex = AGENT),
        )

    /** Runs [update] through production delivery until its first post is decided. */
    private suspend fun deliver(
        fixture: NotificationBootstrapTestFixture,
        update: NotificationUpdateFfi,
    ) = fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(update) }

    /** The agent's turn row, failed unless told otherwise. */
    private fun turnRow(
        id: String = MESSAGE_ID,
        type: String = "turn",
        state: AgentItemStateFfi = AgentItemStateFfi.FAILED,
        alerts: Boolean = true,
        version: ULong = 2uL,
    ) = chatMessage(id, AGENT).copy(
        agentItem =
            AgentItemFfi(
                version = version,
                state = state,
                title = PROVIDER_TEXT,
                harness = "agent",
                itemId = "turn-1",
                seq = 1uL,
                itemType = type,
                fieldsJson = "{}",
                session = null,
                turn = "turn-1",
                startedByMessageIdHex = REQUEST_ID,
                settles = emptyList(),
                alerts = alerts,
            ),
    )

    /** A stored message [id] from [sender]. */
    private fun chatMessage(
        id: String,
        sender: String,
    ): TimelineMessageRecordFfi =
        stateBTimelineRecord()
            .copy(messageIdHex = id, groupIdHex = GROUP_ID, sender = sender, plaintext = PROVIDER_TEXT)

    /** Shows or clears the app-lock screen, whose state production sets only from its own lifecycle. */
    private suspend fun setLockScreen(
        fixture: NotificationBootstrapTestFixture,
        visible: Boolean,
    ) = fixture.onMain {
        AppLockController::class.java
            .getDeclaredMethod("setScreenVisible", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(fixture.appState.appLock, visible)
        Unit
    }

    /** The verified action behind the card's button for [semantic]. */
    private fun cardAction(semantic: Int): NotificationAction {
        val card = manager().activeNotifications.single { it.tag == cardKey.tag && it.id == cardKey.id }.notification
        val button =
            (0 until NotificationCompat.getActionCount(card))
                .mapNotNull { NotificationCompat.getAction(card, it) }
                .single { it.semanticAction == semantic }
        val intent = shadowOf(button.actionIntent).savedIntent
        return requireNotNull(NotificationActions.parse(intent, NotificationTapTokens.create(context)::isValidAction))
    }

    /** Whether the chat's mention card is in the tray. */
    private fun mentionCardActive(): Boolean {
        val key = LocalNotificationFormatter.mentionDismissalKey(ACCOUNT_REF, GROUP_ID)
        return manager().activeNotifications.any { it.tag == key.tag && it.id == key.id }
    }

    /** The card shows the fixed sentence and nothing the agent wrote. */
    private fun assertCardShowsOnlyFixedSentence() {
        val text = activeCardText().orEmpty()
        assertTrue(text, text.contains(failureText))
        assertFalse(text, text.contains(PROVIDER_TEXT))
    }

    private companion object {
        const val PROVIDER_TEXT = "private provider details"
        const val NEWER_ROWS = 250
        val ME = "11".repeat(32)
        val OTHER_MEMBER = "22".repeat(32)
        val AGENT = "33".repeat(32)
        val REQUEST_ID = "44".repeat(32)
        val OTHER_TURN_ID = "55".repeat(32)
        val NEWEST_ID = "dd".repeat(32)
        val LATER_ID = "66".repeat(32)
    }
}
