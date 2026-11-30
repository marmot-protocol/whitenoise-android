package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchResultsQuery
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.controller
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.page
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTimelineReader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Invariant gate: a conversation opened from search results never spends its initial-read budget queued behind
 * message-search scans. MarmotKit text search holds the account's database connection for a whole uninterruptible
 * scan, so every native message-search reader runs under [MessageSearchNativeGate]: at most one scan at a time,
 * the gate held until a cancelled scan's native call actually returns, and a search cancelled while queued never
 * scanning at all. The conversation timeline open runs its bounded read under the gate, so it starts after the
 * running scan and no new scan starts until the read returns.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MessageSearchNativeGateCoverageTest {
    /** A cancelled scan keeps the gate until its blocking native call returns; the next scan starts only then. */
    @Test
    fun cancelledScanHoldsTheGateUntilItsNativeCallReturns() =
        runTest {
            val gate = MessageSearchNativeGate()
            val nativeReturned = CompletableDeferred<Unit>()
            val started = mutableListOf<String>()
            val first =
                launch {
                    gate.read {
                        started += "first"
                        // A blocking call inside withContext cannot be interrupted; its caller resumes only after it.
                        withContext(NonCancellable) { nativeReturned.await() }
                    }
                }
            runCurrent()
            first.cancel()
            launch { gate.read { started += "second" } }
            runCurrent()

            assertEquals(listOf("first"), started)

            nativeReturned.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("first", "second"), started)
        }

    /** Fast typing through the real controller runs one native scan at a time and skips abandoned queries. */
    @Test
    fun typingRunsOneScanAtATimeAndNeverScansAbandonedQueries() =
        runTest {
            val gate = MessageSearchNativeGate()
            val releases = mutableMapOf<String, CompletableDeferred<Unit>>()
            val scanned = mutableListOf<String>()
            var running = 0
            var mostConcurrent = 0
            val reader =
                GlobalSearchTimelineReader { pageQuery ->
                    gate.read {
                        val needle = requireNotNull(pageQuery.search)
                        scanned += needle
                        running += 1
                        mostConcurrent = maxOf(mostConcurrent, running)
                        try {
                            withContext(NonCancellable) { releases.getOrPut(needle) { CompletableDeferred() }.await() }
                        } finally {
                            running -= 1
                        }
                        page(record("g1", "m-$needle", at = 1uL, text = needle))
                    }
                }
            val controller = controller(reader)

            controller.search(GlobalSearchResultsQuery(needle = "a"))
            advanceUntilIdle()
            controller.search(GlobalSearchResultsQuery(needle = "ab"))
            advanceUntilIdle()
            controller.search(GlobalSearchResultsQuery(needle = "abc"))
            advanceUntilIdle()

            assertEquals(listOf("a"), scanned)

            releases.getValue("a").complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("a", "abc"), scanned)
            releases.getValue("abc").complete(Unit)
            advanceUntilIdle()

            assertEquals(1, mostConcurrent)
            assertEquals(listOf("g1:m-abc"), controller.state.results.map { it.key })
        }

    /** The timeline open does not start its bounded native read while a search scan holds the connection. */
    @Test
    fun timelineOpenStartsItsBoundedReadOnlyAfterTheRunningScan() =
        runBlocking {
            val gate = MessageSearchNativeGate()
            val scanRunning = CompletableDeferred<Unit>()
            val nativeReturned = CompletableDeferred<Unit>()
            val search =
                launch(Dispatchers.Default) {
                    gate.read {
                        scanRunning.complete(Unit)
                        withContext(NonCancellable) { nativeReturned.await() }
                    }
                }
            scanRunning.await()
            val session = ConversationTimelineSession(onTimelineRetired = {}, messageSearchGate = gate)
            val openRead = CompletableDeferred<Unit>()
            val open =
                launch(Dispatchers.Default) {
                    runCatching {
                        session.openTimeline {
                            openRead.complete(Unit)
                            error("probe read")
                        }
                    }
                }
            // Leaving the results cancels the search job; its native scan still occupies the connection.
            search.cancel()

            assertNull(withTimeoutOrNull(OPEN_WAIT_PROBE_MILLIS) { openRead.await() })

            nativeReturned.complete(Unit)
            withTimeout(OPEN_START_DEADLINE_MILLIS) { openRead.await() }
            open.join()
            session.dispose {}
        }

    /** A search page that arrives while the open's bounded read is running does not scan until that read returns. */
    @Test
    fun searchArrivingDuringTheOpenWaitsForItsBoundedRead() =
        runBlocking {
            val gate = MessageSearchNativeGate()
            val session = ConversationTimelineSession(onTimelineRetired = {}, messageSearchGate = gate)
            val openReading = CompletableDeferred<Unit>()
            val openReturns = CompletableDeferred<Unit>()
            val open =
                launch(Dispatchers.Default) {
                    runCatching {
                        session.openTimeline {
                            openReading.complete(Unit)
                            openReturns.await()
                            error("probe read")
                        }
                    }
                }
            openReading.await()
            val scanned = CompletableDeferred<Unit>()
            val search = launch(Dispatchers.Default) { gate.read { scanned.complete(Unit) } }

            assertNull(withTimeoutOrNull(OPEN_WAIT_PROBE_MILLIS) { scanned.await() })

            openReturns.complete(Unit)
            withTimeout(OPEN_START_DEADLINE_MILLIS) { scanned.await() }
            search.join()
            open.join()
            session.dispose {}
        }

    /** Every production message-search reader runs under the gate. */
    @Test
    fun everyMessageSearchReaderRunsUnderTheGate() {
        val global = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/GlobalSearchResultsSession.kt")
        val globalReader = global.substringAfter("reader = { pageQuery ->", missingDelimiterValue = "")
        assertGatedSearchRead("global search", globalReader.substringBefore("scope = scope"))

        val history =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationHistorySearch.kt")
        val historyReader = history.substringAfter("readPage: HistoryPageReader = {", missingDelimiterValue = "")
        assertGatedSearchRead("conversation history search", historyReader.substringBefore("): List<"))
    }

    /** The production open path runs its bounded read under the shared gate. */
    @Test
    fun conversationTimelineOpenRunsUnderTheSharedGate() {
        val session = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationTimelineSession.kt")
        assertTrue(
            "ConversationTimelineSession must default to the process-wide search gate",
            session.contains("messageSearchGate: MessageSearchNativeGate = messageSearchNativeGate"),
        )
        val open = session.functionBody("openTimeline")
        assertTrue(
            "openTimeline must run its bounded read inside the gate",
            open.gateBlock("messageSearchGate.read {").contains("initialSubscriptionRead.await("),
        )
        assertEquals(
            "openTimeline must read only once",
            1,
            Regex("""initialSubscriptionRead\.await\(""").findAll(open).count(),
        )

        val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ConversationController.kt")
        assertTrue(controller.contains("ConversationTimelineSession(onTimelineRetired ="))
        assertFalse(
            "production controllers must keep the shared gate",
            controller.contains("messageSearchGate ="),
        )
    }

    private fun assertGatedSearchRead(
        name: String,
        reader: String,
    ) {
        assertTrue(
            "$name reader must call timelineMessages inside messageSearchNativeGate.read",
            reader.gateBlock("messageSearchNativeGate.read {").contains("timelineMessages("),
        )
    }

    /** The braces-matched body of the first [call], so a read placed after an empty gate block does not count. */
    private fun String.gateBlock(call: String): String {
        val start = indexOf(call)
        assertTrue("missing $call", start >= 0)
        return kotlinBlockFrom(start + call.length - 1, call)
    }

    private companion object {
        const val OPEN_WAIT_PROBE_MILLIS = 200L
        const val OPEN_START_DEADLINE_MILLIS = 5_000L
    }
}
