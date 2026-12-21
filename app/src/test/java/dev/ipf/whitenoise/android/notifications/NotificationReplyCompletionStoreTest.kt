package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.attachmentIdentityDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationReplyCompletionStoreTest {
    @Test
    fun completedMarkerRoundTrips() {
        val store = store()

        assertFalse(store.isCompleted("reply-a"))
        assertFalse(store.hasStarted("reply-a"))

        store.markStarted(
            "reply-a",
            scope = "group-a",
            recoveryBoundary = boundary(timelineAt = 10uL, messageIdHex = "message-before-reply-a"),
        )
        assertTrue(store.hasStarted("reply-a"))
        assertEquals(
            boundary(timelineAt = 10uL, messageIdHex = "message-before-reply-a"),
            store.startedRecoveryState("reply-a")?.boundary,
        )
        assertTrue(store.markCommittedMessage("reply-a", "c".repeat(64)))
        assertEquals("c".repeat(64), store.startedRecoveryState("reply-a")?.committedMessageIdHex)
        store.markCompleted("reply-a")

        assertTrue(store.isCompleted("reply-a"))
        assertFalse(store.hasStarted("reply-a"))
        assertNull(store.startedRecoveryState("reply-a"))
        assertFalse(store.isCompleted("reply-b"))
    }

    @Test
    fun attemptBoundariesAreStrictlyOrderedWithinScope() {
        val store = store()
        val proposed = NotificationReplyRecoveryBoundary(10uL, "f".repeat(64))

        assertEquals(proposed, store.markStarted("first", "group", proposed))
        assertEquals(
            NotificationReplyRecoveryBoundary(11uL, "f".repeat(64)),
            store.markStarted("second", "group", proposed),
        )
    }

    /** Token-keyed attempts round-trip started state, committed ids, completion cleanup, and unsent retirement. */
    @Test
    fun tokenAttemptLifecycleAndUnsentRetirementRoundTrip() {
        val store = store()
        assertFalse(store.markStartedWithToken("blank-token", "   "))
        assertFalse(store.markStartedWithToken("oversized-token", "t".repeat(129)))

        assertTrue(store.markStartedWithToken("reply-tok", "notif-reply-token-1"))
        assertTrue(store.hasStarted("reply-tok"))
        assertEquals(
            NotificationReplyRecoveryLookup.TokenAttempt("notif-reply-token-1", committedMessageIdHex = null),
            store.recoveryLookup("reply-tok"),
        )
        assertNull(store.committedMessageId("reply-tok"))

        assertFalse(store.retireUnsentTokenAttempt("reply-tok", "wrong-token"))
        assertTrue(store.retireUnsentTokenAttempt("reply-tok", "notif-reply-token-1"))
        assertEquals(NotificationReplyRecoveryLookup.NotStarted, store.recoveryLookup("reply-tok"))
        assertFalse(store.hasStarted("reply-tok"))

        assertTrue(store.markStartedWithToken("reply-tok", "notif-reply-token-1"))
        assertTrue(store.markCommittedMessage("reply-tok", "D".repeat(64)))
        assertEquals("d".repeat(64), store.committedMessageId("reply-tok"))
        assertEquals(
            NotificationReplyRecoveryLookup.TokenAttempt("notif-reply-token-1", committedMessageIdHex = "d".repeat(64)),
            store.recoveryLookup("reply-tok"),
        )
        assertFalse(
            "a committed token attempt must never be retired as unsent",
            store.retireUnsentTokenAttempt("reply-tok", "notif-reply-token-1"),
        )

        store.markCompleted("reply-tok")
        assertTrue(store.isCompleted("reply-tok"))
        assertFalse(store.hasStarted("reply-tok"))
        assertNull(store.committedMessageId("reply-tok"))
        assertEquals(NotificationReplyRecoveryLookup.NotStarted, store.recoveryLookup("reply-tok"))
    }

    /** An active token attempt does not pin legacy boundary fences after those legacy attempts finish. */
    @Test
    fun activeTokenAttemptDoesNotRetainLegacyRecoveryFences() {
        val prefs = InMemorySharedPreferences()
        val store = store(prefs)
        store.markStartedWithToken("active-token", "notif-reply-token-active")
        store.markStarted("legacy", "group", boundary(20uL, "before-legacy"))

        store.markCompleted("legacy")

        assertFalse(prefs.contains(NotificationReplyCompletionStore.recoverySequenceStorageKey("legacy")))
        assertTrue(store.hasStarted("active-token"))
    }

    @Test
    fun mixedCaseBoundaryAndCommitIdsPersistAsLowercase() {
        val store = store()

        val persisted = store.markStarted("reply", "group", NotificationReplyRecoveryBoundary(10uL, "A".repeat(64)))
        assertEquals("a".repeat(64), persisted?.messageIdHex)
        assertEquals("a".repeat(64), store.startedRecoveryState("reply")?.boundary?.messageIdHex)

        assertTrue(store.markCommittedMessage("reply", "B".repeat(64)))
        assertEquals("b".repeat(64), store.startedRecoveryState("reply")?.committedMessageIdHex)
    }

    @Test
    fun legacyTypeMismatchesAreTreatedAsAbsentWithoutCrashing() {
        // getLong mismatch: a String persisted where a timestamp is expected.
        val longMismatch = InMemorySharedPreferences()
        longMismatch
            .edit()
            .putString(NotificationReplyCompletionStore.startedStorageKey("legacy"), "not-a-long")
            .commit()
        val longStore = store(longMismatch)
        assertFalse(longStore.hasStarted("legacy"))

        // getString mismatch: a Long persisted where a message id is expected.
        val stringMismatch = InMemorySharedPreferences()
        val stringStore = store(stringMismatch)
        stringStore.markStarted("reply", "group", boundary(10uL, "before"))
        stringMismatch
            .edit()
            .putLong(NotificationReplyCompletionStore.recoveryMessageIdStorageKey("reply"), 1L)
            .commit()
        assertNull(stringStore.startedRecoveryState("reply"))
        assertEquals(NotificationReplyRecoveryLookup.Indeterminate, stringStore.recoveryLookup("reply"))
    }

    @Test
    fun distinctRequestsPersistIndependentRecoveryBoundaries() {
        val store = store()

        store.markStarted("request-a", "group", boundary(timelineAt = 10uL, messageIdHex = "message-before-a"))
        store.markStarted("request-b", "group", boundary(timelineAt = 20uL, messageIdHex = "message-before-b"))

        assertEquals(
            boundary(timelineAt = 10uL, messageIdHex = "message-before-a"),
            store.startedRecoveryState("request-a")?.boundary,
        )
        assertEquals(
            boundary(timelineAt = 20uL, messageIdHex = "message-before-b"),
            store.startedRecoveryState("request-b")?.boundary,
        )
        assertEquals(
            boundary(timelineAt = 20uL, messageIdHex = "message-before-b"),
            store.recoverySnapshot("request-a")?.nextAttemptBoundary,
        )

        store.markCompleted("request-a")

        assertNull(store.startedRecoveryState("request-a"))
        assertEquals(
            boundary(timelineAt = 20uL, messageIdHex = "message-before-b"),
            store.startedRecoveryState("request-b")?.boundary,
        )
    }

    @Test
    fun completedLaterRequestStillFencesEarlierRecovery() {
        val store = store()
        store.markStarted("request-b", "group", boundary(timelineAt = 10uL, messageIdHex = "before-b"))
        store.markStarted("request-c", "group", boundary(timelineAt = 20uL, messageIdHex = "before-c"))
        store.markCompleted("request-c")

        assertEquals(
            boundary(timelineAt = 20uL, messageIdHex = "before-c"),
            store.recoverySnapshot("request-b")?.nextAttemptBoundary,
        )
    }

    @Test
    fun legacyStartedMarkerDoesNotInventARecoveryBoundary() {
        val prefs = InMemorySharedPreferences()
        prefs
            .edit()
            .putLong(NotificationReplyCompletionStore.startedStorageKey("legacy"), 1_000L)
            .commit()
        val store = store(prefs)

        assertTrue(store.hasStarted("legacy"))
        assertNull(store.startedRecoveryState("legacy"))
        assertEquals(NotificationReplyRecoveryLookup.Indeterminate, store.recoveryLookup("legacy"))
        assertEquals(NotificationReplyRecoveryLookup.NotStarted, store.recoveryLookup("fresh"))
    }

    @Test
    fun malformedActiveAttemptRetainsTerminalRecoveryFences() {
        val prefs = InMemorySharedPreferences()
        prefs
            .edit()
            .putLong(NotificationReplyCompletionStore.startedStorageKey("legacy"), 1_000L)
            .commit()
        val store = store(prefs)
        store.markStarted("later", "group", boundary(20uL, "before-later"))

        store.markCompleted("later")

        assertTrue(prefs.contains(NotificationReplyCompletionStore.recoverySequenceStorageKey("later")))
    }

    @Test
    fun activeAndTerminalMarkersSurviveLaterCleanup() {
        var now = 10L
        val prefs = InMemorySharedPreferences()
        val store = store(prefs) { now }

        store.markStarted("pending", "group", boundary(timelineAt = 10uL, messageIdHex = "pending-boundary"))
        store.markCompleted("old")
        now += 8L * 24L * 60L * 60L * 1000L
        store.markCompleted("new")

        assertTrue(store.hasStarted("pending"))
        assertEquals(
            boundary(timelineAt = 10uL, messageIdHex = "pending-boundary"),
            store.recoverySnapshot("pending")?.recoveryState?.boundary,
        )
        assertTrue(store.isCompleted("old"))
        assertTrue(store.isCompleted("new"))
    }

    @Test
    fun completedFenceSurvivesWhileEarlierAttemptIsActive() {
        var now = 10L
        val store = store { now }
        store.markStarted("earlier", "group", boundary(10uL, "before-earlier"))
        store.markStarted("later", "group", boundary(20uL, "before-later"))
        store.markCompleted("later")

        now += 8L * 24L * 60L * 60L * 1000L
        store.markCompleted("unrelated")

        assertTrue(store.isCompleted("later"))
        assertEquals(boundary(20uL, "before-later"), store.recoverySnapshot("earlier")?.nextAttemptBoundary)
    }

    @Test
    fun abandonedLaterAttemptStillFencesEarlierRecovery() {
        val store = store()
        store.markStarted("earlier", "group", boundary(10uL, "before-earlier"))
        store.markStarted("later", "group", boundary(20uL, "before-later"))

        store.markAbandoned("later", NotificationReplyAbandonedOutcome.Failure)

        assertFalse(store.hasStarted("later"))
        assertNull(store.recoverySnapshot("later"))
        assertEquals(NotificationReplyAbandonedOutcome.Failure, store.abandonedOutcome("later"))
        assertEquals(boundary(20uL, "before-later"), store.recoverySnapshot("earlier")?.nextAttemptBoundary)
    }

    @Test
    fun abandonedAttemptDropsItsRecoveryState() {
        val store = store()
        store.markStarted("abandoned", "group", boundary(10uL, "before"))

        store.markAbandoned("abandoned", NotificationReplyAbandonedOutcome.Success)

        assertFalse(store.hasStarted("abandoned"))
        assertNull(store.recoverySnapshot("abandoned"))
        assertEquals(NotificationReplyAbandonedOutcome.Success, store.abandonedOutcome("abandoned"))
    }

    private fun boundary(
        timelineAt: ULong,
        messageIdHex: String,
    ): NotificationReplyRecoveryBoundary {
        val hex =
            messageIdHex
                .hashCode()
                .toUInt()
                .toString(16)
                .padStart(8, '0')
        return NotificationReplyRecoveryBoundary(timelineAt, hex.repeat(8))
    }

    @Test
    fun removeAccountsDropsOwnedRecordsAndOnWipeOnlyStaleOwnerlessFinishedOnes() {
        val prefs = InMemorySharedPreferences()
        var now = 1_000L
        val leaving = NotificationReplyCompletionStore(prefs, attachmentIdentityDigest(LEAVING), nowMillis = { now })
        val staying = NotificationReplyCompletionStore(prefs, attachmentIdentityDigest(STAYING), nowMillis = { now })
        val legacy = store(prefs) { now }
        leaving.markCompleted("leaving")
        legacy.markCompleted("legacy-stale")
        prefs.edit().putLong(NotificationReplyCompletionStore.startedStorageKey("legacy-started"), now).commit()
        now += NotificationActionRetryStore.STALE_ENTRY_MAX_AGE_MILLIS + 1
        staying.markCompleted("staying")
        legacy.markCompleted("legacy-fresh")

        legacy.removeAccounts(AccountResidueMatch.departing(LEAVING, accountId = null))

        assertFalse(legacy.isCompleted("leaving"))
        assertFalse(legacy.isCompleted("legacy-stale"))
        assertTrue(legacy.isCompleted("staying"))
        assertTrue(legacy.isCompleted("legacy-fresh"))
        assertTrue(legacy.hasStarted("legacy-started"))
    }

    private fun store(
        prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
        nowMillis: () -> Long = { 1_000L },
    ) = NotificationReplyCompletionStore(prefs, nowMillis = nowMillis)

    private companion object {
        const val LEAVING = "account-a"
        const val STAYING = "account-a2"
    }
}
