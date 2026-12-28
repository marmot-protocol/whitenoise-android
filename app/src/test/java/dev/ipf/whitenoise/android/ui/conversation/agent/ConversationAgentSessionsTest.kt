package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.reportedModel
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.AGENT_ID
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.VIEWER_ID
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/**
 * The chat's agent reads: which agents they cover, that every surface of a chat shares them, that a failed read keeps
 * the last good one, also across a stop and restart, and that a new chat starts without the old chat's reads.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ConversationAgentSessionsTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val harness = AgentTranscriptHarness()
    private val tracked = mutableListOf<ConversationController>()

    /** A session with slash commands, its running turn and a waiting approval. */
    private val rows = AgentRecordingFixtures.load("claude_approval_denied", events = 4)

    /** Clears every controller the test made. */
    @After
    fun tearDown() {
        AgentItemReader.onDecodeForTest = null
        tracked.forEach { runCatching { it.onCleared() } }
        tracked.clear()
    }

    /** The agents are the known ones and those a surface met, once each, without the viewer or blocked accounts. */
    @Test
    fun agentsJoinKnownAndMetWithoutViewerOrBlocked() {
        val state = harness.appState("Claude")
        val controller = harness.controller(state, group = true).also { tracked += it }
        val met = "aa".repeat(32)
        controller.members += AppGroupMemberRecordFfi(met, null, false)
        val sessions = ConversationAgentSessions(controller) { listOf(AGENT_ID, VIEWER_ID, AGENT_ID.uppercase()) }
        sessions.see(listOf(met, met.uppercase()))
        assertEquals(listOf(AGENT_ID, met), sessions.agents)

        block(state, met)
        assertEquals(listOf(AGENT_ID), sessions.agents)
    }

    /** Surfaces under the chat's provider share its reads instead of starting their own. */
    @Test
    fun providedSessionsAreShared() {
        val state = harness.appState("Claude")
        val controller = harness.controller(state, group = true).also { tracked += it }
        val other = harness.controller(state, group = true).also { tracked += it }
        var owner: ConversationAgentSessions? = null
        var shared: ConversationAgentSessions? = null
        var separate: ConversationAgentSessions? = null
        composeRule.setContent {
            val sessions = rememberAgentSessionsOwner(controller) { emptyList() }
            owner = sessions
            CompositionLocalProvider(LocalConversationAgentSessions provides sessions) {
                shared = rememberConversationAgentSessions(controller)
                separate = rememberConversationAgentSessions(other)
            }
        }
        composeRule.waitForIdle()
        assertSame(owner, shared)
        assertNotSame(owner, separate)
    }

    /** A failed read, and its retry, keep the agent's last good read; the next success replaces it. */
    @Test
    fun failedReadsKeepTheLastGoodRead() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        lateinit var sessions: ConversationAgentSessions
        composeRule.setContent { sessions = rememberAgentSessionsOwner(controller) { listOf(AGENT_ID) } }
        awaitReads { (sessions.read(AGENT_ID)?.serial ?: 0L) > 0L }
        assertTrue(AGENT_ID.lowercase() in sessions.attempted)

        native.failing = true
        composeRule.runOnIdle { sessions.refresh() }
        awaitReads { native.failures > 0 }
        val good = checkNotNull(sessions.read(AGENT_ID))
        assertNotNull(good.session)
        assertNotNull(good.turn)
        awaitReads { native.failures > 1 }
        assertSame(good, sessions.read(AGENT_ID))

        val since = sessions.nextSerial
        native.failing = false
        composeRule.runOnIdle { sessions.refresh() }
        awaitReads { (sessions.read(AGENT_ID)?.serial ?: 0L) >= since }
        assertTrue(checkNotNull(sessions.read(AGENT_ID)).serial > good.serial)
    }

    /** The native read supplies a newer turn once, while the transcript keeps its old one until it catches up. */
    @Test
    fun nativeReadReusesOnlyMatchingLoadedItems() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        controller.timeline = rows
        val turn =
            checkNotNull(
                controller.agentTimeline.rows
                    .single { it.source.item.itemType == "turn" }
                    .item,
            )
        val session =
            checkNotNull(
                controller.agentTimeline.rows
                    .single { it.source.item.itemType == "session" }
                    .item,
            )
        lateinit var sessions: ConversationAgentSessions
        composeRule.setContent { sessions = rememberAgentSessionsOwner(controller) { listOf(AGENT_ID) } }
        awaitReads { sessions.read(AGENT_ID) != null }
        assertSame(turn, sessions.read(AGENT_ID)?.turn)
        assertSame(session, sessions.read(AGENT_ID)?.session)

        val revision = turn.version + 1
        val projectedVersion = revision.toULong()
        val turnDecodes = AtomicInteger()
        AgentItemReader.onDecodeForTest = { if (it == turn.rowId) turnDecodes.incrementAndGet() }
        native.records =
            native.records.map { row ->
                if (row.messageIdHex == turn.rowId) {
                    row.copy(agentItem = row.agentItem?.copy(version = projectedVersion))
                } else {
                    row
                }
            }
        composeRule.runOnIdle { sessions.refresh() }
        awaitReads { sessions.read(AGENT_ID)?.turn?.version == revision }
        val newer = checkNotNull(sessions.read(AGENT_ID)?.turn)
        assertNotSame(turn, newer)
        assertSame(session, sessions.read(AGENT_ID)?.session)
        assertSame(
            turn,
            controller.agentTimeline.rows
                .single { it.source.messageId == turn.rowId }
                .item,
        )

        val nativeTurn = native.records.single { it.messageIdHex == turn.rowId }
        composeRule.runOnIdle {
            controller.timeline =
                rows.map { if (it.record.messageIdHex == turn.rowId) it.copy(projected = nativeTurn) else it }
        }
        assertSame(
            newer,
            controller.agentTimeline.rows
                .single { it.source.messageId == turn.rowId }
                .item,
        )
        assertEquals(1, turnDecodes.get())
    }

    /** A screen that stops and starts again keeps the agent's last session and turn while the first reads fail. */
    @Test
    fun restartKeepsTheLastGoodReadWhileReadsFail() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        val owner = SessionsLifecycleOwner()
        lateinit var sessions: ConversationAgentSessions
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                sessions = rememberAgentSessionsOwner(controller) { listOf(AGENT_ID) }
            }
        }
        awaitReads { (sessions.read(AGENT_ID)?.serial ?: 0L) > 0L }

        native.failing = true
        composeRule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        composeRule.waitForIdle()
        val good = checkNotNull(sessions.read(AGENT_ID))
        assertNotNull(good.session)
        assertNotNull(good.turn)
        val before = native.failures
        composeRule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        awaitReads { native.failures > before + 1 }
        assertSame(good, sessions.read(AGENT_ID))
    }

    /** Twenty updates of a turn followed by 10,000 messages reach the chat without another older page (#5947). */
    @Test
    fun updatesOfALongTurnReadNoOlderPages() {
        val agent = AgentHistoryRows()
        val native = FakeAgentTimeline()
        native.records = listOf(agent.session("s", 1), agent.turn("t", "s", 2)) + agent.messages(10_000, from = 3)
        val state = harness.appState("Codex", native.marmot())
        val controller = harness.controller(state, group = true, events = native::openEvents).also { tracked += it }
        lateinit var sessions: ConversationAgentSessions
        composeRule.setContent { sessions = rememberAgentSessionsOwner(controller) { listOf(AGENT_ID) } }
        awaitReads { (sessions.read(AGENT_ID)?.serial ?: 0L) > 0L }
        val older = native.olderPages()

        repeat(20) { update ->
            native.put(agent.turn("t", "s", 2, version = update + 2))
            awaitReads { sessions.read(AGENT_ID)?.turn?.version == update + 2L }
        }
        assertEquals(older, native.olderPages())
    }

    /** While the turn cannot be read, the session's model still shows and follows a new session. */
    @Test
    fun aFailedTurnReadKeepsTheModelCurrent() {
        val agent = AgentHistoryRows()
        val native = FakeAgentTimeline().apply { failingOlderPages = true }
        native.records = agent.messages(300, from = 1) + agent.session("s1", 400, "gpt-5.2-codex")
        val state = harness.appState("Codex", native.marmot())
        val controller = harness.controller(state, group = true, events = native::openEvents).also { tracked += it }
        lateinit var sessions: ConversationAgentSessions
        composeRule.setContent { sessions = rememberAgentSessionsOwner(controller) { listOf(AGENT_ID) } }
        awaitReads { native.failures > 0 }
        assertEquals("gpt-5.2-codex", sessions.model())

        native.put(agent.session("s2", 500, "gpt-5.3-codex"))
        awaitReads { sessions.model() == "gpt-5.3-codex" }
        assertEquals("a read without its turn is not a whole one", 0L, sessions.read(AGENT_ID)?.serial)

        native.failingOlderPages = false
        awaitReads { (sessions.read(AGENT_ID)?.serial ?: 0L) > 0L }
        assertEquals("gpt-5.3-codex", sessions.model())
    }

    /** The model the agent's last read reports. */
    private fun ConversationAgentSessions.model(): String? {
        val body = read(AGENT_ID)?.session?.body as? AgentItemBody.Session
        return body?.reportedModel
    }

    /** A new chat starts without the old chat's reads and reads its own agents. */
    @Test
    fun aNewChatStartsEmpty() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val first = harness.controller(state, group = true).also { tracked += it }
        val second = harness.controller(state, group = true).also { tracked += it }
        val chat = mutableStateOf(first)
        lateinit var sessions: ConversationAgentSessions
        composeRule.setContent { sessions = rememberAgentSessionsOwner(chat.value) { listOf(AGENT_ID) } }
        awaitReads { sessions.read(AGENT_ID) != null }
        val old = sessions

        native.failing = true
        composeRule.runOnIdle { chat.value = second }
        awaitReads { native.failures > 0 }
        assertNotSame(old, sessions)
        assertNull(sessions.read(AGENT_ID))

        native.failing = false
        awaitReads { sessions.read(AGENT_ID) != null }
    }

    /** Once the overviews have loaded, a failed read keeps them while it is retried. */
    @Test
    fun overviewsKeepTheirReadsWhileAReadFails() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        val page = TimelinePageFfi(rows.mapNotNull { it.projected }, hasMoreBefore = false, hasMoreAfter = false)
        lateinit var sessions: ConversationAgentSessions
        var load: AgentOverviewLoad? = null
        composeRule.setContent {
            sessions = rememberAgentSessionsOwner(controller) { listOf(AGENT_ID) }
            CompositionLocalProvider(LocalConversationAgentSessions provides sessions) {
                load = rememberAgentOverviews(state, controller, emptyList()) { FixedPage(page) }
            }
        }
        awaitReads { !load?.overviews.isNullOrEmpty() }
        val loaded = load?.overviews

        native.failing = true
        composeRule.runOnIdle { sessions.refresh() }
        awaitReads { native.failures > 1 }
        assertEquals(loaded, load?.overviews)
        assertNotNull(sessions.read(AGENT_ID))
    }

    /** A departed agent's retained timeline and cached session cannot keep its pinned settings open. */
    @Test
    fun pinnedOverviewBecomesUnavailableWhenAgentLeavesVerifiedRoster() {
        val state = harness.appState("Claude", FakeAgentTimeline(rows).marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        val page = TimelinePageFfi(rows.mapNotNull { it.projected }, hasMoreBefore = false, hasMoreAfter = false)
        lateinit var sessions: ConversationAgentSessions
        var overviews: List<AgentOverview>? = null
        composeRule.setContent {
            sessions = rememberAgentSessionsOwner(controller) { listOf(AGENT_ID) }
            CompositionLocalProvider(LocalConversationAgentSessions provides sessions) {
                overviews = rememberAgentOverviews(state, controller, listOf(AGENT_ID)) { FixedPage(page) }.overviews
            }
        }
        awaitReads { overviews?.singleOrNull()?.agentPubkeyHex == AGENT_ID }
        assertTrue(controller.membersVerified)
        assertTrue(agentOverviewInputs(page.messages, System.currentTimeMillis()).any { it.sender == AGENT_ID })
        assertNotNull(sessions.read(AGENT_ID))

        composeRule.runOnIdle {
            controller.members = controller.members.filterNot { it.memberIdHex == AGENT_ID }
        }
        awaitReads { overviews?.isEmpty() == true }
        assertNull(sessions.read(AGENT_ID))
        assertEquals(
            AgentOverviewSelection.Unavailable(AGENT_ID),
            resolveAgentOverviewSelection(checkNotNull(overviews), AGENT_ID, displayedHex = AGENT_ID, pinned = true),
        )
    }

    /** Blocks [agent] for the signed-in account. */
    private fun block(
        state: WhiteNoiseAppState,
        agent: String,
    ) = state.runtimeMirrors.blocks.install(
        BlockListSnapshotFfi(revision = 1uL, users = listOf(BlockedUserFfi(agent, false, 1L))),
        accountRef = checkNotNull(state.activeAccountRef),
    )

    /**
     * Waits for [condition] while applying state writes, running the main looper and stepping the clock, so a read
     * runs its throttle or retry delay and posts its result.
     */
    private fun awaitReads(condition: () -> Boolean) =
        composeRule.waitUntil(TIMEOUT_MS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(STEP_MS)
            condition()
        }

    /** A lifecycle the test moves between started and stopped. */
    private class SessionsLifecycleOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
    }

    /** An activity page that stays at [page]. */
    private class FixedPage(
        private val page: TimelinePageFfi,
    ) : ConversationTimelineSubscriptionHandle {
        override fun snapshot(): TimelinePageFfi = page

        override suspend fun nextWindow(): TimelinePageFfi? = awaitCancellation()

        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = TimelinePageOutcome.Advanced(page)

        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = TimelinePageOutcome.Advanced(page)

        override suspend fun cancel() = Unit

        override fun close() = Unit
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val STEP_MS = 100L
    }
}
