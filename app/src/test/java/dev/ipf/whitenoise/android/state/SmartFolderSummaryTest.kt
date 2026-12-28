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

/** Account-wide Smart Folder pending-send hydration, scoping, error degradation, and staleness fences (#5968). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SmartFolderSummaryTest {
    /** Hydrates pending sends off Main and normalizes whitespace and hex casing. */
    @Test fun hydratesPendingSendsWithNormalizedIds() =
        runTest {
            val generation = 1
            val summary = summary(generation = { generation }) { listOf("  AA ", "bb", "") }
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("acct", generation))

            summary.refresh("acct", generation)
            advanceUntilIdle()

            assertEquals(setOf("aa", "bb"), summary.current("acct", generation).pendingSendGroupIds)
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("other", generation))
        }

    /** Switching accounts immediately clears previous sets and drops late in-flight reads. */
    @Test fun accountSwitchClearsStaleSetsImmediatelyAndDropsLateReads() =
        runTest {
            val firstGate = CompletableDeferred<Unit>()
            val summary =
                summary(generation = { 1 }) { account ->
                    if (account == "first") {
                        firstGate.await()
                        listOf("aa")
                    } else {
                        listOf("bb")
                    }
                }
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
        }

    /** Runtime generation resets immediately invalidate reads and drop late results. */
    @Test fun runtimeGenerationResetClearsImmediatelyAndDropsLateReads() =
        runTest {
            var generation = 1
            val gate = CompletableDeferred<Unit>()
            val summary =
                summary(generation = { generation }) {
                    if (generation == 1) gate.await()
                    listOf("g$generation")
                }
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
            val summary = summary(generation = { 2 }) { listOf("aa") }
            summary.refresh("acct", 2)
            advanceUntilIdle()
            assertEquals(setOf("aa"), summary.current("acct", 2).pendingSendGroupIds)

            // A late caller carrying an obsolete generation (non-null or null sign-out) must not wipe gen-2 facts.
            summary.refresh("acct", 1)
            summary.refresh(null, 1)
            advanceUntilIdle()
            assertEquals(setOf("aa"), summary.current("acct", 2).pendingSendGroupIds)
        }

    /** Sign-out clear cancels in-flight reads and resets all sets to unknown. */
    @Test fun clearForSignOutCancelsInFlightAndResetsToUnknown() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val summary =
                summary(generation = { 1 }) {
                    gate.await()
                    listOf("aa")
                }
            summary.refresh("acct", 1)
            runCurrent()
            summary.clear()
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(SmartFolderAccountFacts.UNKNOWN, summary.current("acct", 1))
        }

    /** Native read errors degrade to null without keeping stale sets so NONE never falsely matches. */
    @Test fun readFailureDegradesToNullAndDoesNotKeepStaleSet() =
        runTest {
            var failPending = false
            val summary =
                summary(generation = { 1 }) {
                    if (failPending) error("db locked") else listOf("aa")
                }
            summary.refresh("acct", 1)
            advanceUntilIdle()
            assertEquals(setOf("aa"), summary.current("acct", 1).pendingSendGroupIds)

            failPending = true
            summary.refresh("acct", 1)
            advanceUntilIdle()
            assertNull(summary.current("acct", 1).pendingSendGroupIds)
        }

    /** A refresh arriving during every read still publishes each completed round instead of starving. */
    @Test fun sustainedRefreshesDuringReadsStillPublishEachCompletedRound() =
        runTest {
            var calls = 0
            val gates = List(3) { CompletableDeferred<Unit>() }
            val summary =
                summary(generation = { 1 }, debounceMs = 100L) {
                    val round = calls++
                    gates[round].await()
                    listOf("g$round")
                }
            summary.refresh("acct", 1)
            runCurrent()

            // Refresh arrives during read 0: round 0 still publishes g0, then schedules debounced follow-up.
            summary.refresh("acct", 1)
            gates[0].complete(Unit)
            runCurrent()
            assertEquals(setOf("g0"), summary.current("acct", 1).pendingSendGroupIds)
            assertEquals(1, calls)

            // Debounce holds before starting read 1.
            advanceTimeBy(50L)
            runCurrent()
            assertEquals(1, calls)

            // Refresh arrives during read 1 too: round 1 still publishes g1 rather than starving.
            advanceTimeBy(60L)
            runCurrent()
            assertEquals(2, calls)
            summary.refresh("acct", 1)
            gates[1].complete(Unit)
            runCurrent()
            assertEquals(setOf("g1"), summary.current("acct", 1).pendingSendGroupIds)

            // Final follow-up completes cleanly with g2.
            gates[2].complete(Unit)
            advanceTimeBy(150L)
            advanceUntilIdle()
            assertEquals(3, calls)
            assertEquals(setOf("g2"), summary.current("acct", 1).pendingSendGroupIds)
        }

    /** Constructs a [SmartFolderSummary] wired to this [TestScope]'s scheduler. */
    private fun TestScope.summary(
        generation: () -> Int,
        debounceMs: Long = 0L,
        readPending: (suspend (String) -> List<String>)?,
    ): SmartFolderSummary =
        SmartFolderSummary(
            scope = this,
            readPendingSends = readPending,
            currentRuntimeGeneration = generation,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            refreshDebounceMs = debounceMs,
        )
}
