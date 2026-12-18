package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.MutableIntState
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regressions for #5602: backing out of a conversation while `markTimelineMessageRead` is still in flight
 * must show the chat list read immediately when the visible cursor covers `lastMessage`, let the in-flight
 * native mark-read finish and fold its authoritative row, preserve newer incoming or partial unread state,
 * roll back on genuine native failure, honor explicit manual-unread actions, and fence across runtime or
 * account changes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class ConversationVisibleReadBackNavigationTest : ConversationVisibleReadTestSupport() {
    /** Backing out mid-read clears the chat list immediately while letting the native commit finish. */
    @Test
    fun backingOutWhileMarkReadIsInFlightClearsChatListImmediatelyAndCompletesNativeCommit() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val completed = CompletableDeferred<Unit>()
            val unread = unreadTailRow(unreadCount = 2uL)
            val settled =
                unread.copy(
                    unreadCount = 0uL,
                    hasUnread = false,
                    firstUnreadMessageIdHex = null,
                    lastReadMessageIdHex = MESSAGE_ID,
                    lastReadTimelineAt = 2uL,
                )
            val fixture =
                fixture(unread) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    completed.complete(Unit)
                    settled
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, unread)
                chats.setChatListVisible(false)
                val controller = controller(fixture.appState, unread)

                // Simulate observeConversationVisibleReads cancelling on Back while markTimelineMessageRead suspends.
                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                observerJob.cancel(CancellationException("back navigation"))
                observerJob.join()
                fixture.appState.clearActiveConversation()
                fixture.appState.detachConversationController(controller)
                controller.onCleared()

                // Returning to the chat list while mark-read is still in flight must already show the chat read.
                chats.setChatListVisible(true)
                val optimistic = chats.items.single().projection!!
                assertEquals(0uL, optimistic.unreadCount)
                assertFalse(optimistic.hasUnread)
                assertEquals(0uL, fixture.appState.unreadCountForAccount(ConversationTimelineTestIds.ACCOUNT_REF))

                // Releasing the native call must finish cleanly and fold the authoritative read row.
                release.countDown()
                withTimeout(5_000L) { completed.await() }
                awaitOptimisticReadsSettled(fixture.appState)

                val persisted = chats.items.single().projection!!
                assertEquals(0uL, persisted.unreadCount)
                assertFalse(persisted.hasUnread)
                assertEquals(MESSAGE_ID, persisted.lastReadMessageIdHex)
                assertEquals(2uL, persisted.lastReadTimelineAt)
                assertEquals(0uL, fixture.appState.unreadCountForAccount(ConversationTimelineTestIds.ACCOUNT_REF))
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** A genuine native mark-read failure after Back retires the overlay and restores unread state. */
    @Test
    fun genuineMarkReadFailureAfterBackRollsBackOptimisticChatListReadState() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val unread = unreadTailRow(unreadCount = 3uL)
            val fixture =
                fixture(unread) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    error("native mark-read failed")
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, unread)
                chats.setChatListVisible(false)
                val controller = controller(fixture.appState, unread)

                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                observerJob.cancel(CancellationException("back navigation"))
                observerJob.join()
                chats.setChatListVisible(true)

                // Optimistically cleared while the commit is still running.
                assertEquals(
                    0uL,
                    chats.items
                        .single()
                        .projection!!
                        .unreadCount,
                )
                assertFalse(
                    chats.items
                        .single()
                        .projection!!
                        .hasUnread,
                )

                // When the native commit fails, the overlay must retire and restore the real unread badge.
                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)

                val restored = chats.items.single().projection!!
                assertEquals(3uL, restored.unreadCount)
                assertTrue(restored.hasUnread)
                assertEquals(3uL, fixture.appState.unreadCountForAccount(ConversationTimelineTestIds.ACCOUNT_REF))
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Newer messages arriving mid-flight remain unread despite an older in-flight read overlay. */
    @Test
    fun newerIncomingMessageAndPartialReadAreNeverHiddenByOptimisticReadOverlay() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val newerId = "cc".repeat(32)
            val unread = unreadTailRow(unreadCount = 1uL)
            val fixture =
                fixture(unread) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    unread.copy(
                        unreadCount = 0uL,
                        hasUnread = false,
                        firstUnreadMessageIdHex = null,
                        lastReadMessageIdHex = MESSAGE_ID,
                        lastReadTimelineAt = 2uL,
                    )
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, unread)
                chats.setChatListVisible(false)
                val controller = controller(fixture.appState, unread)

                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                chats.setChatListVisible(true)
                assertEquals(
                    0uL,
                    chats.items
                        .single()
                        .projection!!
                        .unreadCount,
                )

                // A newer message arrives while the earlier mark-read is still in flight.
                val incomingNewer =
                    unread.copy(
                        lastMessage = unread.lastMessage!!.copy(messageIdHex = newerId, timelineAt = 5uL),
                        unreadCount = 1uL,
                        hasUnread = true,
                        firstUnreadMessageIdHex = newerId,
                        activitySortAt = 5uL,
                        updatedAt = 5uL,
                    )
                chats.foldChatRow(incomingNewer, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
                chats.recompute()

                // The newer unread message must stay visible despite the in-flight read of MESSAGE_ID.
                val projectedWithNewer = chats.items.single().projection!!
                assertEquals(1uL, projectedWithNewer.unreadCount)
                assertTrue(projectedWithNewer.hasUnread)
                assertEquals(newerId, projectedWithNewer.firstUnreadMessageIdHex)

                release.countDown()
                observerJob.join()
                awaitOptimisticReadsSettled(fixture.appState)

                val finalProjected = chats.items.single().projection!!
                assertEquals(1uL, finalProjected.unreadCount)
                assertTrue(finalProjected.hasUnread)
                assertEquals(newerId, finalProjected.lastMessage?.messageIdHex)
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Explicit Mark unread waits for an in-flight visible read so MDK persists manual unread last. */
    @Test
    fun explicitMarkUnreadWaitsForInFlightVisibleReadSoMdkPersistsManualUnreadLast() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val manualUnreadEntered = CountDownLatch(1)
            val callOrder = mutableListOf<String>()
            val unread = reminderRow()
            val manualUnreadRow = unread.copy(manuallyMarkedUnread = true, hasUnread = true)
            val clearedRow = unread.copy(manuallyMarkedUnread = false, hasUnread = false)
            val fixture =
                fixture(
                    row = unread,
                    onManualUnread = { flag ->
                        if (flag) manualUnreadEntered.countDown()
                        synchronized(callOrder) { callOrder += "manual:$flag" }
                        if (flag) manualUnreadRow else clearedRow
                    },
                ) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    synchronized(callOrder) { callOrder += "markRead" }
                    clearedRow
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, unread)
                chats.setChatListVisible(false)
                val controller = controller(fixture.appState, unread)

                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                observerJob.cancel(CancellationException("back navigation"))
                observerJob.join()
                chats.setChatListVisible(true)
                assertFalse(chats.items.single().hasUnread)

                // User taps Mark unread while the earlier Back-navigated read is still in flight.
                val markUnreadJob =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        assertTrue(chats.markUnread(chats.items.single()))
                    }
                yield()
                assertFalse(
                    "Mark unread must wait for the in-flight visible read before invoking MDK",
                    manualUnreadEntered.await(150, TimeUnit.MILLISECONDS),
                )
                assertTrue(callOrder.isEmpty())
                assertFalse(markUnreadJob.isCompleted)
                release.countDown()
                markUnreadJob.join()
                awaitOptimisticReadsSettled(fixture.appState)

                assertEquals(listOf("markRead", "manual:true"), callOrder)
                chats.recompute()
                val afterManual = chats.items.single()
                assertTrue(afterManual.projection!!.manuallyMarkedUnread)
                assertTrue(afterManual.hasUnread)

                // A subsequent Mark read clears cleanly without resurrection.
                assertTrue(chats.markAllRead(afterManual))
                chats.recompute()
                assertFalse(chats.items.single().hasUnread)
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Reading an older message below the latest tail does not zero the unread count while in flight. */
    @Test
    fun partialReadBelowLatestMessageDoesNotZeroUnreadCountWhileInFlight() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val newerId = "cc".repeat(32)
            val row = overlappingUnreadRow(newerId)
            val fixture =
                fixture(row) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    row.copy(
                        unreadCount = 1uL,
                        hasUnread = true,
                        firstUnreadMessageIdHex = newerId,
                        lastReadMessageIdHex = MESSAGE_ID,
                        lastReadTimelineAt = 2uL,
                    )
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, row)
                chats.setChatListVisible(false)
                val controller = controller(fixture.appState, row)

                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                chats.setChatListVisible(true)

                // Reading MESSAGE_ID (older than newerId) must not hide the unread count while in flight.
                val projected = chats.items.single().projection!!
                assertEquals(2uL, projected.unreadCount)
                assertTrue(projected.hasUnread)

                release.countDown()
                observerJob.join()
                awaitOptimisticReadsSettled(fixture.appState)
                assertEquals(
                    1uL,
                    chats.items
                        .single()
                        .projection!!
                        .unreadCount,
                )
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Runtime generation replacement fences both the optimistic overlay and late read fold. */
    @Test
    fun runtimeGenerationReplacementFencesOptimisticOverlayAndLateReadFold() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val unread = unreadTailRow(unreadCount = 2uL)
            val readCalls = AtomicInteger()
            val fixture =
                fixture(unread) {
                    readCalls.incrementAndGet()
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    unread.copy(
                        unreadCount = 0uL,
                        hasUnread = false,
                        firstUnreadMessageIdHex = null,
                        lastReadMessageIdHex = MESSAGE_ID,
                        lastReadTimelineAt = 2uL,
                    )
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, unread)
                chats.setChatListVisible(false)
                val controller = controller(fixture.appState, unread)

                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                observerJob.cancel(CancellationException("back navigation"))
                observerJob.join()

                // Bump runtimeGeneration (as sign-out/wipe/runtime replacement does) before the list renders.
                val genField =
                    WhiteNoiseAppState::class.java
                        .getDeclaredField("runtimeGeneration\$delegate")
                        .apply { isAccessible = true }
                (genField.get(fixture.appState) as MutableIntState).intValue++
                chats.setChatListVisible(true)
                chats.recompute()

                // Old runtime generation's optimistic overlay must not apply to the new runtime.
                val before = chats.items.single().projection!!
                assertEquals(2uL, before.unreadCount)
                assertTrue(before.hasUnread)

                // Even after the late native read finishes, it must not fold onto the newer runtime.
                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)

                val after = chats.items.single().projection!!
                assertEquals(1, readCalls.get())
                assertEquals(2uL, after.unreadCount)
                assertTrue(after.hasUnread)
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Switching accounts isolates both the optimistic overlay and late read fold on shared groups. */
    @Test
    fun accountSwitchIsolatesOptimisticOverlayAndLateReadFold() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val unread = unreadTailRow(unreadCount = 2uL)
            val fixture =
                fixture(unread) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    unread.copy(
                        unreadCount = 0uL,
                        hasUnread = false,
                        firstUnreadMessageIdHex = null,
                        lastReadMessageIdHex = MESSAGE_ID,
                        lastReadTimelineAt = 2uL,
                    )
                }
            var otherChats: ChatsController? = null
            try {
                fixture.bootstrap()
                val aliceChats = attachChats(fixture.appState, unread)
                aliceChats.setChatListVisible(false)
                val controller = controller(fixture.appState, unread)

                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                observerJob.cancel(CancellationException("account switch"))
                observerJob.join()

                // Switch the attached chat list to another account that shares the same group ID.
                otherChats =
                    ChatsController(
                        appState = fixture.appState,
                        initialAccountRef = "bob",
                        memberSnapshotLoader = { _, _ -> emptyList() },
                    ).also { bob ->
                        bob.setChatListVisible(false)
                        bob.applyChatListRow(unread)
                        bob.setChatListVisible(true)
                        fixture.appState.attachChatsController(bob)
                    }

                // Alice's in-flight optimistic read must not clear Bob's unread count for the shared group.
                val before = otherChats.items.single().projection!!
                assertEquals(2uL, before.unreadCount)
                assertTrue(before.hasUnread)

                // Even after Alice's native read completes, it must not fold onto Bob's chat list.
                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)

                val after = otherChats.items.single().projection!!
                assertEquals(2uL, after.unreadCount)
                assertTrue(after.hasUnread)
            } finally {
                release.countDown()
                otherChats?.onCleared()
                closeFixture(fixture)
            }
        }

    /** Late mark-read completion does not reinsert a chat evicted or removed from the chat list. */
    @Test
    fun evictedOrRemovedChatIsNotReinsertedWhenLateMarkReadCompletes() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val unread = unreadTailRow(unreadCount = 2uL)
            val fixture =
                fixture(unread) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    unread.copy(
                        unreadCount = 0uL,
                        hasUnread = false,
                        firstUnreadMessageIdHex = null,
                        lastReadMessageIdHex = MESSAGE_ID,
                        lastReadTimelineAt = 2uL,
                    )
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, unread)
                chats.setChatListVisible(false)
                val controller = controller(fixture.appState, unread)

                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                observerJob.cancel(CancellationException("back navigation"))
                observerJob.join()
                controller.onCleared()

                // Evict or locally remove the row before the late mark-read returns.
                chats.replaceChatRows(emptyList())
                chats.setChatListVisible(true)
                chats.recompute()
                assertTrue(chats.items.isEmpty())

                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)
                assertTrue(chats.items.isEmpty())
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Builds an unread chat-list row whose latest message matches [MESSAGE_ID]. */
    private fun unreadTailRow(unreadCount: ULong) =
        notificationChatListRow().copy(
            unreadCount = unreadCount,
            hasUnread = true,
            manuallyMarkedUnread = false,
            firstUnreadMessageIdHex = MESSAGE_ID,
            lastReadMessageIdHex = ConversationTimelineTestIds.MESSAGE_A,
            lastReadTimelineAt = 1uL,
        )

    /** Later-epoch unread and mention state with an earlier timestamp survives Back mark-read completion. */
    @Test
    fun laterEpochEarlierTimestampUnreadSurvivesBackMarkReadCompletion() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val laterEpochId = "dd".repeat(32)
            val base = unreadTailRow(unreadCount = 1uL)
            val epochSevenRow =
                base.copy(
                    lastMessage = base.lastMessage!!.copy(messageIdHex = MESSAGE_ID, timelineAt = 200uL),
                    activitySortAt = 200uL,
                    updatedAt = 200uL,
                )
            val mdkSettledWithEpochEight =
                epochSevenRow.copy(
                    lastMessage = epochSevenRow.lastMessage!!.copy(messageIdHex = laterEpochId, timelineAt = 150uL),
                    unreadCount = 1uL,
                    hasUnread = true,
                    firstUnreadMessageIdHex = laterEpochId,
                    unreadMentionCount = 1uL,
                    unreadMention = true,
                    lastReadMessageIdHex = MESSAGE_ID,
                    lastReadTimelineAt = 200uL,
                )
            val fixture =
                fixture(epochSevenRow) {
                    started.complete(Unit)
                    check(release.await(15, TimeUnit.SECONDS))
                    mdkSettledWithEpochEight
                }
            try {
                fixture.bootstrap()
                val chats = attachChats(fixture.appState, epochSevenRow).also { it.setChatListVisible(false) }
                val controller = controller(fixture.appState, epochSevenRow)
                val observerJob = launch { controller.markReadUpTo(MESSAGE_ID) }
                started.await()
                observerJob.cancel(CancellationException("back navigation"))
                observerJob.join()
                controller.onCleared()
                chats.setChatListVisible(true)
                val optimistic = chats.items.single().projection!!
                assertEquals(0uL, optimistic.unreadCount)
                release.countDown()
                awaitOptimisticReadsSettled(fixture.appState)
                chats.recompute()
                val settled = chats.items.single().projection!!
                assertEquals(laterEpochId, settled.lastMessage?.messageIdHex)
                assertEquals(1uL, settled.unreadCount)
                assertTrue(settled.hasUnread)
                assertEquals(laterEpochId, settled.firstUnreadMessageIdHex)
                assertEquals(1uL, settled.unreadMentionCount)
                assertTrue(settled.unreadMention)
                assertEquals(1uL, fixture.appState.unreadCountForAccount(ConversationTimelineTestIds.ACCOUNT_REF))
            } finally {
                release.countDown()
                closeFixture(fixture)
            }
        }

    /** Polls until every detached optimistic read intent on [state] has retired. */
    private suspend fun awaitOptimisticReadsSettled(state: WhiteNoiseAppState) {
        withTimeout(5_000L) {
            while (state.attachedChatList.optimisticReads.hasActiveIntents()) {
                delay(10L)
            }
        }
    }
}
