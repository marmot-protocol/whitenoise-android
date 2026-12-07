package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production-path coverage for retracting deleted or hidden content (#3323) and withholding a read message's
 * delayed notification (#2065), driven through the real listener, presenter and card synchronizer.
 */
@Suppress("LargeClass") // Every scenario drives the same process-wide listener, presenter and card fixture.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class NotificationContentRetractionTest : NotificationContentRetractionTestBase() {
    /** A message that is already the conversation's read marker never posts its delayed first card. */
    @Test
    fun readCandidateNeverPostsItsFirstCard() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    onChatListRow = { _, _ -> readRow(marker = MESSAGE_ID) },
                )
            try {
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                val sawCard = pumpFor(NO_POST_WINDOW_MS)

                assertTrue("the gate must read MDK's read state", fixture.chatListRowCalls.get() > 0)
                assertFalse("a read message must never be written, even briefly", sawCard)
            } finally {
                fixture.close()
            }
        }

    /** A newer message after the marker still posts, as does one whose own account has read nothing. */
    @Test
    fun newerUnreadCandidateStillPosts() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    // Another account read this message; that never suppresses this account's card.
                    onChatListRow = { account, _ ->
                        if (account == ACCOUNT_REF) {
                            readRow(marker = OLDER_ID, unread = 1uL, firstUnread = MESSAGE_ID)
                        } else {
                            readRow(marker = MESSAGE_ID)
                        }
                    },
                )
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
            } finally {
                fixture.close()
            }
        }

    /** Unreadable read state withholds the stale candidate instead of alerting. */
    @Test
    fun unreadableReadStateFailsClosed() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    onChatListRow = { _, _ -> throw IllegalStateException("runtime unavailable") },
                )
            try {
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                val sawCard = pumpFor(NO_POST_WINDOW_MS)

                assertTrue(fixture.chatListRowCalls.get() > 0)
                assertFalse(sawCard)
            } finally {
                fixture.close()
            }
        }

    /** A read that commits after the first post cancels the card before detached enrichment can rewrite it. */
    @Test
    fun readAfterFirstPostCancelsTheCardBeforeEnrichment() =
        runBlocking {
            val readCommitted = CountDownLatch(1)
            val calls = AtomicInteger(0)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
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
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                )
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                fixture.awaitRuntimeEventSubscription()

                fixture.emitRuntimeEvent(deletion(MESSAGE_ID))
                awaitCardGone()

                fixture.emitUpdate(fixture.update)
                assertFalse("a replayed candidate must stay fenced", pumpFor(NO_POST_WINDOW_MS))

                fixture.emitUpdate(
                    fixture.update.copy(messageIdHex = NEWER_ID, notificationKey = "startup:account-a:$NEWER_ID"),
                )
                fixture.awaitNotificationPosted()
            } finally {
                fixture.close()
            }
        }

    /** Deleting an older message through MDK's event stream keeps the newer sibling on the card (#3323). */
    @Test
    fun acceptedDeletionOfAnOlderEntryKeepsTheNewerSibling() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = OLDER_ID,
                    previewText = "older deleted text",
                )
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                fixture.awaitRuntimeEventSubscription()
                fixture.emitUpdate(
                    fixture.update.copy(
                        messageIdHex = MESSAGE_ID,
                        notificationKey = "startup:account-a:$MESSAGE_ID",
                        previewText = "newer valid text",
                    ),
                )
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (activeCardText()?.contains("newer valid text") != true) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }

                fixture.emitRuntimeEvent(deletion(OLDER_ID))
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (activeCardText()?.contains("older deleted text") != false) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
            } finally {
                fixture.close()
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
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = OLDER_ID,
                    previewText = "older deleted text",
                )
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                fixture.awaitRuntimeEventSubscription()
                fixture.emitUpdate(
                    fixture.update.copy(
                        messageIdHex = MESSAGE_ID,
                        notificationKey = "startup:account-a:$MESSAGE_ID",
                        previewText = "newer valid text",
                    ),
                )
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (activeCardText()?.contains("newer valid text") != true) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                val old =
                    manager()
                        .activeNotifications
                        .single { it.tag == cardKey.tag && it.id == cardKey.id }
                        .notification
                removeOlderNotificationEntry(fixture, localHide)
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (activeCardText()?.contains("older deleted text") != false) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
                // Only the platform observation moves backwards; the accepted-write registry remains untouched.
                manager().notify(cardKey.tag, cardKey.id, old)
                fixture.emitUpdate(
                    fixture.update.copy(
                        messageIdHex = NEWER_ID,
                        notificationKey = "startup:account-a:$NEWER_ID",
                        previewText = "fresh valid text",
                    ),
                )
                awaitShownMessage(NEWER_ID)
                val text = activeCardText().orEmpty()
                assertTrue(text.contains("newer valid text"))
                assertTrue(text.contains("fresh valid text"))
                assertFalse(text.contains("older deleted text"))
            } finally {
                fixture.close()
            }
        }

    /** Runs the same accepted hide or subscribed deletion event used by both stale-snapshot cases. */
    private suspend fun removeOlderNotificationEntry(
        fixture: NotificationBootstrapTestFixture,
        localHide: Boolean,
    ) {
        if (localHide) {
            val hidden =
                fixture.runOnMainLooperPumping {
                    fixture.appState.hideMessageForMe(ACCOUNT_REF, GROUP_ID, OLDER_ID)
                }
            assertTrue(hidden)
        } else {
            fixture.emitRuntimeEvent(deletion(OLDER_ID))
        }
    }

    /** Awaits C's own accepted card identity, rather than unrelated listener or enrichment activity. */
    private suspend fun awaitShownMessage(messageId: String) {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (manager().activeNotifications.none {
                    it.tag == cardKey.tag &&
                        it.id == cardKey.id &&
                        it.notification.extras
                            .getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX) == messageId
                }
            ) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /** A deletion that lands after the read-state check but before the first write leaves no card. */
    @Test
    fun deletionWhileTheFirstPostIsQueuedLeavesNoCard() =
        runBlocking {
            val checking = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    // Holds the final read-state check open, so the deletion lands after it judged the message unread.
                    onChatListRow = { _, _ ->
                        checking.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        null
                    },
                )
            try {
                fixture.bootstrap()
                awaitLatch(checking)
                fixture.appState.retractNotificationContent(
                    RemovedNotificationMessage(ACCOUNT_REF, GROUP_ID, MESSAGE_ID),
                )
                release.countDown()

                assertFalse(pumpFor(NO_POST_WINDOW_MS))
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** The same queued first post with no deletion still writes, proving the scenario above reaches the write. */
    @Test
    fun queuedFirstPostWithoutDeletionStillWrites() =
        runBlocking {
            val checking = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    onChatListRow = { _, _ ->
                        checking.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        null
                    },
                )
            try {
                fixture.bootstrap()
                awaitLatch(checking)
                release.countDown()
                fixture.awaitNotificationPosted()
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** A successful local hide retracts the card and keeps the hidden message from posting again. */
    @Test
    fun localHideRetractsTheCard() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(context = context, groupIdHex = GROUP_ID, messageIdHex = MESSAGE_ID)
            try {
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
            } finally {
                fixture.close()
            }
        }

    /** A card left by an earlier process is retracted once the event stream opens and MDK reports it deleted. */
    @Test
    fun restartReconciliationRetractsADeletedCard() =
        runBlocking {
            assertRestartReconciliationCancels(
                timeline = { TimelinePageFfi(listOf(record(MESSAGE_ID, 12uL, deleted = true)), false, false) },
                row = { null },
            )
        }

    /** A card left by an earlier process whose message was read meanwhile is cancelled at reconciliation. */
    @Test
    fun restartReconciliationCancelsAReadCard() =
        runBlocking {
            assertRestartReconciliationCancels(
                timeline = { TimelinePageFfi(listOf(record(MESSAGE_ID, 12uL)), false, false) },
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
        run {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val reads = AtomicInteger(0)
            val read = AtomicBoolean(false)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                    onChatListRow = { _, _ ->
                        val wasRead = read.get()
                        reads.incrementAndGet()
                        entered.countDown()
                        check(release.await(30, TimeUnit.SECONDS))
                        readRow(marker = MESSAGE_ID).takeIf { wasRead }
                    },
                    onTimelineMessages = { _, _ -> TimelinePageFfi(listOf(record(MESSAGE_ID, 12uL)), false, false) },
                )
            try {
                assertTrue(LocalNotificationPresenter(context).show(fixture.update, shortNpub = { "sender" }))
                fixture.bootstrap()
                awaitLatch(entered)
                repeat(3) {
                    // A real event resets reconnect backoff and shares the same reconciliation worker.
                    fixture.emitRuntimeEvent(readStateChanged())
                    fixture.endRuntimeEventStreams()
                    fixture.awaitRuntimeEventSubscription()
                }
                assertTrue(
                    "the existing card stays visible while native state is unreadable",
                    pumpFor(NO_POST_WINDOW_MS),
                )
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
    }

    /**
     * A read MDK reports while a card is shown removes it silently (#2065). The card was left by an earlier process,
     * so only the read-state change can reconcile it.
     */
    @Test
    fun readStateChangeRemovesAShownCard() =
        runBlocking {
            val read = AtomicBoolean(false)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                    onChatListRow = { _, _ -> readRow(marker = MESSAGE_ID).takeIf { read.get() } },
                    onTimelineMessages = { _, _ -> TimelinePageFfi(listOf(record(MESSAGE_ID, 12uL)), false, false) },
                )
            try {
                assertTrue(LocalNotificationPresenter(context).show(fixture.update, shortNpub = { "sender" }))
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                pumpFor(NO_POST_WINDOW_MS)
                assertTrue("an unread card survives the stream-open reconciliation", cardActive())

                read.set(true)
                fixture.emitRuntimeEvent(readStateChanged())
                awaitCardGone()
            } finally {
                fixture.close()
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
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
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
                    onTimelineMessages = { _, _ -> TimelinePageFfi(listOf(record(MESSAGE_ID, 12uL)), false, false) },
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
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (calls.get() < 2 || writes.get() < 1) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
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
            try {
                fixture.bootstrap()
                assertTrue(
                    "the encrypted wake marker must be admitted",
                    PushTokenStore.create(context).recordPendingPushWakeCatchUp(),
                )
                fixture.runWithMainLooperPumping { fixture.appState.runPushWakeRecoveryAttempt() }
                fixture.awaitUpdateConsumed()
                repeat(2) { fixture.emitUpdate(fixture.update) }

                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (gateOutcomes.size < 3) {
                        assertFalse("a read delivery must never post", cardActive())
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                assertEquals(
                    "every delivery is withheld at its gate",
                    listOf("read", "read", "read"),
                    gateOutcomes.toList(),
                )
                assertFalse(cardActive())
                assertTrue(fixture.chatListRowCalls.get() >= 3)
            } finally {
                fixture.close()
            }
        }

    /**
     * When MDK state stays unreadable, reconciliation retries and then keeps the shown card for a later pass instead
     * of wiping valid content it cannot verify yet (#3323).
     */
    @Test
    fun unavailableReconciliationStateKeepsTheCardAfterRetries() =
        runBlocking {
            withShortReceiptLoopDelays { assertUnavailableReconciliationStateKeepsTheCard() }
        }

    private suspend fun assertUnavailableReconciliationStateKeepsTheCard() {
        run {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                    onChatListRow = { _, _ -> throw IllegalStateException("runtime unavailable") },
                )
            try {
                assertTrue(LocalNotificationPresenter(context).show(fixture.update, shortNpub = { "sender" }))
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                // The stream-open pass makes three failed reads and then decides; the worker's follow-up pass
                // starts with a fourth read, so by then the first pass's decision has been applied.
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (fixture.chatListRowCalls.get() < 4) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }

                assertTrue("an unverifiable but valid card stays shown", cardActive())
            } finally {
                fixture.close()
            }
        }
    }

    /** A deleted older entry beyond the candidate page is dropped at restart while the newer sibling stays. */
    @Test
    fun restartDropsADeletedOlderEntryAndKeepsTheNewerSibling() =
        runBlocking {
            val olderId = OLDER_ID
            val filler = (1..60).map { record("%064x".format(it), 100uL + it.toULong()) }
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                    onTimelineMessages = { _, _ ->
                        val rows = listOf(record(olderId, 10uL, deleted = true)) + filler + record(MESSAGE_ID, 200uL)
                        TimelinePageFfi(rows, false, false)
                    },
                )
            try {
                val presenter = LocalNotificationPresenter(context)
                val older = fixture.update.copy(messageIdHex = olderId, previewText = "older deleted text")
                assertTrue(presenter.show(older, shortNpub = { "sender" }))
                assertTrue(presenter.show(fixture.update.copy(previewText = "newer valid text"), shortNpub = { "s" }))
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()

                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (activeCardText()?.contains("older deleted text") != false) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                assertTrue(cardActive())
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
            } finally {
                fixture.close()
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
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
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
                val older = fixture.update.copy(previewText = "older valid text")
                assertTrue(LocalNotificationPresenter(context).show(older, shortNpub = { "sender" }))
                olderShown.set(true)
                fixture.bootstrap()
                awaitLatch(snapshotReading)
                newerProjected.set(true)
                fixture.emitUpdate(
                    fixture.update.copy(
                        messageIdHex = MESSAGE_ID,
                        notificationKey = "startup:account-a:$MESSAGE_ID",
                        previewText = "newer posted during snapshot",
                    ),
                )
                awaitCardContaining("newer posted during snapshot")
                val reconciled = observeNextCardReconciliation()
                release.countDown()
                awaitLatch(reconciled)
                assertTrue(activeCardText().orEmpty().contains("newer posted during snapshot"))
                assertTrue(activeCardText().orEmpty().contains("older valid text"))
                pumpFor(NO_POST_WINDOW_MS)

                assertTrue(activeCardText().orEmpty().contains("newer posted during snapshot"))
                assertTrue(activeCardText().orEmpty().contains("older valid text"))
            } finally {
                release.countDown()
                ConversationCardPostSynchronizer.testHook = null
                fixture.close()
            }
        }

    /** Waits until the card includes the required body before releasing the stale native snapshot. */
    private suspend fun awaitCardContaining(text: String) {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (activeCardText()?.contains(text) != true) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /** Signals after the next reconciliation finishes mutating this fixture's message card. */
    private fun observeNextCardReconciliation(): CountDownLatch {
        val reconciled = CountDownLatch(1)
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                /** Ignores writes and other cards so only the targeted reconciliation completes the wait. */
                override fun onLockReleased(
                    op: ConversationCardOp,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    if (
                        op == ConversationCardOp.DISMISS_CANCEL &&
                        notificationTag == cardKey.tag &&
                        notificationId == cardKey.id
                    ) {
                        reconciled.countDown()
                    }
                }
            }
        return reconciled
    }
}
