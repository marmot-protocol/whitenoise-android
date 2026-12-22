package dev.ipf.whitenoise.android.ui.conversation.agent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When each of the chat's agents is read, and that one agent's reads never hold back another's (#6004). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentSelectorLoaderTest {
    /** The first request reads at once, so the button gains its status as soon as the chat opens. */
    @Test
    fun firstReadIsNotDebounced() =
        runTest {
            val triggers = Channel<Unit>(Channel.CONFLATED)
            val reads = Script(mapOf("a" to listOf("a1")))
            val job = launch { reads.loop(this@runTest, triggers, listOf("a")) }
            triggers.send(Unit)
            runCurrent()
            assertEquals(listOf(0L to "a"), reads.calls)
            assertEquals(mapOf("a" to "a1"), reads.latest)
            job.cancel()
        }

    /** A steady stream of updates reads at the throttle's pace instead of postponing the read until it stops. */
    @Test
    fun updateBurstsAreThrottledNotStarved() =
        runTest {
            val triggers = Channel<Unit>(Channel.CONFLATED)
            val reads = Script(mapOf("a" to List(10) { "a$it" }))
            val job = launch { reads.loop(this@runTest, triggers, listOf("a")) }
            triggers.send(Unit)
            repeat(14) {
                delay(70)
                triggers.send(Unit)
            }
            advanceUntilIdle()
            assertEquals(listOf(0L, 300L, 600L, 900L, 1_200L), reads.calls.map { it.first })
            job.cancel()
        }

    /** A failing agent alone is retried, with a doubling delay, while the others keep to the requests. */
    @Test
    fun failuresAreHandledPerAgent() =
        runTest {
            val triggers = Channel<Unit>(Channel.CONFLATED)
            val reads = Script(mapOf("a" to listOf("a1", "a2"), "b" to listOf(null, null, "b1", null, "b2")))
            val job = launch { reads.loop(this@runTest, triggers, listOf("a", "B")) }
            triggers.send(Unit)
            runCurrent()
            assertEquals(mapOf("a" to "a1"), reads.latest)
            advanceTimeBy(7_000 - testScheduler.currentTime)
            assertEquals(mapOf("a" to "a1", "b" to "b1"), reads.latest)
            triggers.send(Unit)
            runCurrent()
            assertEquals(mapOf("a" to "a2", "b" to "b1"), reads.latest)
            advanceUntilIdle()
            assertEquals(mapOf("a" to "a2", "b" to "b2"), reads.latest)
            // Each retry waits out the throttle, then the retry delay: 2 s after the first failure, 4 s after the next.
            val retry = AGENT_SELECTOR_READ_THROTTLE_MS + AGENT_SELECTOR_RETRY_MS
            val second = retry + AGENT_SELECTOR_READ_THROTTLE_MS + 2 * AGENT_SELECTOR_RETRY_MS
            val expected = listOf(0L to "a", 0L to "B", retry to "B", second to "B")
            assertEquals(expected + listOf(7_000L to "a", 7_000L to "B", 7_000L + retry to "B"), reads.calls)
            job.cancel()
        }

    /** While one agent's read is still running, the others are read and read again. */
    @Test
    fun aSlowAgentHoldsBackNoOther() =
        runTest {
            val triggers = Channel<Unit>(Channel.CONFLATED)
            val reads = Script(mapOf("slow" to listOf("s1"), "a" to listOf("a1", "a2")), slow = "slow" to 5_000L)
            val job = launch { reads.loop(this@runTest, triggers, listOf("slow", "a")) }
            triggers.send(Unit)
            runCurrent()
            assertEquals(mapOf("a" to "a1"), reads.latest)
            advanceTimeBy(1_000)
            triggers.send(Unit)
            runCurrent()
            assertEquals(mapOf("a" to "a2"), reads.latest)
            advanceTimeBy(5_000)
            assertEquals(mapOf("a" to "a2", "slow" to "s1"), reads.latest)
            job.cancel()
        }

    /** An agent that left the chat is no longer read, and its running read ends with the next request. */
    @Test
    fun anAgentThatLeftIsNoLongerRead() =
        runTest {
            val triggers = Channel<Unit>(Channel.CONFLATED)
            val reads = Script(mapOf("gone" to listOf("g1"), "a" to listOf("a1", "a2")), slow = "gone" to 5_000L)
            val agents = mutableListOf("a", "gone")
            val job = launch { reads.loop(this@runTest, triggers, agents) }
            triggers.send(Unit)
            advanceTimeBy(1_000)
            agents -= "gone"
            triggers.send(Unit)
            advanceUntilIdle()
            assertEquals(mapOf("a" to "a2"), reads.latest)
            assertEquals(listOf("a", "gone", "a"), reads.calls.map { it.second })
            job.cancel()
        }

    /** Scripted per-agent read results, null for a failure, with each read's virtual time and the last good results. */
    private class Script(
        results: Map<String, List<String?>>,
        private val slow: Pair<String, Long>? = null,
    ) {
        private val pending = results.mapValues { ArrayDeque(it.value) }
        val calls = mutableListOf<Pair<Long, String>>()
        val latest = mutableMapOf<String, String>()

        /** Runs the loop over [agents] with the scripted reads. */
        suspend fun loop(
            scope: TestScope,
            triggers: Channel<Unit>,
            agents: List<String>,
        ) = agentSelectorReadLoop(
            triggers = triggers,
            agents = { agents },
            read = { agent ->
                calls += scope.testScheduler.currentTime to agent
                slow?.takeIf { it.first == agent }?.let { delay(it.second) }
                val result = pending[agent.lowercase()]?.removeFirstOrNull()
                if (result != null) latest[agent.lowercase()] = result
                result != null
            },
        )
    }
}
