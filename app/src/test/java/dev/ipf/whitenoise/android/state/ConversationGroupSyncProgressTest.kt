package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Raw group updates reconcile a conversation's stall using its existing convergence read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationGroupSyncProgressTest {
    /** A local update keeps the warning at the same epoch and clears it after actual advancement. */
    @Test
    fun localUpdatesClearTheStallOnlyWhenTheirReadAdvances() =
        runBlocking {
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val accountId = ConversationTimelineTestIds.ACCOUNT_ID
            val group = conversationTimelineTestGroup()
            val groupId = group.groupIdHex
            val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
            val app = conversationTimelineTestAppState(subscriptions)
            val sync = app.runtimeMirrors.groupSync
            sync.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(accountId, account, groupId, 7uL, 3u))

            val updates = Channel<MarmotEventFfi>()
            val processed = Channel<Unit>()
            val stream =
                object : RuntimeEventStream {
                    override suspend fun next(): MarmotEventFfi {
                        processed.send(Unit)
                        return updates.receive()
                    }

                    override fun destroy() = Unit
                }
            var reads = 0
            var epoch = 7uL
            val controller =
                ConversationController(
                    app,
                    group,
                    groupConvergenceReader = { owner, requestedGroup ->
                        assertEquals(account, owner)
                        assertEquals(groupId, requestedGroup)
                        reads++
                        GroupConvergenceState(parked = false, epoch = epoch)
                    },
                    runtimeEventStreamOpener = { stream },
                )
            controller.groupCommitRefusal.deliveryReader = { _, _ -> null }
            val loop = launch { controller.groupRecovery.runGroupConvergenceEventLoop(account, awaitOpen = {}) }
            try {
                withTimeout(5_000) {
                    processed.receive() // Entry read.
                    val update = MarmotEventFfi.GroupStateUpdated(accountId, account, groupId)
                    updates.send(MarmotEventFfi.GroupStateUpdated(accountId, "other", groupId))
                    processed.receive()
                    updates.send(MarmotEventFfi.GroupStateUpdated(accountId, account, "dd".repeat(32)))
                    processed.receive()
                    assertEquals(1, reads)
                    updates.send(update)
                    processed.receive()
                    assertEquals(2, reads)
                    assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(account).activity(groupId, sync.now))

                    epoch = 8uL
                    updates.send(update)
                    processed.receive()
                    assertEquals(3, reads)
                    assertNull(sync.factsFor(account).activity(groupId, sync.now))
                }
            } finally {
                loop.cancelAndJoin()
                controller.onCleared()
            }
        }

    /** A queued escalation that arrives during an advancing read is confirmed on a bounded follow-up read. */
    @Test
    fun escalationDuringAdvancingReadRechecksTheStall() =
        runBlocking {
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val accountId = ConversationTimelineTestIds.ACCOUNT_ID
            val group = conversationTimelineTestGroup()
            val groupId = group.groupIdHex
            val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
            val app = conversationTimelineTestAppState(subscriptions)
            val sync = app.runtimeMirrors.groupSync
            val firstReadStarted = CompletableDeferred<Unit>()
            val finishFirstRead = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                ConversationController(
                    app,
                    group,
                    groupConvergenceReader = { _, _ ->
                        reads++
                        if (reads == 1) {
                            firstReadStarted.complete(Unit)
                            finishFirstRead.await()
                        } else {
                            assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(account).activity(groupId, sync.now))
                        }
                        GroupConvergenceState(parked = false, epoch = 8uL)
                    },
                )
            controller.groupCommitRefusal.deliveryReader = { _, _ -> null }
            try {
                withTimeout(5_000) {
                    val refresh = launch { controller.groupRecovery.requestGroupConvergenceRead() }
                    firstReadStarted.await()
                    sync.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(accountId, account, groupId, 7uL, 3u))
                    finishFirstRead.complete(Unit)
                    refresh.join()
                    assertEquals(2, reads)
                    assertNull(sync.factsFor(account).activity(groupId, sync.now))
                }
            } finally {
                controller.onCleared()
            }
        }

    /**
     * The chat can read its new copy before the queued join event retires that read. Recording the stall it has
     * already passed starts one more read, and a stall it has not passed keeps its warning without further reads.
     */
    @Test
    fun recordedStallsAreRecheckedAfterARejoin() =
        runBlocking {
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val accountId = ConversationTimelineTestIds.ACCOUNT_ID
            val group = conversationTimelineTestGroup()
            val groupId = group.groupIdHex
            val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
            val app = conversationTimelineTestAppState(subscriptions)
            val sync = app.runtimeMirrors.groupSync
            val reads = Channel<Unit>(Channel.UNLIMITED)
            val controller =
                ConversationController(
                    app,
                    group,
                    groupConvergenceReader = { _, _ ->
                        reads.send(Unit)
                        GroupConvergenceState(parked = false, epoch = 4uL)
                    },
                )
            controller.groupCommitRefusal.deliveryReader = { _, _ -> null }
            val recheck = launch { controller.groupRecovery.recheckRecordedStalls(account, awaitOpen = {}) }
            try {
                withTimeout(5_000) {
                    controller.groupRecovery.requestGroupConvergenceRead()
                    reads.receive()
                    sync.onRuntimeEvent(MarmotEventFfi.GroupJoined(accountId, account, groupId))
                    sync.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(accountId, account, groupId, 3uL, 3u))
                    assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(account).activity(groupId, sync.now))
                    reads.receive()
                    while (sync.factsFor(account).activity(groupId, sync.now) != null) yield()

                    sync.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(accountId, account, groupId, 4uL, 3u))
                    reads.receive()
                    repeat(20) { yield() }
                    assertNull(reads.tryReceive().getOrNull())
                    assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(account).activity(groupId, sync.now))
                }
            } finally {
                recheck.cancelAndJoin()
                controller.onCleared()
            }
        }

    /** A convergence answer that arrives after runtime replacement cannot clear the retained warning. */
    @Test
    fun lateReadFromAReplacedRuntimeKeepsTheStall() =
        runBlocking {
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val accountId = ConversationTimelineTestIds.ACCOUNT_ID
            val group = conversationTimelineTestGroup()
            val groupId = group.groupIdHex
            val subscriptions = ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions
            val app = conversationTimelineTestAppState(subscriptions)
            val sync = app.runtimeMirrors.groupSync
            sync.onRuntimeEvent(MarmotEventFfi.EpochStallEscalated(accountId, account, groupId, 7uL, 3u))
            var reads = 0
            val controller =
                ConversationController(
                    app,
                    group,
                    groupConvergenceReader = { _, _ ->
                        reads++
                        replaceConversationTestRuntimeOwner(app)
                        GroupConvergenceState(parked = false, epoch = 8uL)
                    },
                )
            controller.groupCommitRefusal.deliveryReader = { _, _ -> null }
            try {
                controller.groupRecovery.requestGroupConvergenceRead()
                assertEquals(1, reads)
                assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(account).activity(groupId, sync.now))
                controller.groupRecovery.requestGroupConvergenceRead()
                assertEquals(1, reads)
                assertEquals(GroupSyncIndicator.Stalled, sync.factsFor(account).activity(groupId, sync.now))
            } finally {
                controller.onCleared()
            }
        }
}
