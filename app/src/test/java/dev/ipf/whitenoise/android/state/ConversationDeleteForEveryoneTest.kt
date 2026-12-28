package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.media.sharedPlaintextMutex
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.PREVIOUS_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteAttempt
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteOperationKind
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteRetryState
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageActionItem
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.executeBatchDelete
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume

/**
 * Delete for everyone re-checks the capability before it hides the message or reaches MDK, and hides the message
 * only while MDK's delete can still succeed: a failed or cancelled delete shows the message again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationDeleteForEveryoneTest {
    private val deletes = CopyOnWriteArrayList<List<Any?>>()
    private var firstDeleteReply: CompletableDeferred<Continuation<Unit>>? = null
    private var heldFirstDelete: Continuation<Unit>? = null
    private var nativeDelete: (ConversationController) -> Unit = {}
    private lateinit var conversation: ConversationController
    private lateinit var state: WhiteNoiseAppState

    /** A member who is not an admin cannot delete someone else's message: nothing is hidden and MDK is never asked. */
    @Test
    fun unauthorizedDeleteChangesNothingAndNeverReachesMdk() =
        runTest {
            val controller = open()
            controller.applyGroupStateForTest(controller.group.copy(admins = emptyList()))
            val result = controller.deleteMessageResult(received(), presentFailure = false)
            assertTrue("${result.exceptionOrNull()}", result.exceptionOrNull() is SecurityException)
            assertEquals(emptySet<String>(), controller.deletedMessageIds)
            assertEquals(emptyList<List<Any?>>(), deletes)
        }

    /** An admin's delete hides the message while MDK deletes it and keeps it hidden once MDK succeeds. */
    @Test
    fun authorizedDeleteHidesTheMessageWhileMdkDeletesIt() =
        runTest {
            val controller = open()
            var hiddenDuringDelete = false
            nativeDelete = { hiddenDuringDelete = MESSAGE in it.deletedMessageIds }
            val result = controller.deleteMessageResult(received(), presentFailure = false)
            assertTrue(result.isSuccess)
            assertTrue("the message was not hidden while MDK deleted it", hiddenDuringDelete)
            assertEquals(setOf(MESSAGE), controller.deletedMessageIds)
            assertEquals(listOf(listOf(TARGET_REF, GROUP_ID, MESSAGE)), deletes)
        }

    /** A delete MDK rejects shows the message again and returns MDK's failure without a toast of its own. */
    @Test
    fun failedDeleteShowsTheMessageAgain() =
        runTest {
            val controller = open()
            val rejection = IllegalStateException("relay refused")
            nativeDelete = { throw rejection }
            val result = controller.deleteMessageResult(received(), presentFailure = false)
            assertEquals(rejection.message, result.exceptionOrNull()?.message)
            assertEquals(emptySet<String>(), controller.deletedMessageIds)
            assertNull(state.toast)
        }

    /** A delete cancelled inside MDK shows the message again before the cancellation reaches the caller. */
    @Test
    fun cancelledDeleteShowsTheMessageAgainAndStaysCancelled() =
        runTest {
            val controller = open()
            nativeDelete = { throw CancellationException("screen left") }
            val failure = runCatching { controller.deleteMessageResult(received(), presentFailure = false) }
            assertTrue("${failure.exceptionOrNull()}", failure.exceptionOrNull() is CancellationException)
            assertEquals(emptySet<String>(), controller.deletedMessageIds)
        }

    /** A caller cancelled as MDK reports success never sees the result, but the deleted message is still cleaned up. */
    @Test
    fun callerCancelledAfterMdkDeletedStillOwesCleanup() =
        runTest {
            DeletedMessageCleanups.clearForTesting()
            val controller = open()
            lateinit var caller: Job
            nativeDelete = { caller.cancel() }
            // Cleanup needs this lock before it can end.
            sharedPlaintextMutex.withLock {
                caller = launch { controller.deleteMessageResult(received(), presentFailure = false) }
                caller.join()
                assertEquals(1, deletes.size)
                assertTrue("share backs are not refused after the deletion", DeletedMessageCleanups.isPending)
            }
            val deadline = System.nanoTime() + CLEANUP_TIMEOUT_NANOS
            while (DeletedMessageCleanups.isPending && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertFalse("cleanup never ended", DeletedMessageCleanups.isPending)
        }

    /** The batch hides every admitted item before the group lock is free, even after remount. */
    @Test
    fun preparedBatchHidesAllAtOnceAndSettlesOnlyTheFailedItem() =
        runTest {
            val original = open()
            val replaced = controller(state)
            val attempts = listOf(batchAttempt(MESSAGE), batchAttempt(OTHER_MESSAGE), batchAttempt(THIRD_MESSAGE))
            val presentation = original.batchDeletePresentation
            val lockHeld = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val blocker =
                launch {
                    state.withGroupCommitLock(TARGET_REF, GROUP_ID) {
                        lockHeld.complete(Unit)
                        release.await()
                    }
                }
            lockHeld.await()
            try {
                assertTrue(presentation.submissionGuard.tryStart())
                assertFalse(replaced.batchDeletePresentation.submissionGuard.tryStart())
                original.prepareBatchDelete(attempts)
                val result =
                    async {
                        executeBatchDelete(
                            attempts,
                            original::commitPreparedBatchDelete,
                            original::commitPreparedBatchLocalHide,
                            onOutcome = { outcome ->
                                presentation.pendingIds.value -= outcome.attempt.selection.action.messageId
                            },
                        )
                    }
                assertEquals(setOf(MESSAGE, OTHER_MESSAGE, THIRD_MESSAGE), original.deletedMessageIds)
                assertEquals(original.deletedMessageIds, replaced.deletedMessageIds)
                assertSame(presentation, replaced.batchDeletePresentation)
                assertTrue(deletes.isEmpty())

                original.onCleared()
                state.attachConversationController(replaced)
                nativeDelete = {
                    if (deletes.last()[2] == OTHER_MESSAGE) error("relay refused")
                }
                release.complete(Unit)
                val retry = BatchDeleteRetryState.from(result.await())
                assertEquals(listOf(OTHER_MESSAGE), retry.failedAttempts.map { it.selection.action.messageId })
                assertEquals(setOf(MESSAGE, THIRD_MESSAGE), replaced.deletedMessageIds)
                assertEquals(listOf(MESSAGE, OTHER_MESSAGE, THIRD_MESSAGE), deletes.map { it[2] })
                assertTrue(deletes.all { it.take(2) == listOf(TARGET_REF, GROUP_ID) })
            } finally {
                release.complete(Unit)
                blocker.join()
                state.detachConversationController(replaced)
            }
        }

    /** A stale selection never hides or sends a delete that the current viewer cannot perform. */
    @Test
    fun preparedBatchRejectsAnUnauthorizedRecordBeforeHiding() =
        runTest {
            val controller = open()
            controller.applyGroupStateForTest(controller.group.copy(admins = emptyList()))
            val attempt = batchAttempt(MESSAGE)
            controller.prepareBatchDelete(listOf(attempt))
            assertTrue(controller.deletedMessageIds.isEmpty())
            val result = controller.commitPreparedBatchDelete(attempt.selection.record)
            assertTrue(result.exceptionOrNull() is SecurityException)
            assertTrue(deletes.isEmpty())
        }

    /** A cold remount waits for its real roster and continues even if the user switches accounts. */
    @Test
    fun coldRemountWaitsAndContinuesAcrossAccountSwitch() = runTest { assertColdRemountBatch(isAdmin = true) }

    /** Revoked admin authority refuses the next delete even when the detached origin was an admin. */
    @Test
    fun admittedBatchUsesTheRemountsAuthoritativeDenial() = runTest { assertColdRemountBatch(isAdmin = false) }

    /** Holds one native reply while the replacement's real roster read is also suspended. */
    private suspend fun TestScope.assertColdRemountBatch(isAdmin: Boolean) {
        withBatchDispatchers { io ->
            val original = open(io, activeAccountRef = TARGET_REF)
            val reply = holdFirstBatchDelete()
            val roster = CompletableDeferred<GroupRosterFfi>()
            val successor =
                ConversationController(
                    state,
                    original.group,
                    accountRefOverride = TARGET_REF,
                    groupRosterReader = { _, _ -> roster.await() },
                )
            val presentation = original.batchDeletePresentation
            original.onCleared()
            state.attachConversationController(successor)
            val refresh = launch { successor.retryMembers() }
            try {
                assertSame(presentation, successor.batchDeletePresentation)
                assertFalse(successor.membersVerified)
                // Apply the media-session portion of a normal switch without hanging unrelated native fixtures.
                WhiteNoiseAppState::class.java
                    .getDeclaredMethod("setActiveAccountRef", String::class.java)
                    .apply { isAccessible = true }
                    .invoke(state, PREVIOUS_REF)
                state.endMediaSessionSends(endedAccount = null)

                reply.resume(Unit)
                runCurrent()
                assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                assertEquals(setOf(OTHER_MESSAGE), presentation.pendingIds.value)
                assertTrue(presentation.inFlight.value)
                withTimeout(1_000) { state.withGroupCommitLock(TARGET_REF, GROUP_ID) {} }

                roster.complete(authoritativeRoster(isAdmin))
                refresh.join()
                Snapshot.sendApplyNotifications()
                runCurrent()
                assertTrue(successor.membersVerified)
                assertFalse(presentation.inFlight.value)
                assertEquals(emptySet<String>(), presentation.pendingIds.value)
                if (isAdmin) {
                    assertEquals(listOf(MESSAGE, OTHER_MESSAGE), deletes.map { it[2] })
                    assertEquals(setOf(MESSAGE, OTHER_MESSAGE), successor.deletedMessageIds)
                    assertNull(presentation.retryState.value)
                } else {
                    assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                    assertEquals(setOf(MESSAGE), successor.deletedMessageIds)
                    assertEquals(
                        listOf(OTHER_MESSAGE),
                        presentation.retryState.value
                            ?.failedAttempts
                            ?.map { it.selection.action.messageId },
                    )
                }
            } finally {
                refresh.cancel()
                state.detachConversationController(successor)
                successor.onCleared()
            }
        }
    }

    /** A terminal first open wakes a pending batch even when its roster never leaves LOADING. */
    @Test
    fun terminalRemountOpenRestoresThePendingDeleteForRetry() =
        runTest {
            withBatchDispatchers { io ->
                val original = open(io)
                val reply = holdFirstBatchDelete()
                val heldTimelineOpen = CompletableDeferred<ConversationTimelineSubscriptionHandle>()
                state.liveSubscriptionOverrides.conversation =
                    ConversationLiveSubscriptions(
                        openTimeline = { _, _, _ -> heldTimelineOpen.await() },
                        openGroupState = { _, _ -> awaitCancellation() },
                    )
                val successor =
                    ConversationController(
                        state,
                        original.group,
                        accountRefOverride = TARGET_REF,
                        groupRosterReader = { _, _ -> awaitCancellation() },
                    )
                val presentation = original.batchDeletePresentation
                original.onCleared()
                state.attachConversationController(successor)
                successor.start()
                try {
                    reply.resume(Unit)
                    runCurrent()
                    assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                    assertEquals(setOf(OTHER_MESSAGE), presentation.pendingIds.value)
                    assertTrue(presentation.inFlight.value)
                    assertFalse(successor.terminalLoadFailure)
                    withTimeout(1_000) { state.withGroupCommitLock(TARGET_REF, GROUP_ID) {} }

                    advanceTimeBy(INITIAL_TIMELINE_READ_BUDGET_MILLIS)
                    runCurrent()
                    assertTrue(successor.terminalLoadFailure)
                    assertFalse(successor.membersVerified)
                    assertEquals(GroupRosterLoadState.LOADING, successor.memberRosterState)
                    Snapshot.sendApplyNotifications()
                    runCurrent()

                    assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                    assertFalse(presentation.inFlight.value)
                    assertEquals(emptySet<String>(), presentation.pendingIds.value)
                    assertEquals(setOf(MESSAGE), successor.deletedMessageIds)
                    assertEquals(
                        listOf(OTHER_MESSAGE),
                        presentation.retryState.value
                            ?.failedAttempts
                            ?.map { it.selection.action.messageId },
                    )
                } finally {
                    heldTimelineOpen.cancel()
                    state.detachConversationController(successor)
                    successor.onCleared()
                }
            }
        }

    @Test
    fun duplicateBatchSubmissionIsRejectedWhileTheFirstReplyIsHeld() =
        runTest {
            withBatchDispatchers { io ->
                val original = open(io)
                val firstReply = holdFirstBatchDelete()
                var duplicateAccepted = false
                original.submitBatchDelete(listOf(batchAttempt(THIRD_MESSAGE)), priorRetryState = null) {
                    duplicateAccepted = true
                }
                runCurrent()
                assertFalse(duplicateAccepted)
                assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                val presentation = original.batchDeletePresentation
                assertEquals(setOf(MESSAGE, OTHER_MESSAGE), presentation.pendingIds.value)

                firstReply.resume(Unit)
                runCurrent()
                assertEquals(listOf(MESSAGE, OTHER_MESSAGE), deletes.map { it[2] })
                assertFalse(presentation.inFlight.value)
                assertNull(presentation.retryState.value)
            }
        }

    @Test
    fun unrelatedAccountWipeKeepsOnlyUntouchedBatchItemsForRetry() =
        runTest {
            withBatchDispatchers { io ->
                val original = open(io)
                val firstReply = holdFirstBatchDelete()
                val deletedMedia = mediaCacheKey(TARGET_REF, GROUP_ID, MESSAGE, 0)
                val retainedMedia = mediaCacheKey(TARGET_REF, GROUP_ID, OTHER_MESSAGE, 0)
                val thumbnail = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                assertTrue(state.cacheMediaThumbnail(deletedMedia, thumbnail))
                assertTrue(state.cacheMediaThumbnail(retainedMedia, thumbnail))
                state.accountSession.teardownSuppression.suppressing(PREVIOUS_REF) {
                    state.endMediaSessionSends(endedAccount = PREVIOUS_REF)
                    state.advanceLocalDeleteTestRuntime()
                    firstReply.resume(Unit)
                    runCurrent()
                }

                val presentation = original.batchDeletePresentation
                assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                assertFalse(presentation.inFlight.value)
                assertTrue(presentation.pendingIds.value.isEmpty())
                assertFalse(deletedMedia in state.mediaMemoryCacheKeysSnapshot())
                assertTrue(retainedMedia in state.mediaMemoryCacheKeysSnapshot())
                val retry = checkNotNull(presentation.retryState.value)
                assertEquals(1, retry.succeeded)
                assertEquals(listOf(OTHER_MESSAGE), retry.failures.map { it.attempt.selection.action.messageId })
                val reopened = controller(state)
                try {
                    assertSame(retry, reopened.batchDeletePresentation.retryState.value)
                } finally {
                    reopened.onCleared()
                }
                assertNull(state.transientNotice)
            }
        }

    /** A successor's pending roster has not dispatched the next delete, so it remains retryable after a fence. */
    @Test
    fun unrelatedAccountWipeWhileWaitingForRosterRetainsTheUndispatchedDelete() =
        runTest {
            withBatchDispatchers { io ->
                val original = open(io)
                val reply = holdFirstBatchDelete()
                val successor =
                    ConversationController(
                        state,
                        original.group,
                        accountRefOverride = TARGET_REF,
                        groupRosterReader = { _, _ -> awaitCancellation() },
                    )
                original.onCleared()
                state.attachConversationController(successor)
                val refresh = launch { successor.retryMembers() }
                try {
                    reply.resume(Unit)
                    runCurrent()
                    val presentation = original.batchDeletePresentation
                    assertEquals(setOf(OTHER_MESSAGE), presentation.pendingIds.value)
                    assertFalse(successor.membersVerified)

                    state.accountSession.teardownSuppression.suppressing(PREVIOUS_REF) {
                        state.advanceLocalDeleteTestRuntime()
                        Snapshot.sendApplyNotifications()
                        runCurrent()
                    }
                    assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                    assertTrue(presentation.pendingIds.value.isEmpty())
                    val retry = checkNotNull(presentation.retryState.value)
                    assertEquals(listOf(OTHER_MESSAGE), retry.failedAttempts.map { it.selection.action.messageId })
                } finally {
                    refresh.cancel()
                    state.detachConversationController(successor)
                    successor.onCleared()
                }
            }
        }

    /** A retired account cannot submit the next item or publish its result after the original route closes. */
    @Test
    fun pinnedAccountWipeDiscardsLateReplyAfterBack() =
        runTest {
            withBatchDispatchers { io ->
                val original = open(io)
                val lateReply = holdFirstBatchDelete()
                original.onCleared()
                val oldPresentation = original.batchDeletePresentation
                state.accountSession.teardownSuppression.suppressing(TARGET_REF) {
                    state.endAccountMediaSends(TARGET_REF)
                }
                assertFalse(oldPresentation.inFlight.value)
                assertEquals(emptySet<String>(), oldPresentation.pendingIds.value)
                val reopened = controller(state)
                state.attachConversationController(reopened)
                try {
                    // Simulate the same signed-in label being available again before the old native callback lands.
                    DeletedMessageCleanups.clearForTesting()
                    // Cleanup needs this lock before it can end.
                    sharedPlaintextMutex.withLock {
                        lateReply.resume(Unit)
                        runCurrent()
                        assertTrue("the deleted message owes its cleanup", DeletedMessageCleanups.isPending)
                    }
                    assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                    assertFalse(oldPresentation.inFlight.value)
                    assertNull(oldPresentation.retryState.value)
                    assertTrue(reopened.deletedMessageIds.isEmpty())
                    assertNull(reopened.batchDeletePresentation.retryState.value)
                    assertNull(state.transientNotice)
                } finally {
                    state.detachConversationController(reopened)
                    reopened.onCleared()
                }
            }
        }

    /** The next call queued at the Marmot IO boundary cannot be forwarded into a replacement runtime. */
    @Test
    fun queuedBatchDeleteNeverEntersAReplacementRuntime() =
        runTest {
            withBatchDispatchers { io ->
                val original = open(io)
                val firstReply = holdFirstBatchDelete()
                original.onCleared()
                io.hold = true
                firstReply.resume(Unit)
                runCurrent()
                assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                assertEquals(setOf(OTHER_MESSAGE), original.batchDeletePresentation.pendingIds.value)
                assertTrue(io.hasPendingDispatch)
                var successorDeletes = 0
                val replacement =
                    native { name, _ ->
                        if (name == "deleteMessage") successorDeletes++
                    }
                WhiteNoiseAppState::class.java
                    .getDeclaredField("marmotRuntime")
                    .apply { isAccessible = true }
                    .set(state, AppMarmotRuntime("replacement", replacement))

                io.release()
                runCurrent()
                assertEquals(0, successorDeletes)
                assertEquals(listOf(MESSAGE), deletes.map { it[2] })
                assertFalse(original.batchDeletePresentation.inFlight.value)
                assertNull(original.batchDeletePresentation.retryState.value)
                assertNull(state.transientNotice)
            }
        }

    /** Runs the process mutation scope and native IO independently on one virtual scheduler. */
    private suspend fun TestScope.withBatchDispatchers(block: suspend (BatchIoDispatcher) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val io = BatchIoDispatcher(dispatcher)
        Dispatchers.setMain(dispatcher)
        try {
            block(io)
        } finally {
            if (::state.isInitialized) state.mutationsScope.cancel()
            heldFirstDelete?.resumeWith(Result.failure(CancellationException("Test finished")))
            io.release()
            try {
                // The media sweep can resume from real IO after the virtual scheduler drains.
                if (::state.isInitialized) state.cancelAndJoinScopes()
                runCurrent()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    /** Submits through the confirmation path and captures the callback for the first native deletion. */
    private suspend fun holdFirstBatchDelete(): Continuation<Unit> {
        val reply = CompletableDeferred<Continuation<Unit>>()
        firstDeleteReply = reply
        val attempts = listOf(batchAttempt(MESSAGE), batchAttempt(OTHER_MESSAGE))
        conversation.submitBatchDelete(attempts, priorRetryState = null) {}
        val callback = reply.await()
        firstDeleteReply = null
        return callback
    }

    /** Queues the bridge's dispatcher entry when the test needs to retire its owner before native can read it. */
    private class BatchIoDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        private val queued = ArrayDeque<Pair<CoroutineContext, Runnable>>()
        var hold = false
        val hasPendingDispatch: Boolean get() = queued.isNotEmpty()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (hold) queued.addLast(context to block) else delegate.dispatch(context, block)
        }

        fun release() {
            hold = false
            while (queued.isNotEmpty()) {
                val (context, block) = queued.removeFirst()
                delegate.dispatch(context, block)
            }
        }
    }

    /** A fresh authoritative roster can keep or revoke the fixture account's admin role. */
    private fun authoritativeRoster(isAdmin: Boolean) =
        GroupRosterFfi(
            GROUP_ID,
            listOf(GroupMemberDetailsFfi(TARGET_ID, TARGET_REF, true, isAdmin, true, "npub-$TARGET_ID", null)),
            2uL,
            1uL,
            SelfMembershipFfi.MEMBER,
            1u,
            GroupLifecycleStateFfi.STABLE,
        )

    /** Deliberately offers the everyone scope on a captured bubble, independent of live permissions. */
    private fun batchAttempt(messageId: String): BatchDeleteAttempt {
        val record = received(messageId)
        return BatchDeleteAttempt(
            selection =
                BatchMessageSelection(
                    action =
                        BatchMessageActionItem(
                            messageId = messageId,
                            senderId = record.sender,
                            senderDisplayName = "Member",
                            copyableText = null,
                            forwardableText = null,
                            canDeleteForEveryone = true,
                        ),
                    record = record,
                    status = MessageStatus.Received,
                    timelineOrder = 1uL,
                ),
            operation = BatchDeleteOperationKind.DeleteForEveryone,
        )
    }

    /** Opens the fixture group as its admin, on a runtime that answers only MDK's message delete. */
    @Suppress("UNCHECKED_CAST") // The proxy holds the suspend delete's compiler-generated continuation.
    private suspend fun open(
        marmotIoDispatcher: CoroutineDispatcher = MarmotDispatchers.marmotIo,
        activeAccountRef: String = PREVIOUS_REF,
    ): ConversationController {
        val engine =
            native { name, args ->
                if (name != "deleteMessage") throw UnsupportedOperationException("Unused native test call: $name")
                deletes += args.toList().filterNot { it is kotlin.coroutines.Continuation<*> }
                val heldReply = firstDeleteReply
                if (heldReply != null && args[2] == MESSAGE) {
                    val callback = args.last() as Continuation<Unit>
                    val reply =
                        object : Continuation<Unit> by callback {
                            override fun resumeWith(result: Result<Unit>) {
                                heldFirstDelete = null
                                callback.resumeWith(result)
                            }
                        }
                    heldFirstDelete = reply
                    heldReply.complete(reply)
                    COROUTINE_SUSPENDED
                } else {
                    nativeDelete(conversation)
                }
            }
        state = appState(engine, activeAccountRef, marmotIoDispatcher)
        conversation = controller(state)
        return conversation
    }

    private companion object {
        val MESSAGE = "d5".repeat(32)
        val OTHER_MESSAGE = "d6".repeat(32)
        val THIRD_MESSAGE = "d7".repeat(32)
        const val CLEANUP_TIMEOUT_NANOS = 10_000_000_000L

        /** A delivered chat message from another member. */
        fun received(messageId: String = MESSAGE) =
            StateRecords.messageRecord(
                messageIdHex = messageId,
                groupIdHex = GROUP_ID,
                sender = "f6".repeat(32),
                plaintext = "Original",
                sourceEpoch = 1uL,
            )
    }
}
