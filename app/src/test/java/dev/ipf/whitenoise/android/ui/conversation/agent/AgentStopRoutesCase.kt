package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.ConversationWindowSubscription
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessagesSubscription
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.state.COMPOSER_TOOLBAR_SETTING
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A chat with two agents, Claude and Codex, each working on a turn: its composer and Agent details over a fake history,
 * with every request that leaves the chat kept.
 */
abstract class AgentStopRoutesCase {
    @get:Rule
    val composeRule = createComposeRule()

    internal val claude = AgentHistoryRows()
    internal val codex = AgentHistoryRows("55".repeat(32))
    internal val claudeTurn = claude.turn("c1", "c", 3)
    internal val codexTurn = codex.turn("x1", "x", 4)
    internal val native =
        FakeAgentTimeline().apply {
            records = listOf(claude.session("c", 1), codex.session("x", 2), claudeTurn, codexTurn)
        }

    /** Asks the open activity page to show the history as it is now, or with false to end. */
    private val pageUpdates = Channel<Boolean>(Channel.UNLIMITED)

    /** How often an activity page was opened. */
    @Volatile
    internal var pagesOpened = 0
        private set

    /** The tags of every request that left the chat. */
    internal val published = CopyOnWriteArrayList<List<List<String>>>()

    /** Reads the requests this device sent before the chat was opened. */
    internal var ownRequests: () -> List<AppMessageRecordFfi> = { emptyList() }
    internal val harness = AgentTranscriptHarness()
    internal lateinit var state: WhiteNoiseAppState
    internal lateinit var controller: ConversationController
    internal lateinit var activity: ConversationAgentActivity
    internal var working = emptyList<AgentItem>()

    /** What a test shows in the chat besides the composer and Agent details. */
    internal var alongside: @Composable () -> Unit = {}

    /** Closes the chat. */
    @After
    fun close() {
        controller.onCleared()
    }

    /** Where [node] is in the window, which stays comparable while the sheet around it grows. */
    internal fun onScreen(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInWindow

    internal fun block(agent: AgentHistoryRows) {
        val list = BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(agent.sender, false, 1L)))
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(list, accountRef = checkNotNull(state.activeAccountRef))
        }
        await { working.none { it.agentPubkeyHex == agent.sender } }
        composeRule.waitForIdle()
    }

    /**
     * Takes [agent] out of the roster, which stays [verified] or not. Its rows stay in the chat, and so does its turn,
     * which never ends.
     */
    internal fun leave(
        agent: AgentHistoryRows,
        verified: Boolean = true,
    ) {
        composeRule.runOnIdle {
            controller.members = controller.members.filterNot { it.memberIdHex == agent.sender }
            controller.membersVerified = verified
        }
        settle()
        composeRule.waitForIdle()
    }

    internal fun openMenu() {
        open()
        await { working.size == 2 && activity.sessions?.read(codex.sender) != null }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { composeRule.onAllNodesWithContentDescription(stopText(codex)).fetchSemanticsNodes().isNotEmpty() }
    }

    internal fun openDetails(agent: String) {
        open()
        composeRule.runOnIdle { activity.show(agent) }
        await { activity.sessions?.read(agent) != null && stops(codex) == 1 }
    }

    /** Makes [rows] the chat's history and its loaded messages. */
    internal fun show(rows: List<TimelineMessageRecordFfi>) {
        native.records = rows
        load(rows)
        if (::activity.isInitialized) activity.sessions?.refresh()
    }

    /** Puts [row] in the history and on the open activity page, but not among the chat's loaded messages. */
    internal fun putOnPage(row: TimelineMessageRecordFfi) {
        native.put(row)
        pageUpdates.trySend(true)
    }

    /**
     * Puts [earlier] right before [later] in the history. The chat's loaded messages end with it and the open activity
     * page starts with [later], so no list has both.
     */
    internal fun loadUpTo(
        earlier: TimelineMessageRecordFfi,
        later: TimelineMessageRecordFfi,
    ) {
        val (before, after) = native.records.partition { native.records.indexOf(it) < native.records.indexOf(later) }
        native.records = before + earlier + after
        pushOffPage(earlier)
        load(before + earlier)
    }

    /** Pushes [row] and all before it off the open activity page, as newer messages do. They stay in the history. */
    internal fun pushOffPage(row: TimelineMessageRecordFfi) {
        val ids = native.records.map { it.messageIdHex }
        native.offPage += ids.take(ids.indexOf(row.messageIdHex) + 1)
        pageUpdates.trySend(true)
    }

    /**
     * Moves [row] before all that the open activity page still shows, as when its first event follows a later one. The
     * page alone tells of it.
     */
    internal fun moveBeforePage(row: TimelineMessageRecordFfi) {
        native.records = listOf(row) + native.records.filterNot { it.messageIdHex == row.messageIdHex }
        pushOffPage(row)
    }

    /** Ends the stream of the open activity page, which offers Retry then. */
    internal fun breakPage() {
        pageUpdates.trySend(false)
    }

    /** Lets the reads of [agent], which failed since the chat opened, succeed, and waits for what they change. */
    internal fun recoverReads(agent: AgentHistoryRows) {
        native.failingSenders -= agent.sender
        composeRule.runOnIdle { activity.sessions?.refresh() }
        await { activity.sessions?.read(agent.sender) != null }
        settle()
    }

    /** Has the open activity page reach back to the start of the chat again. */
    internal fun showWholePage() {
        native.offPage = emptySet()
        pageUpdates.trySend(true)
    }

    /** Takes [row] out of the chat, so that the open activity page loses it too. */
    internal fun takeFromChat(row: TimelineMessageRecordFfi) {
        native.remove(row)
        pageUpdates.trySend(true)
    }

    /** Makes [rows] the chat's loaded messages alone. The others stay in its history and on the activity page. */
    internal fun load(
        rows: List<TimelineMessageRecordFfi>,
        authoritative: Boolean = false,
    ) {
        controller.timeline =
            rows.mapIndexed { index, row ->
                TimelineMessage(
                    row.messageIdHex,
                    TimelineProjector.toAppMessageRecord(row),
                    MessageStatus.Received,
                    row,
                    authoritativeOrder = index.toULong().takeIf { authoritative },
                )
            }
    }

    /** The turn lines of the transcript, above the composer. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Lines() {
        Column {
            controller.agentTimeline.rows.mapNotNull { it.item }.filter { it.body is AgentItemBody.Turn }.forEach {
                AgentTurnLine(it, AgentItemActions("Claude", enabled = true, onSend = {}), Modifier.testTag(it.rowId))
            }
        }
    }

    /**
     * The composer's agent button and the activity sheet over one chat, as the conversation screen joins them, with
     * the [loaded] part of its history.
     */
    internal fun open(
        pinned: Boolean = true,
        loaded: List<TimelineMessageRecordFfi> = native.records,
    ) {
        prepareConversation(loaded, pinned)
        composeRule.setContent { ShotsTheme(darkTheme = true, amoled = true) { Chat() } }
        composeRule.waitForIdle()
    }

    /** Sets up the real controller without starting the composer's background reads. */
    internal fun prepareConversation(
        loaded: List<TimelineMessageRecordFfi>,
        pinned: Boolean = true,
    ) {
        state = harness.appState("Claude", marmot(), moreNames = mapOf(codex.sender to "Codex"))
        if (!pinned) {
            val withoutAgent = ComposerToolbarSettings(listOf(ComposerShortcut.More, ComposerShortcut.Camera))
            runBlocking { state.saveSetting(COMPOSER_TOOLBAR_SETTING, SettingScope.Device, withoutAgent).getOrThrow() }
        }
        controller =
            harness.controller(state, group = true, moreAgents = listOf(codex.sender), events = native::openEvents)
        load(loaded)
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun Chat() {
        activity = rememberConversationAgentActivity(state, controller)
        ProvideConversationAgentSessions(activity) {
            CompositionLocalProvider(*activity.transcriptLocals()) { Lines() }
            working = rememberWorkingAgentTurns(controller, state)
            alongside()
            Box(Modifier.padding(top = 700.dp, start = 16.dp)) {
                ComposerWithAgentFiles(controller, activity, hasPendingAttachments = false) { selector, _ ->
                    selector?.invoke(Modifier, true) { true }
                }
            }
        }
        activity.ActivitySheet(state, readOnly = false)
    }

    internal fun name(agent: AgentHistoryRows): String {
        val account = controller.conversationAccountRef
        return state.displayNameForAccount(account, agent.sender)
    }

    internal fun stopText(agent: AgentHistoryRows) = "Stop ${name(agent)}"

    internal fun stops(agent: AgentHistoryRows): Int {
        val nodes = composeRule.onAllNodesWithContentDescription(stopText(agent))
        return nodes.fetchSemanticsNodes().size
    }

    internal fun menuStop(hex: String) = composeRule.onNodeWithTag("$AGENT_MENU_STOP_TAG_PREFIX.$hex")

    internal fun detailsStop(agent: AgentHistoryRows) = composeRule.onNodeWithContentDescription(stopText(agent))

    /** The requests sent so far name the agents and rows of [turns], in that order. */
    internal fun assertStopped(vararg turns: TimelineMessageRecordFfi) {
        if (turns.isNotEmpty()) await { published.size >= turns.size }
        val named = published.map { tags -> listOf("p", "e").map { key -> tags.first { it[0] == key }[1] } }
        assertEquals(turns.map { listOf(it.sender, it.messageIdHex) }, named)
    }

    /** Waits until [seconds] of the unix clock have passed. */
    internal fun waitPast(seconds: Long) {
        val left = (seconds + 1) * 1_000 - System.currentTimeMillis()
        Thread.sleep(left.coerceAtLeast(0))
    }

    /** Gives a request that should not exist time to leave. */
    internal fun settle() {
        var steps = 0
        await { ++steps > SETTLE_STEPS }
    }

    /** Waits for [condition] while state writes, the main looper and the clock move on. */
    internal fun await(condition: () -> Boolean) =
        composeRule.waitUntil(TIMEOUT_MS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(STEP_MS)
            condition()
        }

    /** The fake timeline with an activity page over it, taking requests into [published]. */
    private fun marmot(): MarmotInterface {
        val timeline = native.marmot()
        val type = MarmotInterface::class.java
        val quiet =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                when (method.name.substringBefore('-')) {
                    // Only the read of this device's own requests has no limit.
                    "messages" -> if (args[2] == null) ownRequests() else emptyList()
                    else -> method.invoke(timeline, *args.orEmpty())
                }
            } as MarmotInterface
        return object : MarmotInterface by quiet {
            override fun timelineMessages(
                accountRef: String,
                query: TimelineMessageQueryFfi,
            ): TimelinePageFfi = native.read(query)

            override suspend fun openConversationWindow(
                accountRef: String,
                groupIdHex: String,
                mode: ConversationOpenModeFfi,
                messageIdHex: String?,
                initialRows: UInt?,
                timeoutMs: UInt,
            ): ConversationWindowSubscription = throw MarmotKitException.ConversationWindowNotReady()

            override suspend fun subscribeTimelineMessages(
                accountRef: String,
                groupIdHex: String?,
                limit: UInt?,
            ): TimelineMessagesSubscription {
                pagesOpened++
                return ActivityPage.create(native, pageUpdates)
            }

            override suspend fun sendCustomEventWithClientToken(
                accountRef: String,
                groupIdHex: String,
                kind: ULong,
                tags: List<List<String>>,
                content: String,
                clientToken: String,
            ): LocalSendAcceptanceFfi {
                published += tags
                return LocalSendAcceptanceFfi(clientToken, "request-${published.size}")
            }
        }
    }

    /** The activity page MDK opens: the history as it was, and as it is at each of the updates asked for. */
    private class ActivityPage private constructor() : TimelineMessagesSubscription(NoPointer) {
        private lateinit var timeline: FakeAgentTimeline
        private lateinit var updates: Channel<Boolean>
        private lateinit var page: TimelinePageFfi

        override fun snapshot(): TimelinePageFfi = page

        override suspend fun next(): TimelinePageFfi? {
            if (!updates.receive()) return null
            return timeline.page()
        }

        override fun close() = Unit

        companion object {
            /** Allocates the handle without its native constructor. */
            fun create(
                timeline: FakeAgentTimeline,
                updates: Channel<Boolean>,
            ): ActivityPage {
                val unsafeClass = Class.forName("sun.misc.Unsafe")
                val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
                val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
                return (allocate.invoke(unsafe, ActivityPage::class.java) as ActivityPage).apply {
                    this.timeline = timeline
                    this.updates = updates
                    page = timeline.page()
                }
            }

            private fun FakeAgentTimeline.page(): TimelinePageFfi {
                val rows = records.filterNot { it.messageIdHex in offPage }
                return TimelinePageFfi(rows, hasMoreBefore = offPage.isNotEmpty(), hasMoreAfter = false)
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val STEP_MS = 100L
        const val SETTLE_STEPS = 20
    }
}
