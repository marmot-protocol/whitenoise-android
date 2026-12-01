package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When the composer's agent button reads its agents' sessions, and which results it keeps. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentSelectorLoaderTest {
    @get:Rule
    val composeRule = createComposeRule()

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
            assertEquals(mapOf("a" to "a1"), reads.published.last())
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

    /**
     * One agent's failed read keeps the other agents' results and its own last good one, and only that agent is read
     * again, after a delay that doubles while it keeps failing.
     */
    @Test
    fun failuresAreHandledPerAgent() =
        runTest {
            val triggers = Channel<Unit>(Channel.CONFLATED)
            val reads = Script(mapOf("a" to listOf("a1", "a2"), "b" to listOf(null, null, "b1", null, "b2")))
            val job = launch { reads.loop(this@runTest, triggers, listOf("a", "B")) }
            triggers.send(Unit)
            runCurrent()
            assertEquals(mapOf("a" to "a1"), reads.published.last())
            advanceTimeBy(7_000 - testScheduler.currentTime)
            assertEquals(mapOf("a" to "a1", "b" to "b1"), reads.published.last())
            triggers.send(Unit)
            runCurrent()
            assertEquals(mapOf("a" to "a2", "b" to "b1"), reads.published.last())
            advanceUntilIdle()
            assertEquals(mapOf("a" to "a2", "b" to "b2"), reads.published.last())
            // Each retry waits out the throttle, then the retry delay: 2 s after the first failure, 4 s after the next.
            val retry = AGENT_SELECTOR_READ_THROTTLE_MS + AGENT_SELECTOR_RETRY_MS
            val second = retry + AGENT_SELECTOR_READ_THROTTLE_MS + 2 * AGENT_SELECTOR_RETRY_MS
            val expected = listOf(0L to "a", 0L to "B", retry to "B", second to "B")
            assertEquals(expected + listOf(7_000L to "a", 7_000L to "B", 7_000L + retry to "B"), reads.calls)
            job.cancel()
        }

    /** A new chat or account starts without results, and a read that finishes for the old chat never lands. */
    @Test
    fun chatChangeResetsAndDropsLateResults() {
        val pending = mutableMapOf<String, CompletableDeferred<String?>>()
        var chat by mutableStateOf("one")
        var shown: Map<String, String> = emptyMap()
        composeRule.setContent {
            val key = chat
            val triggers = remember(key) { Channel<Unit>(Channel.CONFLATED) }
            shown =
                rememberAgentSelectorReads(triggers, agents = listOf("x"), inputs = key) {
                    pending.getOrPut(key) { CompletableDeferred() }.await()
                }
        }
        composeRule.waitForIdle()
        pending.getValue("one").complete("one")
        composeRule.waitForIdle()
        assertEquals(mapOf("x" to "one"), shown)

        chat = "two"
        composeRule.waitForIdle()
        assertEquals(emptyMap<String, String>(), shown)

        chat = "three"
        composeRule.waitForIdle()
        pending.getValue("two").complete("two")
        composeRule.waitForIdle()
        assertEquals(emptyMap<String, String>(), shown)
        pending.getValue("three").complete("three")
        composeRule.waitForIdle()
        assertEquals(mapOf("x" to "three"), shown)
    }

    /** Scripted per-agent read results, with each read's virtual time and every published map. */
    private class Script(
        results: Map<String, List<String?>>,
    ) {
        private val pending = results.mapValues { ArrayDeque(it.value) }
        val calls = mutableListOf<Pair<Long, String>>()
        val published = mutableListOf<Map<String, String>>()

        suspend fun loop(
            scope: TestScope,
            triggers: Channel<Unit>,
            agents: List<String>,
        ) = agentSelectorReadLoop(
            triggers = triggers,
            agents = { agents },
            read = { agent ->
                calls += scope.testScheduler.currentTime to agent
                pending[agent.lowercase()]?.removeFirstOrNull()
            },
            publish = { published += it },
        )
    }
}
