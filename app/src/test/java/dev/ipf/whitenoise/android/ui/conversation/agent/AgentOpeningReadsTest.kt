package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.shownComposerGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
 * What a chat that starts to open reads about its agents, how long its composer waits for that, and what the
 * composer's first frame then has for agents whose session rows are older than the first page (#6004), without paging
 * through the chat twice (#5947).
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
    private val controllers = mutableListOf<ConversationController>()

    /** Ends the chats' reads and releases their controllers. */
    @After
    fun release() {
        scope.cancel()
        controllers.forEach { it.onCleared() }
    }

    /** Two idle agents with sessions far behind the first page have their models in the composer's first frame. */
    @Test
    fun firstFrameHasBothExactModels() {
        val native = timeline()
        val (state, chat) = open(native)
        awaitComposer(chat)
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
        awaitComposer(chat)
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
        start(chat)
        await { codex.sender in chat.agentTimeline.sessionReads.latest }
        assertFalse("the composer shows before the budget is over", chat.showsComposer())
        shadowOf(Looper.getMainLooper()).idleFor(AGENT_OPENING_BUDGET_MS, TimeUnit.MILLISECONDS)
        assertTrue(chat.showsComposer())

        val frames = frames(state, chat)
        assertEquals("gpt-5.2-codex", frames.first().getValue(codex.sender).modelValue)
        assertTrue(frames.first().getValue(claude.sender).loading)
        slow.countDown()
        await { frames.last().getValue(claude.sender).modelValue == "claude-opus-5-5" }
    }

    /** A chat opened before its roster is known, such as from a notification, waits for it and shows both models. */
    @Test
    fun aRosterThatIsStillReadIsWaitedFor() {
        val native = timeline()
        val (state, chat) = open(native)
        val roster = chat.members
        chat.members = emptyList()
        start(chat)
        repeat(ROSTER_CHECKS) { pass() }
        assertFalse("the composer shows without its agents", chat.showsComposer())
        chat.members = roster
        await { chat.showsComposer() }
        val models = frames(state, chat).first().models()
        assertEquals(mapOf(codex.sender to "gpt-5.2-codex", claude.sender to "claude-opus-5-5"), models)
    }

    /**
     * An agent that only the first page makes known, by a turn row whose session is on an older page, is listed once
     * it is read, so its first entry has its model. Neither the page nor the composer waits for it (#6076).
     */
    @Test
    fun anAgentTheFirstPageMakesKnownIsListedWithItsModel() {
        val native = timeline()
        native.records += claude.turn("d2", "d", 1_000)
        val held = CountDownLatch(1).also { native.heldSenders[claude.sender] = it }
        val (state, chat) = open(native, known = listOf(codex.sender))
        awaitComposer(chat)
        val frames = frames(state, chat)
        showFirstPage(native, chat)
        await { native.queries.any { it.sender == claude.sender } }
        composeRule.waitForIdle()
        held.countDown()
        await { frames.last().size == agents.size }
        val both = mapOf(codex.sender to "gpt-5.2-codex", claude.sender to "claude-opus-5-5")
        assertEquals(listOf(both - claude.sender, both), frames.map { it.models() }.distinct())
    }

    /** One whose read is slow is listed as loading once the opening budget is over, and fills in afterwards. */
    @Test
    fun aSlowReadOfAnAgentTheFirstPageMakesKnownIsWaitedForNoLongerThanTheBudget() {
        val native = timeline()
        native.records += claude.turn("d2", "d", 1_000)
        val held = CountDownLatch(1).also { native.heldSenders[claude.sender] = it }
        val (state, chat) = open(native, known = emptyList())
        start(chat)
        assertTrue(chat.showsComposer())
        showFirstPage(native, chat)
        await { native.queries.any { it.sender == claude.sender } }
        assertFalse(chat.agentTimeline.sessionReads.lists(claude.sender))
        shadowOf(Looper.getMainLooper()).idleFor(AGENT_OPENING_BUDGET_MS, TimeUnit.MILLISECONDS)

        val frames = frames(state, chat)
        assertTrue(frames.first().getValue(claude.sender).loading)
        held.countDown()
        await { frames.last().getValue(claude.sender).modelValue == "claude-opus-5-5" }
    }

    /** A chat without a known agent shows its composer at once and reads nothing, with or without its roster. */
    @Test
    fun aChatWithoutKnownAgentsWaitsForNothing() {
        val native = timeline()
        val (_, chat) = open(native, known = emptyList())
        chat.members = emptyList()
        start(chat)
        assertTrue(chat.showsComposer())

        val (_, other) = open(native, known = listOf("66".repeat(32)))
        start(other)
        assertTrue(other.showsComposer())
        assertTrue(native.queries.isEmpty())
    }

    /** A chat that is loaded again, as after a failed start, never takes its composer away. */
    @Test
    fun loadingTheChatAgainKeepsItsComposer() {
        val native = timeline()
        val (_, chat) = open(native)
        awaitComposer(chat)
        start(chat)
        assertTrue(chat.showsComposer())
    }

    /** A retry after a first load that failed mid-read reads the agents again before the composer shows (#6076). */
    @Test
    fun aRetriedLoadReadsTheAgentsAgain() {
        val native = timeline()
        val (state, chat) = open(native)
        failLoadWhileReading(native, chat)
        val held = CountDownLatch(1)
        agents.forEach { native.heldSenders[it] = held }
        start(chat)
        assertFalse("the composer shows without its agents' models", chat.showsComposer())
        held.countDown()
        await { chat.showsComposer() }
        val models = frames(state, chat).first().models()
        assertEquals(mapOf(codex.sender to "gpt-5.2-codex", claude.sender to "claude-opus-5-5"), models)
    }

    /** When the failed load left messages on screen, the composer below them stays while the retry reads. */
    @Test
    fun aRetriedLoadKeepsTheComposerBelowItsMessages() {
        val native = timeline()
        val (_, chat) = open(native)
        failLoadWhileReading(native, chat)
        showFirstPage(native, chat)
        start(chat)
        assertTrue(chat.showsComposer())
        await { chat.agentTimeline.sessionReads.latest.keys == agents.toSet() }
    }

    /** A chat left while its agents are read ends those reads and the watch they opened. */
    @Test
    fun leavingTheChatEndsItsOpeningReads() {
        val native = timeline()
        val slow = CountDownLatch(1).also { native.heldSenders[claude.sender] = it }
        val (_, chat) = open(native)
        val opening = start(chat)
        await { codex.sender in chat.agentTimeline.sessionReads.latest }
        opening.cancel()
        slow.countDown()
        await { opening.isCompleted && native.openStreams == 0 }
        assertFalse(claude.sender in chat.agentTimeline.sessionReads.latest)
    }

    /** The opening reads and the screen's own share one search, also for an agent without a session or a turn. */
    @Test
    fun openingAChatSearchesItsHistoryOnce() {
        val native = timeline()
        native.records = native.records.filterNot { it.sender == claude.sender && it.agentItem != null }
        val (state, chat) = open(native)
        awaitComposer(chat)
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
        awaitComposer(chat)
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

    /** A chat with both agents, of which earlier visits met the [known] ones, reading from [native]. */
    private fun open(
        native: FakeAgentTimeline,
        known: List<String> = agents,
    ): Pair<WhiteNoiseAppState, ConversationController> {
        val state = harness.appState("Codex", native.marmot())
        state.knownAgentAccountsStore.rememberAll("alice", known)
        val chat =
            harness.controller(state, group = true, moreAgents = listOf(claude.sender), events = native::openEvents)
        controllers += chat
        return state to chat
    }

    /** Starts the chat's reads of its agents, as the controller does before the chat's first composition. */
    private fun start(chat: ConversationController): Job {
        val now = CoroutineStart.UNDISPATCHED
        return scope.launch(start = now) { chat.openAgents() }
    }

    /** Starts [chat] and ends that load while the first read of each agent is still running, as a failed one does. */
    private fun failLoadWhileReading(
        native: FakeAgentTimeline,
        chat: ConversationController,
    ) {
        val reads = chat.agentTimeline.sessionReads
        val held = CountDownLatch(1)
        agents.forEach { native.heldSenders[it] = held }
        val load = start(chat)
        await { native.queries.size == agents.size }
        load.cancel()
        held.countDown()
        await { load.isCompleted }
        assertTrue(reads.latest.isEmpty())
    }

    /** Publishes the newest rows of [native] as the first page of [chat]. */
    private fun showFirstPage(
        native: FakeAgentTimeline,
        chat: ConversationController,
    ) {
        val page = TimelinePageFfi(native.records.takeLast(5), hasMoreBefore = true, hasMoreAfter = false)
        runBlocking { chat.testRefreshCurrentTimeline("alice") { page } }
    }

    /** Starts [chat] and waits until its composer may show. */
    private fun awaitComposer(chat: ConversationController) {
        start(chat)
        await { chat.showsComposer() }
    }

    /** Whether a chat the viewer may write in shows its composer. */
    private fun ConversationController.showsComposer(): Boolean {
        val gate = ComposerGate.COMPOSER
        return shownComposerGate(gate) == gate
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
            pass()
            condition()
        }

    /** Applies state writes and runs what is due on the main looper, after a short real wait for reads off it. */
    private fun pass() {
        Thread.sleep(REAL_WAIT_MS)
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.mainClock.advanceTimeBy(STEP_MS)
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val STEP_MS = 100L

        const val REAL_WAIT_MS = 5L

        /** Passes in which a read that did not wait would have finished. */
        const val ROSTER_CHECKS = 30
        const val PAGE = 200
    }
}
