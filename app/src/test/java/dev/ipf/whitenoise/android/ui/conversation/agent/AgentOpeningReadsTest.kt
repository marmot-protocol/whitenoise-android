package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import dev.ipf.whitenoise.android.state.scheduleProfilePresentationWarm
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What a chat reads about its agents before it shows, and what the composer's first frame then has for agents whose
 * session rows are older than the first page (#6004), without paging through the chat twice (#5947).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentOpeningReadsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val codex = AgentHistoryRows()
    private val claude = AgentHistoryRows("55".repeat(32))
    private val agents = listOf(codex.sender, claude.sender)
    private val harness = AgentTranscriptHarness()
    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private var controller: ConversationController? = null

    /** Ends the chat's reads and releases its controller. */
    @After
    fun release() {
        scope.cancel()
        controller?.onCleared()
    }

    /** Two idle agents with sessions far behind the first page have their models in the composer's first frame. */
    @Test
    fun firstFrameHasBothExactModels() {
        val native = timeline()
        val (state, chat) = open(native)
        warm(chat, native)
        val first = frames(state, chat).first()
        assertEquals(mapOf(codex.sender to "gpt-5.2-codex", claude.sender to "claude-opus-5-5"), first.models())
        assertEquals(listOf(AgentLab.OpenAi, AgentLab.Anthropic), agents.map { first.getValue(it).lab })
        assertTrue("no agent is still loading", first.values.none { it.loading })
    }

    /** A failed read of one agent leaves the other's model in the first frame. */
    @Test
    fun oneAgentsFailedReadLeavesTheOthersModel() {
        val native = timeline().apply { failingSenders += claude.sender }
        val (state, chat) = open(native)
        warm(chat, native)
        val first = frames(state, chat).first()
        assertEquals(mapOf(codex.sender to "gpt-5.2-codex", claude.sender to null), first.models())
        assertTrue(first.getValue(claude.sender).loading)
    }

    /** An agent whose read is slow holds the chat back no longer than the opening budget, and fills in afterwards. */
    @Test
    fun oneAgentsSlowReadWaitsNoLongerThanTheOpeningBudget() {
        val native = timeline()
        val slow = CountDownLatch(1).also { native.heldSenders[claude.sender] = it }
        val (state, chat) = open(native)
        chat.scheduleProfilePresentationWarm(firstPage(native), null, markInitialPresentationReady = true)
        await { codex.sender in chat.agentTimeline.sessionReads.latest }
        assertFalse(chat.hasPreparedInitialPresentation)
        val budget = INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS
        shadowOf(Looper.getMainLooper()).idleFor(budget, TimeUnit.MILLISECONDS)
        assertTrue(chat.hasPreparedInitialPresentation)

        val frames = frames(state, chat)
        assertEquals("gpt-5.2-codex", frames.first().getValue(codex.sender).modelValue)
        assertTrue(frames.first().getValue(claude.sender).loading)
        slow.countDown()
        await { frames.last().getValue(claude.sender).modelValue == "claude-opus-5-5" }
    }

    /** A chat opened before its roster is known, such as from a notification, waits for it and shows both models. */
    @Test
    fun aRosterThatFollowsTheFirstPageIsWaitedFor() {
        val native = timeline()
        val (state, chat) = open(native)
        val roster = chat.members
        chat.members = emptyList()
        chat.scheduleProfilePresentationWarm(firstPage(native), null, markInitialPresentationReady = true)
        var checks = 0
        await { chat.hasPreparedInitialPresentation || ++checks == ROSTER_CHECKS }
        assertFalse("the chat shows without its agents", chat.hasPreparedInitialPresentation)
        chat.members = roster
        await { chat.hasPreparedInitialPresentation }
        val models = frames(state, chat).first().models()
        assertEquals(mapOf(codex.sender to "gpt-5.2-codex", claude.sender to "claude-opus-5-5"), models)
    }

    /** An account that has met no agents never waits for a chat's roster. */
    @Test
    fun aMissingRosterHoldsNoChatWithoutAgents() {
        val native = timeline()
        val (_, chat) = open(native, known = emptyList())
        chat.members = emptyList()
        warm(chat, native)
        assertTrue(native.queries.isEmpty())
    }

    /** The opening reads and the screen's own share one search, also for an agent without a session or a turn. */
    @Test
    fun openingAChatSearchesItsHistoryOnce() {
        val native = timeline()
        native.records = native.records.filterNot { it.sender == claude.sender && it.agentItem != null }
        val (state, chat) = open(native)
        scope.launch { chat.timelineSession.runReadScope { awaitCancellation() } }
        warm(chat, native)
        frames(state, chat)
        val reads = chat.agentTimeline.sessionReads
        await { agents.all { (reads.latest[it]?.serial ?: 0L) > 0L } }
        agents.forEach { agent ->
            val pages = (native.records.count { it.sender == agent } + PAGE - 1) / PAGE
            assertEquals("older pages for $agent", pages - 1, native.olderPages(agent))
        }
    }

    /** Only this chat's agents are read, so another chat's known agent never appears in it. */
    @Test
    fun onlyTheChatsOwnAgentsAreRead() {
        val stranger = AgentHistoryRows("66".repeat(32))
        val native = timeline()
        native.records = listOf(stranger.session("other", 1, "gemini-2.5-pro")) + native.records
        val (state, chat) = open(native)
        state.knownAgentAccountsStore.rememberAll("alice", listOf(stranger.sender))
        warm(chat, native)
        assertEquals(agents.toSet(), chat.agentTimeline.sessionReads.latest.keys)
        assertTrue(native.queries.none { it.sender == stranger.sender })
    }

    /** Both agents' sessions, each followed by its last turn and enough messages to push them off the first page. */
    private fun timeline() =
        FakeAgentTimeline().apply {
            records =
                listOf(
                    codex.session("c", 1, "gpt-5.2-codex"),
                    claude.session("d", 2, "claude-opus-5-5"),
                    codex.turn("c1", "c", 3),
                    claude.turn("d1", "d", 4),
                ) + codex.messages(450, from = 5) + claude.messages(450, from = 455)
        }

    /** The page the chat opens on, which holds none of the agents' sessions or turns. */
    private fun firstPage(native: FakeAgentTimeline): List<TimelineMessageRecordFfi> = native.records.takeLast(50)

    /** A chat with both agents, of which earlier visits met the [known] ones, reading from [native]. */
    private fun open(
        native: FakeAgentTimeline,
        known: List<String> = agents,
    ): Pair<WhiteNoiseAppState, ConversationController> {
        val state = harness.appState("Codex", native.marmot())
        state.knownAgentAccountsStore.rememberAll("alice", known)
        val chat =
            harness.controller(state, group = true, moreAgents = listOf(claude.sender), events = native::openEvents)
        controller = chat
        return state to chat
    }

    /** Applies the first page's warm and waits until it would let the chat show. */
    private fun warm(
        chat: ConversationController,
        native: FakeAgentTimeline,
    ) {
        chat.scheduleProfilePresentationWarm(firstPage(native), null, markInitialPresentationReady = true)
        await { chat.hasPreparedInitialPresentation }
    }

    /** Composes the composer's agents and collects each applied frame's entries by agent. */
    private fun frames(
        state: WhiteNoiseAppState,
        chat: ConversationController,
    ): List<Map<String, AgentSelectorEntry>> {
        val frames = mutableListOf<Map<String, AgentSelectorEntry>>()
        composeRule.setContent {
            CompositionLocalProvider(LocalKnownAgentAccounts provides KnownAgentAccounts.of(agents)) {
                val slots = rememberAgentSelectorAgents(state, chat, rememberRosterAgents(chat))
                val entries = rememberAgentSelectorEntries(state, chat, slots).first
                SideEffect { frames += entries.associateBy { it.pubkeyHex } }
            }
        }
        composeRule.waitForIdle()
        return frames
    }

    /** Each agent's model text. */
    private fun Map<String, AgentSelectorEntry>.models() = mapValues { it.value.modelValue }

    /** Runs the main looper, state writes and the clock until [condition] holds. */
    private fun await(condition: () -> Boolean) =
        composeRule.waitUntil(TIMEOUT_MS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(STEP_MS)
            condition()
        }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val STEP_MS = 100L

        /** Looper passes, each with a short real wait, in which a read that did not wait would have finished. */
        const val ROSTER_CHECKS = 30
        const val PAGE = 200
    }
}
