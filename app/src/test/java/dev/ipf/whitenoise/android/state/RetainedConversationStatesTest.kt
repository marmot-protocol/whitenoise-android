package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.ui.conversation.PollDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RetainedConversationStatesTest {
    private var activeKey: String? = null
    private val protectedKeys = mutableSetOf<String>()
    private val states =
        RetainedConversationStates(
            maxRetained = 2,
            isProtected = { it in protectedKeys },
            activeConversationKey = { activeKey },
            closeStagedUploadSource = {},
        )

    @Test
    fun accessorsCreateEachCollectionOnceAndReturnTheSameLiveInstance() {
        assertEquals(0L, states.optimisticCancellationGeneration(ACCOUNT, "a").value)

        assertStable { optimisticMessages(ACCOUNT, "a") }
        assertStable { durableAcceptanceCallbacks(ACCOUNT, "a") }
        assertStable { projectedMessageIds(ACCOUNT, "a") }
        assertStable { timelineOrderOverrides(ACCOUNT, "a") }
        assertStable { timelineTimestampOverrides(ACCOUNT, "a") }
        assertStable { optimisticSendPositionPreserves(ACCOUNT, "a") }
        assertStable { retentionAtSend(ACCOUNT, "a") }
        assertStable { acceptedPendingTextOptimisticIds(ACCOUNT, "a") }
        assertStable { optimisticSendPhases(ACCOUNT, "a") }
        assertStable { discardedDuringRetry(ACCOUNT, "a") }
        assertStable { optimisticCancellationGeneration(ACCOUNT, "a") }
        assertStable { retainedMediaUploads(ACCOUNT, "a") }
        assertStable { activeUploadKeys(ACCOUNT, "a") }
        assertStable { pendingProjectionsAwaitingBridge(ACCOUNT, "a") }

        assertNotSame(states.optimisticMessages(ACCOUNT, "a"), states.optimisticMessages("other", "a"))
        assertNotSame(states.optimisticMessages(ACCOUNT, "a"), states.optimisticMessages(ACCOUNT, "b"))
    }

    @Test
    fun evictionClearsOnlyAcceptanceCallbacksAndRetainedUploadsHeldByAController() {
        val held = fill("a")
        states.recordNativeComposerCleanup(ACCOUNT, "a")
        assertTrue(states.nativeComposerCleanupRevision(ACCOUNT, "a") > 0L)

        states.projectedMessageIds(ACCOUNT, "b")
        states.projectedMessageIds(ACCOUNT, "c")

        assertTrue(held.acceptanceCallbacks.isEmpty())
        assertEquals(0, held.uploads.size())
        assertTrue("eviction releases the retained upload source", held.sourceReleased)
        assertEquals(1, held.messages.size)
        assertEquals(setOf("projected"), held.projected)
        assertEquals(mapOf("order" to 1uL), held.orderOverrides)
        assertEquals(mapOf("timestamp" to 2uL), held.timestampOverrides)
        assertTrue("preserve" in held.positionPreserves)
        assertEquals(mapOf("retention" to 3uL), held.retentionAtSend)
        assertEquals(mapOf("event" to "optimistic"), held.acceptedTextIds)
        assertEquals(mapOf("send" to OptimisticSendPhase.ACCEPTED_PENDING), held.phases)
        assertEquals(setOf("discarded"), held.discarded)
        assertEquals(4L, held.cancellationGeneration.value)
        assertEquals(setOf("upload"), held.activeUploadKeys)
        assertEquals(setOf("projection"), held.projectionsAwaitingBridge.keys)

        assertEquals(0L, states.nativeComposerCleanupRevision(ACCOUNT, "a"))
        assertNull(states.acceptedPendingTextOptimisticId(ACCOUNT, "a", "event"))
        assertNotSame(held.messages, states.optimisticMessages(ACCOUNT, "a"))
    }

    /** A delayed collection release wakes a retained chat without restoring an evicted one. */
    @Test
    fun lateCollectionReleaseDoesNotEvictAnotherChatsRetainedUploads() {
        states.projectedMessageIds(ACCOUNT, "closed")
        val other = fill("other")
        states.projectedMessageIds(ACCOUNT, "mounted")
        states.recordRetainedNativeComposerCleanup(ACCOUNT, "closed")
        states.recordRetainedNativeComposerCleanup(ACCOUNT, "mounted")

        assertEquals(0L, states.nativeComposerCleanupRevision(ACCOUNT, "closed"))
        assertTrue(states.nativeComposerCleanupRevision(ACCOUNT, "mounted") > 0L)
        assertFalse(other.sourceReleased)
        assertSame(other.uploads, states.retainedMediaUploads(ACCOUNT, "other"))
    }

    /** Opening other chats keeps a conversation whose vote is still sending, and releases it afterwards. */
    @Test
    fun runningPollVoteKeepsItsConversationUntilItSettles() =
        runTest {
            val votes = states.pollVotes(ACCOUNT, "a")
            val queue = PollVoteQueue().also { it.offer(listOf("first"), emptyList()) }
            val outcome = CompletableDeferred<SendAcceptDispositionFfi?>()
            val drain =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    votes.drain("poll", queue) { Result.success(outcome.await()) }
                }
            listOf("b", "c", "d").forEach { states.projectedMessageIds(ACCOUNT, it) }
            assertSame(votes, states.pollVotes(ACCOUNT, "a"))
            assertEquals(
                setOf(RetainedConversationStates.key(ACCOUNT, "a")),
                states.conversationsWhere { _, hasRetainedMutation -> hasRetainedMutation },
            )

            outcome.complete(SendAcceptDispositionFfi.PUBLISHED)
            drain.join()
            listOf("e", "f", "g").forEach { states.projectedMessageIds(ACCOUNT, it) }
            assertNotSame(votes, states.pollVotes(ACCOUNT, "a"))
        }

    /** A poll the user can still reopen keeps its conversation, also across an account switch. */
    @Test
    fun unsentPollKeepsItsConversationUntilItIsForgotten() {
        val votes = states.pollVotes(ACCOUNT, "a")
        val unsent = UnsentPoll("token", PollDraft("Lunch?"))
        votes.unsentPolls += unsent
        listOf("b", "c", "d").forEach { states.projectedMessageIds(ACCOUNT, it) }
        states.clearAllExcept(states.conversationsWhere { _, hasRetainedMutation -> hasRetainedMutation })
        assertSame(votes, states.pollVotes(ACCOUNT, "a"))
        assertEquals(listOf(unsent), votes.unsentPolls)

        votes.unsentPolls.clear()
        listOf("e", "f", "g").forEach { states.projectedMessageIds(ACCOUNT, it) }
        assertNotSame(votes, states.pollVotes(ACCOUNT, "a"))
    }

    /** An account wipe empties all the account's conversations hold, except which waiting sends were deleted. */
    @Test
    fun accountWipeEmptiesEveryHeldCollectionAndDropsAllRecords() {
        val first = fill("a")
        val second = fill("b")
        states.recordNativeComposerCleanup(ACCOUNT, "a")
        val revisionBeforeWipe = states.nativeComposerCleanupRevision(ACCOUNT, "a")

        states.clearAllExcept(emptySet())

        listOf(first, second).forEach { held ->
            assertTrue(held.messages.isEmpty())
            assertTrue(held.acceptanceCallbacks.isEmpty())
            assertTrue(held.projected.isEmpty())
            assertTrue(held.orderOverrides.isEmpty())
            assertTrue(held.timestampOverrides.isEmpty())
            assertTrue(held.positionPreserves.snapshot().isEmpty())
            assertTrue(held.retentionAtSend.isEmpty())
            assertTrue(held.acceptedTextIds.isEmpty())
            assertTrue(held.phases.isEmpty())
            assertEquals(setOf("discarded"), held.discarded)
            assertEquals(0, held.uploads.size())
            assertTrue(held.sourceReleased)
            assertTrue(held.activeUploadKeys.isEmpty())
            assertTrue(held.projectionsAwaitingBridge.isEmpty())
        }
        assertEquals(0L, states.nativeComposerCleanupRevision(ACCOUNT, "a"))
        assertNull(states.acceptedPendingTextOptimisticId(ACCOUNT, "a", "event"))
        assertNotSame(first.cancellationGeneration, states.optimisticCancellationGeneration(ACCOUNT, "a"))
        assertNotSame(first.messages, states.optimisticMessages(ACCOUNT, "a"))

        states.recordNativeComposerCleanup(ACCOUNT, "a")
        assertTrue(
            "a cleanup stamp is never reused after the wipe",
            states.nativeComposerCleanupRevision(ACCOUNT, "a") > revisionBeforeWipe,
        )
    }

    /** A reset wipes other conversations and leaves the kept one as it was. */
    @Test
    fun clearAllExceptWipesOtherRecordsWhileKeepingTargetLiveCollectionsAndRetention() {
        val targetHeld = HeldState(states, "target-group", accountRef = OTHER_ACCOUNT).also { it.populate() }
        val otherHeld = fill("a")
        states.recordNativeComposerCleanup(OTHER_ACCOUNT, "target-group")
        states.recordNativeComposerCleanup(ACCOUNT, "a")
        val targetRevision = states.nativeComposerCleanupRevision(OTHER_ACCOUNT, "target-group")

        val kept = setOf(RetainedConversationStates.key(OTHER_ACCOUNT, "target-group"))
        states.clearAllExcept(kept)

        assertTrue(otherHeld.messages.isEmpty())
        assertTrue(otherHeld.acceptanceCallbacks.isEmpty())
        assertTrue(otherHeld.projected.isEmpty())
        assertTrue(otherHeld.orderOverrides.isEmpty())
        assertTrue(otherHeld.timestampOverrides.isEmpty())
        assertTrue(otherHeld.positionPreserves.snapshot().isEmpty())
        assertTrue(otherHeld.retentionAtSend.isEmpty())
        assertTrue(otherHeld.acceptedTextIds.isEmpty())
        assertTrue(otherHeld.phases.isEmpty())
        assertEquals(setOf("discarded"), otherHeld.discarded)
        assertEquals(0, otherHeld.uploads.size())
        assertTrue(otherHeld.sourceReleased)
        assertTrue(otherHeld.activeUploadKeys.isEmpty())
        assertTrue(otherHeld.projectionsAwaitingBridge.isEmpty())
        assertEquals(0L, states.nativeComposerCleanupRevision(ACCOUNT, "a"))

        assertEquals(1, targetHeld.messages.size)
        assertFalse(targetHeld.sourceReleased)
        assertEquals(targetRevision, states.nativeComposerCleanupRevision(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.messages, states.optimisticMessages(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.acceptanceCallbacks, states.durableAcceptanceCallbacks(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.projected, states.projectedMessageIds(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.orderOverrides, states.timelineOrderOverrides(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.timestampOverrides, states.timelineTimestampOverrides(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.positionPreserves, states.optimisticSendPositionPreserves(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.retentionAtSend, states.retentionAtSend(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.acceptedTextIds, states.acceptedPendingTextOptimisticIds(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.phases, states.optimisticSendPhases(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.discarded, states.discardedDuringRetry(OTHER_ACCOUNT, "target-group"))
        assertEquals(setOf("discarded"), targetHeld.discarded)
        assertSame(
            targetHeld.cancellationGeneration,
            states.optimisticCancellationGeneration(OTHER_ACCOUNT, "target-group"),
        )
        assertSame(targetHeld.uploads, states.retainedMediaUploads(OTHER_ACCOUNT, "target-group"))
        assertSame(targetHeld.activeUploadKeys, states.activeUploadKeys(OTHER_ACCOUNT, "target-group"))
        assertSame(
            targetHeld.projectionsAwaitingBridge,
            states.pendingProjectionsAwaitingBridge(OTHER_ACCOUNT, "target-group"),
        )

        // Make the departing chat most recently used before wiping it, so a stale key would evict the target.
        assertNotSame(otherHeld.messages, states.optimisticMessages(ACCOUNT, "a"))
        states.clearAllExcept(kept)
        states.projectedMessageIds(OTHER_ACCOUNT, "second-group")
        assertSame(targetHeld.messages, states.optimisticMessages(OTHER_ACCOUNT, "target-group"))

        // A full wipe also removes null-account entries.
        val nullAccountMap = states.optimisticMessages(null, "null-group")
        states.clearAllExcept(emptySet())
        assertNotSame(nullAccountMap, states.optimisticMessages(null, "null-group"))
        assertNotSame(targetHeld.messages, states.optimisticMessages(OTHER_ACCOUNT, "target-group"))
    }

    @Test
    fun activeAndUploadingConversationsSurvivePruningUntilProtectionEnds() {
        activeKey = RetainedConversationStates.key(ACCOUNT, "active")
        protectedKeys += RetainedConversationStates.key(ACCOUNT, "first-upload")
        protectedKeys += RetainedConversationStates.key(ACCOUNT, "second-upload")
        val active = states.projectedMessageIds(ACCOUNT, "active")
        val firstUpload = states.projectedMessageIds(ACCOUNT, "first-upload")
        val secondUpload = states.projectedMessageIds(ACCOUNT, "second-upload")

        repeat(4) { states.projectedMessageIds(ACCOUNT, "other-$it") }

        assertSame(active, states.projectedMessageIds(ACCOUNT, "active"))
        assertSame(firstUpload, states.projectedMessageIds(ACCOUNT, "first-upload"))
        assertSame(secondUpload, states.projectedMessageIds(ACCOUNT, "second-upload"))

        protectedKeys.clear()
        states.prune()

        assertSame(active, states.projectedMessageIds(ACCOUNT, "active"))
        assertSame(secondUpload, states.projectedMessageIds(ACCOUNT, "second-upload"))
        assertNotSame(
            "settled overflow is evicted oldest first",
            firstUpload,
            states.projectedMessageIds(ACCOUNT, "first-upload"),
        )
    }

    @Test
    fun promotedConversationOutlivesOlderStateAndBridgeLookupsDoNotRetain() {
        val promoted = states.projectedMessageIds(ACCOUNT, "a")
        val older = states.projectedMessageIds(ACCOUNT, "b")
        states.acceptedPendingTextOptimisticIds(ACCOUNT, "b")["event"] = "optimistic"

        states.promote(ACCOUNT, "a")
        assertNull(
            "a lookup neither retains nor creates state",
            states.acceptedPendingTextOptimisticId(ACCOUNT, "missing", "x"),
        )
        assertEquals("optimistic", states.acceptedPendingTextOptimisticId(ACCOUNT, "b", "event"))
        states.projectedMessageIds(ACCOUNT, "c")

        assertSame(promoted, states.projectedMessageIds(ACCOUNT, "a"))
        assertNotSame(older, states.projectedMessageIds(ACCOUNT, "b"))
        assertFalse(states.acceptedPendingTextOptimisticIds(ACCOUNT, "b").containsKey("event"))
    }

    /** A reset keeps the conversations selected by their media sends and wipes the rest. */
    @Test
    fun aResetKeepsTheConversationsItSelectsByTheirMediaSends() {
        val sending = fill("a")
        val idle = states.optimisticMessages(ACCOUNT, "b").apply { putAll(sending.messages) }

        val kept = states.conversationsWhere { _, hasMediaSend -> hasMediaSend }
        states.clearAllExcept(kept)

        assertEquals(setOf(RetainedConversationStates.key(ACCOUNT, "a")), kept)
        assertEquals(1, sending.uploads.size())
        assertFalse(sending.messages.isEmpty())
        assertFalse(sending.sourceReleased)
        assertTrue(idle.isEmpty())
        assertSame(sending.messages, states.optimisticMessages(ACCOUNT, "a"))
    }

    /** A deferred cleanup survives switching or wiping another account even after its live send state is gone. */
    @Test
    fun deferredReplyCleanupsFollowTheOwningAccountWithoutLiveSendState() {
        val staged = MediaReplyDraft(ConversationMediaSendFixtures.mediaReplyRevisionStub(), null, listOf("doc"))
        states.enqueueAcceptedReplyCleanup(ACCOUNT, "a", staged)
        states.enqueueAcceptedReplyCleanup("other", "b", staged)

        states.clearAllExcept(states.conversationsWhere { _, hasMediaSend -> hasMediaSend })

        assertEquals(listOf(staged), states.snapshotAcceptedReplyCleanups(ACCOUNT, "a"))
        assertEquals(listOf(staged), states.snapshotAcceptedReplyCleanups("other", "b"))

        val survivors = states.conversationsWhere { key, _ -> !RetainedConversationStates.isForAccount(key, "other") }
        states.clearAllExcept(survivors)

        assertEquals(listOf(staged), states.snapshotAcceptedReplyCleanups(ACCOUNT, "a"))
        assertTrue(states.snapshotAcceptedReplyCleanups("other", "b").isEmpty())
    }

    /** A conversation key matches its own account and not an account whose ref is a prefix of it. */
    @Test
    fun aConversationKeyBelongsOnlyToItsOwnAccount() {
        val key = RetainedConversationStates.key("alice", "group")
        assertTrue(RetainedConversationStates.isForAccount(key, "alice"))
        assertFalse(RetainedConversationStates.isForAccount(key, "ali"))
        assertFalse(RetainedConversationStates.isForAccount(key, "bob"))
    }

    @Test
    fun keyKeepsTheAccountGroupFormatTheUploadRegistryMatches() {
        assertEquals("account\u0000group", RetainedConversationStates.key("account", "group"))
        assertEquals("\u0000group", RetainedConversationStates.key(null, "group"))
    }

    private fun assertStable(access: RetainedConversationStates.() -> Any) {
        assertSame(states.access(), states.access())
    }

    private fun fill(groupIdHex: String): HeldState {
        val held = HeldState(states, groupIdHex)
        held.populate()
        assertEquals("optimistic", states.acceptedPendingTextOptimisticId(ACCOUNT, groupIdHex, "event"))
        return held
    }

    /** The live collections a controller would hold for one conversation. */
    private class HeldState(
        states: RetainedConversationStates,
        groupIdHex: String,
        accountRef: String = ACCOUNT,
    ) {
        val messages = states.optimisticMessages(accountRef, groupIdHex)
        val acceptanceCallbacks = states.durableAcceptanceCallbacks(accountRef, groupIdHex)
        val projected = states.projectedMessageIds(accountRef, groupIdHex)
        val orderOverrides = states.timelineOrderOverrides(accountRef, groupIdHex)
        val timestampOverrides = states.timelineTimestampOverrides(accountRef, groupIdHex)
        val positionPreserves = states.optimisticSendPositionPreserves(accountRef, groupIdHex)
        val retentionAtSend = states.retentionAtSend(accountRef, groupIdHex)
        val acceptedTextIds = states.acceptedPendingTextOptimisticIds(accountRef, groupIdHex)
        val phases = states.optimisticSendPhases(accountRef, groupIdHex)
        val discarded = states.discardedDuringRetry(accountRef, groupIdHex)
        val cancellationGeneration = states.optimisticCancellationGeneration(accountRef, groupIdHex)
        val uploads = states.retainedMediaUploads(accountRef, groupIdHex)
        val activeUploadKeys = states.activeUploadKeys(accountRef, groupIdHex)
        val projectionsAwaitingBridge = states.pendingProjectionsAwaitingBridge(accountRef, groupIdHex)
        var sourceReleased = false
            private set
        private val message = localTimelineMessage(timelineAppMessage("message-$groupIdHex"))

        fun populate() {
            messages[message.id] = message
            acceptanceCallbacks["send"] = {}
            projected += "projected"
            orderOverrides["order"] = 1uL
            timestampOverrides["timestamp"] = 2uL
            positionPreserves.add("preserve")
            retentionAtSend["retention"] = 3uL
            acceptedTextIds["event"] = "optimistic"
            phases["send"] = OptimisticSendPhase.ACCEPTED_PENDING
            discarded += "discarded"
            cancellationGeneration.value = 4L
            val upload = RetainedMediaUpload(emptyList(), null)
            upload.retainSource { sourceReleased = true }
            uploads.put("upload", upload)
            activeUploadKeys += "upload"
            projectionsAwaitingBridge["projection"] = requireNotNull(projectedTimelineMessage(message.record).projected)
        }
    }

    private companion object {
        const val ACCOUNT = "account"
        const val OTHER_ACCOUNT = "other-account"
    }
}
