package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Account-wide Smart Folder summary hydration, scoping, error degradation, and staleness fences (#5968). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SmartFolderSummaryTest {
    /** Hydrates both sets off Main and normalizes whitespace and hex casing. */
    @Test fun hydratesPendingSendsAndUnreadMentionsWithNormalizedIds() =
        runTest {
            var generation = 1
            val summary =
                summary(
                    generation = { generation },
                    readPending = { listOf("  AA ", "bb", "") },
                    readMentions = { listOf("CC") },
                )
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("acct", generation))

            summary.refresh("acct", generation)
            advanceUntilIdle()

            val facts = summary.current("acct", generation)
            assertEquals(setOf("aa", "bb"), facts.pendingSendGroupIds)
            assertEquals(setOf("cc"), facts.unreadMentionGroupIds)
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("other", generation))
        }

    /** Switching accounts immediately clears previous sets and drops late in-flight reads. */
    @Test fun accountSwitchClearsStaleSetsImmediatelyAndDropsLateReads() =
        runTest {
            val firstGate = CompletableDeferred<Unit>()
            val summary =
                summary(
                    generation = { 1 },
                    readPending = { account ->
                        if (account == "first") {
                            firstGate.await()
                            listOf("aa")
                        } else {
                            listOf("bb")
                        }
                    },
                    readMentions = { account ->
                        if (account == "first") listOf("m1") else emptyList()
                    },
                )
            summary.refresh("first", 1)
            runCurrent()
            // Switch before the first read finishes; stale results must never leak into the new account.
            summary.refresh("second", 1)
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("first", 1))
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("second", 1))

            firstGate.complete(Unit)
            advanceUntilIdle()

            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("first", 1))
            assertEquals(setOf("bb"), summary.current("second", 1).pendingSendGroupIds)
            assertEquals(emptySet<String>(), summary.current("second", 1).unreadMentionGroupIds)
        }

    /** Runtime generation resets immediately invalidate reads and drop late results. */
    @Test fun runtimeGenerationResetClearsImmediatelyAndDropsLateReads() =
        runTest {
            var generation = 1
            val gate = CompletableDeferred<Unit>()
            val summary =
                summary(
                    generation = { generation },
                    readPending = {
                        if (generation == 1) gate.await()
                        listOf("g$generation")
                    },
                    readMentions = { emptyList() },
                )
            summary.refresh("acct", 1)
            runCurrent()

            // Runtime resets before the in-flight read returns.
            generation = 2
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("acct", 1))
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("acct", 2))

            gate.complete(Unit)
            advanceUntilIdle()

            // Late gen-1 result is rejected; gen-2 stays unknown until refreshed under gen-2.
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("acct", 2))

            summary.refresh("acct", 2)
            advanceUntilIdle()
            assertEquals(setOf("g2"), summary.current("acct", 2).pendingSendGroupIds)
        }

    /** Late refresh calls for an outdated generation (non-null or null) never wipe current facts. */
    @Test fun staleGenerationRefreshDoesNotClearCurrentHydratedFacts() =
        runTest {
            var generation = 2
            val summary =
                summary(
                    generation = { generation },
                    readPending = { listOf("aa") },
                    readMentions = { listOf("bb") },
                )
            summary.refresh("acct", 2)
            advanceUntilIdle()
            assertEquals(setOf("aa"), summary.current("acct", 2).pendingSendGroupIds)

            // A late caller carrying an obsolete generation (non-null or null sign-out) must not wipe gen-2 facts.
            summary.refresh("acct", 1)
            summary.refresh(null, 1)
            advanceUntilIdle()
            assertEquals(setOf("aa"), summary.current("acct", 2).pendingSendGroupIds)
            assertEquals(setOf("bb"), summary.current("acct", 2).unreadMentionGroupIds)
        }

    /** Sign-out clear cancels in-flight reads and resets all sets to unknown. */
    @Test fun clearForSignOutCancelsInFlightAndResetsToUnknown() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val summary =
                summary(
                    generation = { 1 },
                    readPending = {
                        gate.await()
                        listOf("aa")
                    },
                    readMentions = { listOf("bb") },
                )
            summary.refresh("acct", 1)
            runCurrent()
            summary.clear()
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("acct", 1))
        }

    /** Native read errors degrade only the failed query to null without keeping stale sets. */
    @Test fun readFailureDegradesOnlyFailedQueryToNullAndDoesNotKeepStaleSet() =
        runTest {
            var failPending = false
            val summary =
                summary(
                    generation = { 1 },
                    readPending = {
                        if (failPending) error("db locked") else listOf("aa")
                    },
                    readMentions = { listOf("bb") },
                )
            summary.refresh("acct", 1)
            advanceUntilIdle()
            assertEquals(setOf("aa"), summary.current("acct", 1).pendingSendGroupIds)
            assertEquals(setOf("bb"), summary.current("acct", 1).unreadMentionGroupIds)

            // Subsequent pending-sends failure must degrade pendingSendGroupIds to null (never emptySet or stale),
            // while keeping the independently succeeding unreadMentionGroupIds hydrated.
            failPending = true
            summary.refresh("acct", 1)
            advanceUntilIdle()
            assertNull(summary.current("acct", 1).pendingSendGroupIds)
            assertEquals(setOf("bb"), summary.current("acct", 1).unreadMentionGroupIds)
        }

    /** A read superseded mid-flight does not publish a stale empty set and debounces its retry. */
    @Test fun supersededInFlightReadDoesNotPublishStaleEmptySetBeforeFollowUpCompletes() =
        runTest {
            var calls = 0
            val firstGate = CompletableDeferred<Unit>()
            val secondGate = CompletableDeferred<Unit>()
            val summary =
                summary(
                    generation = { 1 },
                    readPending = {
                        calls += 1
                        if (calls == 1) {
                            firstGate.await()
                            emptyList()
                        } else {
                            secondGate.await()
                            listOf("aa")
                        }
                    },
                    readMentions = { emptyList() },
                    debounceMs = 100L,
                )
            summary.refresh("acct", 1)
            runCurrent()

            // A newer update arrives while the first read is still suspended.
            summary.refresh("acct", 1)
            firstGate.complete(Unit)
            runCurrent()

            // The superseded emptyList() must NOT be published while the follow-up read is pending,
            // and the retry must wait for the debounce window rather than spinning immediately.
            assertNull(summary.current("acct", 1).pendingSendGroupIds)
            assertEquals(1, calls)

            advanceTimeBy(50L)
            runCurrent()
            assertEquals(1, calls)

            secondGate.complete(Unit)
            advanceTimeBy(100L)
            advanceUntilIdle()
            assertEquals(2, calls)
            assertEquals(setOf("aa"), summary.current("acct", 1).pendingSendGroupIds)
        }

    /** Constructs a [SmartFolderSummary] wired to this [TestScope]'s scheduler. */
    private fun TestScope.summary(
        generation: () -> Int,
        readPending: (suspend (String) -> List<String>)?,
        readMentions: (suspend (String) -> List<String>)?,
        debounceMs: Long = 0L,
    ): SmartFolderSummary =
        SmartFolderSummary(
            scope = this,
            readPendingSends = readPending,
            readUnreadMentions = readMentions,
            currentRuntimeGeneration = generation,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            refreshDebounceMs = debounceMs,
        )
}
