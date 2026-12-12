package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.PushTokenStore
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class NotificationContentRetractionTest : NotificationContentRetractionTestBase() {
    @Test
    fun readCandidateNeverPostsItsFirstCard() {
        assertStartupCandidateWithheld { _, _ -> readRow(marker = MESSAGE_ID) }
    }

    @Test
    fun newerUnreadCandidateStillPosts() =
        runBlocking {
            retractionFixture(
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

    @Test
    fun unreadableReadStateFailsClosed() {
        assertStartupCandidateWithheld { _, _ -> throw IllegalStateException("runtime unavailable") }
    }

    @Test
    fun readAfterFirstPostCancelsTheCardBeforeEnrichment() =
        runBlocking {
            val readCommitted = CountDownLatch(1)
            val calls = AtomicInteger(0)
            withLatchedFixture(
                release = readCommitted,
                fixture =
                    retractionFixture(
                        onChatListRow = { _, _ ->
                            if (calls.incrementAndGet() == 1) {
                                null
                            } else {
                                check(readCommitted.await(5, TimeUnit.SECONDS))
                                readRow(marker = MESSAGE_ID)
                            }
                        },
                    ),
            ) { fixture ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                readCommitted.countDown()
                awaitCardGone()
            }
        }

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

    @Test
    fun acceptedDeletionOfAnOlderEntryKeepsTheNewerSibling() =
        runBlocking {
            withOlderAndNewerCard { fixture ->
                fixture.emitRuntimeEvent(deletion(OLDER_ID))
                awaitCardNotContaining("older deleted text")
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
            }
        }

    @Test
    fun remoteDeletionStaysRetractedWhenThePlatformSnapshotLags() = staleSnapshotAfterRemoval(localHide = false)

    @Test
    fun localHideStaysRetractedWhenThePlatformSnapshotLags() = staleSnapshotAfterRemoval(localHide = true)

    private fun staleSnapshotAfterRemoval(localHide: Boolean) =
        runBlocking {
            withOlderAndNewerCard { fixture ->
                val old = checkNotNull(manager().activeCardFor(cardKey.tag, cardKey.id))
                if (localHide) {
                    assertTrue(
                        fixture.runOnMainLooperPumping {
                            fixture.appState.hideMessageForMe(ACCOUNT_REF, GROUP_ID, OLDER_ID)
                        },
                    )
                } else {
                    fixture.emitRuntimeEvent(deletion(OLDER_ID))
                }
                awaitCardNotContaining("older deleted text")
                assertTrue(activeCardText().orEmpty().contains("newer valid text"))
                manager().notify(cardKey.tag, cardKey.id, old)
                fixture.emitUpdate(fixture.updateFor(NEWER_ID, "fresh valid text"))
                awaitShownMessage(NEWER_ID)
                assertBothTextsPresent("newer valid text", "fresh valid text")
                assertFalse(activeCardText().orEmpty().contains("older deleted text"))
            }
        }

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

    @Test
    fun queuedFirstPostWithoutDeletionStillWrites() =
        runBlocking {
            withHeldReadCheck { fixture, release ->
                release.countDown()
                fixture.awaitNotificationPosted()
            }
        }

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
    fun restartReconciliationRetractsADeletedCard() =
        runBlocking {
            assertRestartReconciliationCancels(timeline = { singleMessageTimeline(deleted = true) }, row = { null })
        }

    @Test
    fun restartReconciliationCancelsAReadCard() =
        runBlocking {
            assertRestartReconciliationCancels(
                timeline = { singleMessageTimeline() },
                row = { readRow(marker = MESSAGE_ID) },
            )
        }

    @Test
    fun repeatedStreamOpensShareTheReadStateWorker() =
        runBlocking {
            withShortReceiptLoopDelays {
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
                withLatchedFixture(release, fixture) {
                    showCard(fixture.update)
                    fixture.bootstrap()
                    awaitLatch(entered)
                    repeat(3) {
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
                }
            }
        }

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
                            checking.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            null
                        } else {
                            readRow(marker = MESSAGE_ID).takeIf { read.get() }
                        }
                    },
                    onTimelineMessages = { _, _ -> singleMessageTimeline() },
                )
            withLatchedFixture(release, fixture) {
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                awaitLatch(checking)
                read.set(true)
                fixture.emitRuntimeEvent(readStateChanged())
                pumpFor(NO_POST_WINDOW_MS)
                release.countDown()
                awaitMainLooper(AWAIT_TIMEOUT_MS) { calls.get() >= 2 && writes.get() >= 1 }
                assertEquals("the first write landed before it was withdrawn", 1, writes.get())
                awaitCardGone()
                assertFalse("the stale card must not come back", pumpFor(NO_POST_WINDOW_MS))
            }
        }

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
                assertEquals("every delivery is withheld at its gate", listOf("read", "read", "read"), gateOutcomes)
                assertFalse(cardActive())
                assertTrue(fixture.chatListRowCalls.get() >= 3)
            }
        }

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
                    awaitMainLooper(AWAIT_TIMEOUT_MS) { fixture.chatListRowCalls.get() >= 4 }
                    assertTrue("an unverifiable but valid card stays shown", cardActive())
                }
            }
        }

    @Test
    fun restartDropsADeletedOlderEntryAndKeepsTheNewerSibling() =
        runBlocking {
            val filler = (1..60).map { record("%064x".format(it), 100uL + it.toULong()) }
            val page = listOf(record(OLDER_ID, 10uL, deleted = true)) + filler + record(MESSAGE_ID, 200uL)
            retractionFixture(
                emitStartupNotification = false,
                onTimelineMessages = { _, _ -> TimelinePageFfi(page, false, false) },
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
                            listOfNotNull(
                                record(OLDER_ID, 10uL),
                                record(MESSAGE_ID, 20uL).takeIf { newerProjected.get() },
                            )
                        if (olderShown.get() && pageReads.incrementAndGet() == 1) {
                            snapshotReading.countDown()
                            check(release.await(AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                        }
                        TimelinePageFfi(page, false, false)
                    },
                )
            withLatchedFixture(release, fixture) {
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
            }
        }

    private fun assertStartupCandidateWithheld(onChatListRow: (String, String) -> ChatListRowFfi?) =
        runBlocking {
            retractionFixture(onChatListRow = onChatListRow).use { fixture ->
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                val sawCard = pumpFor(NO_POST_WINDOW_MS)
                assertTrue("the gate must read MDK's read state", fixture.chatListRowCalls.get() > 0)
                assertFalse("a read message must never be written, even briefly", sawCard)
            }
        }

    private suspend fun withLatchedFixture(
        release: CountDownLatch,
        fixture: NotificationBootstrapTestFixture,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        try {
            block(fixture)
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
                onChatListRow = { _, _ ->
                    checking.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    null
                },
            )
        withLatchedFixture(release, fixture) {
            fixture.bootstrap()
            awaitLatch(checking)
            run(fixture, release)
        }
    }

    private suspend fun awaitCardContaining(text: String) {
        awaitMainLooper(AWAIT_TIMEOUT_MS) { activeCardText()?.contains(text) == true }
    }

    private suspend fun awaitCardNotContaining(text: String) {
        awaitMainLooper(AWAIT_TIMEOUT_MS) { activeCardText()?.contains(text) == false }
    }

    private suspend fun awaitShownMessage(messageId: String) =
        awaitMainLooper(AWAIT_TIMEOUT_MS) {
            manager()
                .activeCardFor(cardKey.tag, cardKey.id)
                ?.extras
                ?.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX) == messageId
        }

    private fun observeNextCardReconciliation(): CountDownLatch {
        val reconciled = CountDownLatch(1)
        ConversationCardPostSynchronizer.testHook =
            conversationCardHook(
                onLockReleased = { op, tag, id ->
                    if (op == ConversationCardOp.DISMISS_CANCEL && tag == cardKey.tag && id == cardKey.id) {
                        reconciled.countDown()
                    }
                },
            )
        return reconciled
    }
}
