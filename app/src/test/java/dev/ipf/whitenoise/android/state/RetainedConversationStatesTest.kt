package dev.ipf.whitenoise.android.state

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
        assertEquals(4L, held.cancellationGeneration.value)
        assertEquals(setOf("upload"), held.activeUploadKeys)
        assertEquals(setOf("projection"), held.projectionsAwaitingBridge.keys)

        assertEquals(0L, states.nativeComposerCleanupRevision(ACCOUNT, "a"))
        assertNull(states.acceptedPendingTextOptimisticId(ACCOUNT, "a", "event"))
        assertNotSame(held.messages, states.optimisticMessages(ACCOUNT, "a"))
    }

    @Test
    fun accountWipeEmptiesEveryHeldCollectionAndDropsAllRecords() {
        val first = fill("a")
        val second = fill("b")
        states.recordNativeComposerCleanup(ACCOUNT, "a")
        val revisionBeforeWipe = states.nativeComposerCleanupRevision(ACCOUNT, "a")

        states.clearAll()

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

    @Test
    fun clearExceptAccountWipesOtherAccountsWhileKeepingTargetLiveCollectionsAndRetention() {
        val targetHeld = HeldState(states, "target-group", accountRef = OTHER_ACCOUNT).also { it.populate() }
        val otherHeld = fill("a")
        states.recordNativeComposerCleanup(OTHER_ACCOUNT, "target-group")
        states.recordNativeComposerCleanup(ACCOUNT, "a")
        val targetRevision = states.nativeComposerCleanupRevision(OTHER_ACCOUNT, "target-group")

        states.clearExceptAccount(OTHER_ACCOUNT)

        assertTrue(otherHeld.messages.isEmpty())
        assertTrue(otherHeld.acceptanceCallbacks.isEmpty())
        assertTrue(otherHeld.projected.isEmpty())
        assertTrue(otherHeld.orderOverrides.isEmpty())
        assertTrue(otherHeld.timestampOverrides.isEmpty())
        assertTrue(otherHeld.positionPreserves.snapshot().isEmpty())
        assertTrue(otherHeld.retentionAtSend.isEmpty())
        assertTrue(otherHeld.acceptedTextIds.isEmpty())
        assertTrue(otherHeld.phases.isEmpty())
        assertEquals(0, otherHeld.uploads.size())
        assertTrue(otherHeld.sourceReleased)
        assertTrue(otherHeld.activeUploadKeys.isEmpty())
        assertTrue(otherHeld.projectionsAwaitingBridge.isEmpty())
        assertEquals(0L, states.nativeComposerCleanupRevision(ACCOUNT, "a"))
        assertNotSame(otherHeld.messages, states.optimisticMessages(ACCOUNT, "a"))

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

        // Adding another target-account chat must not let a wiped old-account key evict the preserved chat.
        states.clearExceptAccount(OTHER_ACCOUNT)
        states.projectedMessageIds(OTHER_ACCOUNT, "second-group")
        assertSame(targetHeld.messages, states.optimisticMessages(OTHER_ACCOUNT, "target-group"))

        // Empty accountRef must fall back to full wipe and never retain null-account entries.
        val nullAccountMap = states.optimisticMessages(null, "null-group")
        states.clearExceptAccount("")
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
