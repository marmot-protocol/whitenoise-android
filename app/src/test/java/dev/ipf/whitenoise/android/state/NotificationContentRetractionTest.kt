package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production-path coverage for retracting deleted or hidden content (#3323) and withholding a read message's
 * delayed notification (#2065), driven through the real listener, presenter and card synchronizer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class NotificationContentRetractionTest : NotificationContentRetractionTestBase() {
    /** A message that is already the conversation's read marker never posts its delayed first card. */
    @Test
    fun readCandidateNeverPostsItsFirstCard() =
        runBlocking {
            retractionFixture(onChatListRow = { _, _ -> readRow(marker = MESSAGE_ID) }).use { fixture ->
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                val sawCard = pumpFor(NO_POST_WINDOW_MS)
                assertTrue("the gate must read MDK's read state", fixture.chatListRowCalls.get() > 0)
                assertFalse("a read message must never be written, even briefly", sawCard)
            }
        }

    /** A newer message after the marker still posts, as does one whose own account has read nothing. */
    @Test
    fun newerUnreadCandidateStillPosts() =
        runBlocking {
            retractionFixture(
                // Another account read this message; that never suppresses this account's card.
                onChatListRow = { account, _ ->
                    if (account == ACCOUNT_REF) {
                        readRow(marker = OLDER_ID, unread = 1uL, firstUnread = MESSAGE_ID)
                    } else {
                        readRow(marker = MESSAGE_ID)
                    }
                },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
            }
        }

    /** Unreadable read state withholds the stale candidate instead of alerting. */
    @Test
    fun unreadableReadStateFailsClosed() =
        runBlocking {
            retractionFixture(
                onChatListRow = { _, _ -> throw IllegalStateException("runtime unavailable") },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                val sawCard = pumpFor(NO_POST_WINDOW_MS)
                assertTrue(fixture.chatListRowCalls.get() > 0)
                assertFalse(sawCard)
            }
        }

    /** A read that commits after the first post cancels the card before detached enrichment can rewrite it. */
    @Test
    fun readAfterFirstPostCancelsTheCardBeforeEnrichment() =
        runBlocking {
            val readCommitted = CountDownLatch(1)
            val calls = AtomicInteger(0)
            val fixture =
                retractionFixture(
                    onChatListRow = { _, _ ->
                        if (calls.incrementAndGet() == 1) {
                            null
                        } else {
                            check(readCommitted.await(5, TimeUnit.SECONDS))
                            readRow(marker = MESSAGE_ID)
                        }
                    },
                )
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                readCommitted.countDown()
                awaitCardGone()
            } finally {
                readCommitted.countDown()
                fixture.close()
            }
        }

    /** An accepted deletion retracts the card silently, a replay stays fenced, and a newer message still posts. */
    @Test
    fun acceptedDeletionRetractsTheCardAndFencesReplays() =
        runBlocking {
            retractionFixture().use { fixture ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                fixture.awaitRuntimeEventSubscription()
                fixture.emitRuntimeEvent(deletion(MESSAGE_ID))
                awaitCardGone()
                fixture.emitUpdate(fixture.update)
                assertFalse("a replayed candidate must stay fenced", pumpFor(NO_POST_WINDOW_MS))
                fixture.emitUpdate(fixture.updateFor(NEWER_ID))
                fixture.awaitNotificationPosted()
            }
        }

    /** Deleting an older message through MDK's event stream keeps the newer sibling on the card (#3323). */
    @Test
    fun acceptedDeletionOfAnOlderEntryKeepsTheNewerSibling() =
        runBlocking {
            withOlderAndNewerCard { fixture ->
                fixture.emitRuntimeEvent(deletion(OLDER_ID))
                awaitCardNotContaining("older deleted text")
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
            }
        }

    /** Remote deletion cannot return through an older Android tray snapshot when the next message arrives. */
    @Test
    fun remoteDeletionStaysRetractedWhenThePlatformSnapshotLags() = staleSnapshotAfterRemoval(localHide = false)

    /** Local hide uses the same production retraction and retained-history boundary as remote deletion. */
    @Test
    fun localHideStaysRetractedWhenThePlatformSnapshotLags() = staleSnapshotAfterRemoval(localHide = true)

    /** Drives the real event/hide route, then makes Android expose its old A/B payload for C's history read. */
    private fun staleSnapshotAfterRemoval(localHide: Boolean) =
        runBlocking {
            withOlderAndNewerCard { fixture ->
                val old =
                    manager().activeNotifications.single { it.tag == cardKey.tag && it.id == cardKey.id }.notification
                removeOlderNotificationEntry(fixture, localHide)
                awaitCardNotContaining("older deleted text")
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
                // Only the platform observation moves backwards; the accepted-write registry remains untouched.
                manager().notify(cardKey.tag, cardKey.id, old)
                fixture.emitUpdate(fixture.updateFor(NEWER_ID, "fresh valid text"))
                awaitShownMessage(NEWER_ID)
                val text = activeCardText().orEmpty()
                assertTrue(text.contains("newer valid text"))
                assertTrue(text.contains("fresh valid text"))
                assertFalse(text.contains("older deleted text"))
            }
        }

    private suspend fun removeOlderNotificationEntry(
        fixture: NotificationBootstrapTestFixture,
        localHide: Boolean,
    ) {
        if (localHide) {
            val hidden =
                fixture.runOnMainLooperPumping { fixture.appState.hideMessageForMe(ACCOUNT_REF, GROUP_ID, OLDER_ID) }
            assertTrue(hidden)
        } else {
            fixture.emitRuntimeEvent(deletion(OLDER_ID))
        }
    }

    /** A deletion that lands after the read-state check but before the first write leaves no card. */
    @Test
    fun deletionWhileTheFirstPostIsQueuedLeavesNoCard() =
        runBlocking {
            withHeldReadCheck { fixture, release ->
                fixture.appState.retractNotificationContent(
                    RemovedNotificationMessage(ACCOUNT_REF, GROUP_ID, MESSAGE_ID),
                )
                release.countDown()
                assertFalse(pumpFor(NO_POST_WINDOW_MS))
            }
        }

    /** The same queued first post with no deletion still writes, proving the scenario above reaches the write. */
    @Test
    fun queuedFirstPostWithoutDeletionStillWrites() =
        runBlocking {
            withHeldReadCheck { fixture, release ->
                release.countDown()
                fixture.awaitNotificationPosted()
            }
        }

    /** A successful local hide retracts the card and keeps the hidden message from posting again. */
    @Test
    fun localHideRetractsTheCard() =
        runBlocking {
            retractionFixture().use { fixture ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                val hidden =
                    fixture.runOnMainLooperPumping {
                        fixture.appState.hideMessageForMe(ACCOUNT_REF, GROUP_ID, MESSAGE_ID)
                    }
                assertTrue(hidden)
                awaitCardGone()
                fixture.emitUpdate(fixture.update)
                assertFalse(pumpFor(NO_POST_WINDOW_MS))
            }
        }

    @Test
    fun admittedLocalHideRetractsTheCardAfterItsRequestOwnerRetires() =
        runBlocking {
            retractionFixture().use { fixture ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                val admissionChecks = AtomicInteger()
                val hidden =
                    fixture.runOnMainLooperPumping {
                        fixture.appState.hideMessageForMe(
                            ACCOUNT_REF,
                            GROUP_ID,
                            MESSAGE_ID,
                            requireOwner = {
                                if (admissionChecks.incrementAndGet() != 1) {
                                    throw CancellationException("Request owner retired")
                                }
                            },
                        )
                    }
                assertTrue(hidden)
                assertEquals(setOf(MESSAGE_ID), fixture.appState.cachedHiddenMessageIdsInGroup(ACCOUNT_REF, GROUP_ID))
                awaitCardGone()
            }
        }

    /** A card left by an earlier process is retracted once the event stream opens and MDK reports it deleted. */
    @Test
    fun restartReconciliationRetractsADeletedCard() =
        runBlocking {
            assertRestartReconciliationCancels(timeline = { singleMessageTimeline(deleted = true) }, row = { null })
        }

    /** A card left by an earlier process whose message was read meanwhile is cancelled at reconciliation. */
    @Test
    fun restartReconciliationCancelsAReadCard() =
        runBlocking {
            assertRestartReconciliationCancels(
                timeline = { singleMessageTimeline() },
                row = { readRow(marker = MESSAGE_ID) },
            )
        }

    /** Reopening the actual stream cannot multiply a blocked binding, and its latest request still removes the card. */
    @Test
    fun repeatedStreamOpensShareTheReadStateWorker() =
        runBlocking {
            withShortReceiptLoopDelays { assertRepeatedStreamOpensShareTheReadStateWorker() }
        }

    private suspend fun assertRepeatedStreamOpensShareTheReadStateWorker() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger(0)
        val read = AtomicBoolean(false)
        val fixture =
            retractionFixture(
                emitStartupNotification = false,
                onChatListRow = { _, _ ->
                    val wasRead = read.get()
                    reads.incrementAndGet()
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                    readRow(marker = MESSAGE_ID).takeIf { wasRead }
                },
                onTimelineMessages = { _, _ -> singleMessageTimeline() },
            )
        try {
            showCard(fixture.update)
            fixture.bootstrap()
            awaitLatch(entered)
            repeat(3) {
                // A real event resets reconnect backoff and shares the same reconciliation worker.
                fixture.emitRuntimeEvent(readStateChanged())
                fixture.endRuntimeEventStreams()
                fixture.awaitRuntimeEventSubscription()
            }
            assertTrue("the existing card stays visible while native state is unreadable", pumpFor(NO_POST_WINDOW_MS))
            assertEquals("reopens and read changes must share one unfinished binding", 1, reads.get())
            assertEquals("all assertions precede native release", 1L, release.count)
            read.set(true)
            release.countDown()
            awaitCardGone()
            assertEquals("the dirty worker must read again after the stale snapshot", 2, reads.get())
        } finally {
            release.countDown()
            fixture.close()
        }
    }

    /** #2065: a read MDK reports while a card from an earlier process is shown removes it silently. */
    @Test
    fun readStateChangeRemovesAShownCard() =
        runBlocking {
            val read = AtomicBoolean(false)
            retractionFixture(
                emitStartupNotification = false,
                onChatListRow = { _, _ -> readRow(marker = MESSAGE_ID).takeIf { read.get() } },
                onTimelineMessages = { _, _ -> singleMessageTimeline() },
            ).use { fixture ->
                showCard(fixture.update)
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                pumpFor(NO_POST_WINDOW_MS)
                assertTrue("an unread card survives the stream-open reconciliation", cardActive())
                read.set(true)
                fixture.emitRuntimeEvent(readStateChanged())
                awaitCardGone()
            }
        }

    /** A read that commits while the first write is in flight cancels the card once that write lands. */
    @Test
    fun readCommittingDuringTheCheckIsCancelledAfterTheWrite() =
        runBlocking {
            val checking = CountDownLatch(1)
            val release = CountDownLatch(1)
            val calls = AtomicInteger(0)
            val read = AtomicBoolean(false)
            val writes = AtomicInteger(0)
            ConversationCardPostSynchronizer.testHook = countWrites(writes)
            val fixture =
                retractionFixture(
                    onChatListRow = { _, _ ->
                        if (calls.incrementAndGet() == 1) {
                            // The first check reads the pre-read state, then waits while the read commits.
                            checking.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            null
                        } else {
                            readRow(marker = MESSAGE_ID).takeIf { read.get() }
                        }
                    },
                    onTimelineMessages = { _, _ -> singleMessageTimeline() },
                )
            try {
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                awaitLatch(checking)
                read.set(true)
                fixture.emitRuntimeEvent(readStateChanged())
                pumpFor(NO_POST_WINDOW_MS)
                release.countDown()
                // The first write lands, and its read re-check sees the read that committed while it was in flight.
                awaitMainLooper(AWAIT_TIMEOUT_MS) { calls.get() >= 2 && writes.get() >= 1 }
                assertEquals("the first write landed before it was withdrawn", 1, writes.get())
                awaitCardGone()
                assertFalse("the stale card must not come back", pumpFor(NO_POST_WINDOW_MS))
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** Repeated delivery of a read message, and its delivery through push-wake catch-up, never alert. */
    @Test
    fun repeatedAndPushWakeDeliveryOfAReadMessageNeverPosts() =
        runBlocking {
            val gateOutcomes = CopyOnWriteArrayList<String>()
            lateinit var fixture: NotificationBootstrapTestFixture
            fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                    onChatListRow = { _, _ -> readRow(marker = MESSAGE_ID) },
                    onCatchUpAccounts = { fixture.emitNotification() },
                    // A delivery that clears the candidate gate posts right after it; one it withholds never does.
                    notificationFirstPostTimingObserver = { event ->
                        if (event.stage == NotificationFirstPostTimingStage.CandidateGateComplete) {
                            gateOutcomes += event.outcome
                        }
                    },
                )
            fixture.use {
                fixture.bootstrap()
                assertTrue(
                    "the encrypted wake marker must be admitted",
                    PushTokenStore.create(context).recordPendingPushWakeCatchUp(),
                )
                fixture.runWithMainLooperPumping { fixture.appState.runPushWakeRecoveryAttempt() }
                fixture.awaitUpdateConsumed()
                repeat(2) { fixture.emitUpdate(fixture.update) }
                awaitMainLooper(AWAIT_TIMEOUT_MS) {
                    assertFalse("a read delivery must never post", cardActive())
                    gateOutcomes.size >= 3
                }
                assertEquals(
                    "every delivery is withheld at its gate",
                    listOf("read", "read", "read"),
                    gateOutcomes.toList(),
                )
                assertFalse(cardActive())
                assertTrue(fixture.chatListRowCalls.get() >= 3)
            }
        }

    /** #3323: unreadable MDK state retries, then keeps the shown card for a later pass. */
    @Test
    fun unavailableReconciliationStateKeepsTheCardAfterRetries() =
        runBlocking {
            withShortReceiptLoopDelays {
                retractionFixture(
                    emitStartupNotification = false,
                    onChatListRow = { _, _ -> throw IllegalStateException("runtime unavailable") },
                ).use { fixture ->
                    showCard(fixture.update)
                    fixture.bootstrap()
                    fixture.awaitRuntimeEventSubscription()
                    // Three failed reads then a decision; the follow-up's fourth read sees that decision applied.
                    awaitMainLooper(AWAIT_TIMEOUT_MS) { fixture.chatListRowCalls.get() >= 4 }
                    assertTrue("an unverifiable but valid card stays shown", cardActive())
                }
            }
        }

    /** A deleted older entry beyond the candidate page is dropped at restart while the newer sibling stays. */
    @Test
    fun restartDropsADeletedOlderEntryAndKeepsTheNewerSibling() =
        runBlocking {
            val filler = (1..60).map { record("%064x".format(it), 100uL + it.toULong()) }
            retractionFixture(
                emitStartupNotification = false,
                onTimelineMessages = { _, _ ->
                    TimelinePageFfi(
                        listOf(record(OLDER_ID, 10uL, deleted = true)) + filler + record(MESSAGE_ID, 200uL),
                        false,
                        false,
                    )
                },
            ).use { fixture ->
                showCard(fixture.update.copy(messageIdHex = OLDER_ID, previewText = "older deleted text"))
                showCard(fixture.update.copy(previewText = "newer valid text"), shortNpub = "s")
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                awaitCardNotContaining("older deleted text")
                assertTrue(cardActive())
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
            }
        }

    /** A post survives the captured older snapshot and subsequent reads that include its current projection. */
    @Test
    fun aPostLandingDuringTheReconciliationSnapshotStays() =
        runBlocking {
            val snapshotReading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pageReads = AtomicInteger(0)
            val olderShown = AtomicBoolean(false)
            val newerProjected = AtomicBoolean(false)
            val fixture =
                retractionFixture(
                    messageIdHex = OLDER_ID,
                    emitStartupNotification = false,
                    onTimelineMessages = { _, _ ->
                        val page =
                            if (newerProjected.get()) {
                                listOf(record(OLDER_ID, 10uL), record(MESSAGE_ID, 20uL))
                            } else {
                                listOf(record(OLDER_ID, 10uL))
                            }
                        if (olderShown.get() && pageReads.incrementAndGet() == 1) {
                            snapshotReading.countDown()
                            check(release.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                        }
                        TimelinePageFfi(page, false, false)
                    },
                )
            try {
                showCard(fixture.update.copy(previewText = "older valid text"))
                olderShown.set(true)
                fixture.bootstrap()
                awaitLatch(snapshotReading)
                newerProjected.set(true)
                fixture.emitUpdate(fixture.updateFor(MESSAGE_ID, "newer posted during snapshot"))
                awaitCardContaining("newer posted during snapshot")
                val reconciled = observeNextCardReconciliation()
                release.countDown()
                awaitLatch(reconciled)
                assertBothTextsPresent("newer posted during snapshot", "older valid text")
                pumpFor(NO_POST_WINDOW_MS)
                assertBothTextsPresent("newer posted during snapshot", "older valid text")
            } finally {
                release.countDown()
                ConversationCardPostSynchronizer.testHook = null
                fixture.close()
            }
        }

    private fun assertBothTextsPresent(
        first: String,
        second: String,
    ) {
        val text = activeCardText().orEmpty()
        assertTrue(text.contains(first))
        assertTrue(text.contains(second))
    }

    private fun retractionFixture(
        messageIdHex: String = MESSAGE_ID,
        emitStartupNotification: Boolean = true,
        onChatListRow: ((String, String) -> ChatListRowFfi?)? = null,
        onTimelineMessages: ((String, String) -> TimelinePageFfi?)? = null,
    ) = NotificationBootstrapTestFixture(
        context = context,
        groupIdHex = GROUP_ID,
        messageIdHex = messageIdHex,
        emitStartupNotification = emitStartupNotification,
        onChatListRow = onChatListRow,
        onTimelineMessages = onTimelineMessages,
    )

    private fun NotificationBootstrapTestFixture.updateFor(
        messageId: String,
        previewText: String? = update.previewText,
    ) = update.copy(
        messageIdHex = messageId,
        notificationKey = "startup:account-a:$messageId",
        previewText = previewText,
    )

    private fun singleMessageTimeline(deleted: Boolean = false) =
        TimelinePageFfi(
            listOf(record(MESSAGE_ID, 12uL, deleted = deleted)),
            false,
            false,
        )

    private suspend fun showCard(
        update: NotificationUpdateFfi,
        shortNpub: String = "sender",
    ) = assertTrue(LocalNotificationPresenter(context).show(update, shortNpub = { shortNpub }))

    private suspend fun withOlderAndNewerCard(block: suspend (NotificationBootstrapTestFixture) -> Unit) {
        NotificationBootstrapTestFixture(
            context = context,
            groupIdHex = GROUP_ID,
            messageIdHex = OLDER_ID,
            previewText = "older deleted text",
        ).use { fixture ->
            fixture.bootstrap()
            fixture.awaitNotificationPosted()
            fixture.awaitRuntimeEventSubscription()
            fixture.emitUpdate(fixture.updateFor(MESSAGE_ID, "newer valid text"))
            awaitCardContaining("newer valid text")
            block(fixture)
        }
    }

    private suspend fun withHeldReadCheck(run: suspend (NotificationBootstrapTestFixture, CountDownLatch) -> Unit) {
        val checking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture =
            retractionFixture(
                // Holds the final read-state check open, so a concurrent retraction lands after it judged unread.
                onChatListRow = { _, _ ->
                    checking.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    null
                },
            )
        try {
            fixture.bootstrap()
            awaitLatch(checking)
            run(fixture, release)
        } finally {
            release.countDown()
            fixture.close()
        }
    }

    private suspend fun awaitCardContaining(text: String) {
        awaitMainLooper(AWAIT_TIMEOUT_MS) { activeCardText()?.contains(text) == true }
    }

    private suspend fun awaitCardNotContaining(text: String) {
        awaitMainLooper(AWAIT_TIMEOUT_MS) { activeCardText()?.contains(text) == false }
    }

    /** Awaits C's own accepted card identity, rather than unrelated listener or enrichment activity. */
    private suspend fun awaitShownMessage(messageId: String) =
        awaitMainLooper(AWAIT_TIMEOUT_MS) {
            manager().activeNotifications.any {
                it.tag == cardKey.tag &&
                    it.id == cardKey.id &&
                    it.notification.extras
                        .getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX) == messageId
            }
        }

    /** Signals after the next reconciliation finishes mutating this fixture's message card. */
    private fun observeNextCardReconciliation(): CountDownLatch {
        val reconciled = CountDownLatch(1)
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                override fun onLockReleased(
                    op: ConversationCardOp,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    val isThisCard = notificationTag == cardKey.tag && notificationId == cardKey.id
                    if (op == ConversationCardOp.DISMISS_CANCEL && isThisCard) reconciled.countDown()
                }
            }
        return reconciled
    }
}
