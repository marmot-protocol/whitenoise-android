package dev.ipf.whitenoise.android.ui.conversation.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Native reads behind the agent controls retry after a failure and keep the last good result meanwhile. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentReadRetryTest {
    /** Failed reads wait 2 s, then twice as long each time up to 30 s, and the first success returns. */
    @Test
    fun failedReadsBackOffUntilOneSucceeds() =
        runTest {
            val attempts = mutableListOf<Long>()
            var failuresSeen = 0
            val result =
                readUntilSuccess(onFailure = { failuresSeen++ }) {
                    attempts += currentTime
                    "read".takeIf { attempts.size == 7 }
                }

            assertEquals("read", result)
            assertEquals(6, failuresSeen)
            assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L, 30_000L, 60_000L, 90_000L), attempts)
        }

    /** Cancelling the caller, as a newer request does, ends the retries. */
    @Test
    fun cancellingStopsRetries() =
        runTest {
            var attempts = 0
            val job =
                launch {
                    readUntilSuccess<String> {
                        attempts++
                        null
                    }
                }
            advanceTimeBy(2_001L)
            job.cancel()
            advanceTimeBy(60_000L)
            assertEquals(2, attempts)
            assertTrue(job.isCancelled)
        }

    /** A failed refresh publishes nothing, so the last result stays until a retry succeeds. */
    @Test
    fun failedRefreshKeepsTheLastResult() =
        runTest {
            val changes = Channel<Unit>(Channel.CONFLATED)
            val published = mutableListOf<String>()
            var answer: String? = "first"
            val job = launch { agentSessionReads(changes, refresh = false, { answer }) { published += it } }
            runCurrent()
            assertEquals(listOf("first"), published)

            answer = null
            changes.trySend(Unit)
            advanceTimeBy(AGENT_SESSION_REFRESH_MS + AGENT_SELECTOR_RETRY_MS * 2)
            assertEquals(listOf("first"), published)

            answer = "second"
            advanceTimeBy(AGENT_SELECTOR_RETRY_MAX_MS)
            assertEquals(listOf("first", "second"), published)
            job.cancel()
        }

    /** A request during a retry wait reads after the refresh delay instead of waiting out the backoff. */
    @Test
    fun requestDuringRetryWaitReadsSooner() =
        runTest {
            val changes = Channel<Unit>(Channel.CONFLATED)
            val published = mutableListOf<Long>()
            var failing = true
            val job =
                launch {
                    agentSessionReads(changes, refresh = false, { currentTime.takeUnless { failing } }) {
                        published += it
                    }
                }
            advanceTimeBy(1_000L)
            failing = false
            changes.trySend(Unit)
            advanceTimeBy(AGENT_SESSION_REFRESH_MS + 1)
            assertEquals(listOf(1_000L + AGENT_SESSION_REFRESH_MS), published)
            job.cancel()
        }

    /** A refresh waits the session refresh delay before its first read. */
    @Test
    fun refreshWaitsBeforeReading() =
        runTest {
            val changes = Channel<Unit>(Channel.CONFLATED)
            val published = mutableListOf<Long>()
            val job = launch { agentSessionReads(changes, refresh = true, { currentTime }) { published += it } }
            advanceTimeBy(AGENT_SESSION_REFRESH_MS + 1)
            assertEquals(listOf(AGENT_SESSION_REFRESH_MS), published)
            job.cancel()
        }
}
