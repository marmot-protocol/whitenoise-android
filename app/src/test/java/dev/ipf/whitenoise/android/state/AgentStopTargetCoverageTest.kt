package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorRead
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentStatus
import dev.ipf.whitenoise.android.ui.conversation.agent.FakeAgentTimeline
import dev.ipf.whitenoise.android.ui.conversation.agent.agentOverviews
import dev.ipf.whitenoise.android.ui.conversation.agent.agentProjectionEvent
import dev.ipf.whitenoise.android.ui.conversation.agent.finished
import dev.ipf.whitenoise.android.ui.conversation.agent.mergeAgentTurns
import dev.ipf.whitenoise.android.ui.conversation.agent.readAgentSession
import dev.ipf.whitenoise.android.ui.conversation.agent.readAgentSessionAndTurn
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Stop acts only on the exact open turn it was shown for, however long the session is (#5577, #5947). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentStopTargetCoverageTest {
    /** A press or retry from an older row can send only while the same worker's exact turn is open. */
    @Test
    fun stopChecksTheDisplayedSessionAndTurnBeforePublishing() =
        runTest {
            val (session, turn) = AgentRecordingFixtures.load("codex_approval_allowed", events = 3)
            val shown = requireNotNull(AgentItemReader.read(turn.record, turn.projected))
            val sessionRow = requireNotNull(session.projected)
            val turnRow = requireNotNull(turn.projected)
            val sessionItem = requireNotNull(sessionRow.agentItem)
            val turnItem = requireNotNull(turnRow.agentItem)
            val anotherSession = sessionItem.copy(session = "another-session")
            val newerRows =
                listOf(
                    turnRow.copy(messageIdHex = "subagent-task", agentItem = turnItem.copy(itemType = "task")),
                    sessionRow.copy(messageIdHex = "another-session-row", agentItem = anotherSession),
                    turnRow.copy(
                        messageIdHex = "another-turn-row",
                        agentItem = turnItem.copy(session = anotherSession.session, turn = "another-turn"),
                    ),
                )
            var rows = listOf(sessionRow, turnRow) + newerRows
            val published = mutableListOf<List<List<String>>>()
            val native = stopNative(shown.agentPubkeyHex, published) { rows }
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            val stop = AgentRequest.Interrupt(words = "Stop")
            try {
                controller.retryMembers()
                assertTrue("the fixture must permit sends", controller.canSendMessages)
                val otherSessionCanKeepRunning = controller.sendAgentRequest(shown, stop, "initial")
                assertEquals(app.toast?.diagnosticReport, "accepted", otherSessionCanKeepRunning?.eventId)
                rows = listOf(turnRow)
                val turnWithoutSessionRow = controller.sendAgentRequest(shown, stop, "no-session-row")
                assertEquals(app.toast?.diagnosticReport, "accepted", turnWithoutSessionRow?.eventId)
                rows = listOf(turnRow.copy(agentItem = turnItem.copy(session = null)))
                val untagged = shown.copy(session = null)
                val turnWithoutSessionTag = controller.sendAgentRequest(untagged, stop, "no-session-tag")
                assertEquals(app.toast?.diagnosticReport, "accepted", turnWithoutSessionTag?.eventId)
                val wrongRows =
                    listOf(
                        listOf(sessionRow, turnRow.copy(messageIdHex = "new-turn")),
                        listOf(sessionRow, turnRow.copy(agentItem = turnItem.copy(turn = "different-turn"))),
                        listOf(sessionRow, turnRow.copy(agentItem = turnItem.copy(state = AgentItemStateFfi.DONE))),
                        listOf(sessionRow.copy(agentItem = sessionItem.copy(state = AgentItemStateFfi.DONE)), turnRow),
                        listOf(sessionRow, turnRow.copy(agentItem = turnItem.copy(turn = null))),
                    )
                for ((index, replacement) in wrongRows.withIndex()) {
                    rows = replacement + newerRows
                    assertNull(controller.sendAgentRequest(shown, stop, "retry-$index"))
                }
                assertEquals(3, published.size)
                for (tags in published) {
                    assertEquals(listOf("p", shown.agentPubkeyHex), tags.first { it.first() == "p" })
                    assertEquals(listOf("e", shown.rowId), tags.first { it.first() == "e" })
                }
            } finally {
                controller.onCleared()
            }
        }

    /**
     * Once the open chat knows the turn, Stop reads no older page however many messages followed, and is still refused
     * after the turn was replaced or its session closed (#5947). Only a newest message that left the history makes it
     * search the session again, once.
     */
    @Test
    fun stopInALongSessionReadsNoOlderPages() =
        withOpenChat {
            assertEquals("accepted", stop("first"))
            val older = timeline.olderPages()
            assertTrue("the first Stop searches the session", older > 0)
            timeline.records += agent.messages(10, from = 20_000)
            assertEquals("accepted", stop("second"))
            assertEquals("accepted", setModel("model"))

            timeline.records += agent.turn("t2", "s", 30_000)
            assertNull("a replaced turn", stop("replaced"))
            assertEquals("no search so far", older, timeline.olderPages())
            timeline.records = timeline.records.dropLast(1)
            update(session.finished())
            assertNull("a closed session", stop("closed"))
            assertNull("a closed session's own action", ownAction("closed-own"))
            assertEquals("a closed current session's settings", "accepted", setModel("closed-model"))
            assertEquals("one search after the replacement left", 2 * older, timeline.olderPages())
        }

    /** Nor for a turn whose replacement was seen and then pruned, though reads then find it the session's newest. */
    @Test
    fun stopIsRefusedOnceTheReplacementWasPruned() =
        withOpenChat {
            val first = requireNotNull(controller.readAgentSession(agent.sender))
            controller.agentTimeline.sessionReads.learn(listOf(requireNotNull(controller.agentTimeline.itemFor(turn))))
            timeline.records += agent.turn("t2", "s", 30_000)
            assertEquals("s" to AgentStatus.Working, statusAfter(first))
            timeline.records = timeline.records.dropLast(1)
            assertEquals("s" to AgentStatus.Idle, statusAfter(first))
            assertNull("the turn left open", stop("replaced"))
            assertEquals("nothing was sent", emptyList<Any>(), published)
        }

    /** Nor once its closed session was pruned, though only a read of MDK ever found the two. */
    @Test
    fun stopIsRefusedOnceItsClosedSessionWasPruned() =
        withOpenChat {
            timeline.records = listOf(session.finished()) + timeline.records.drop(1)
            assertEquals(AgentStatus.Idle, statusAfter(checkNotNull(controller.readAgentSession(agent.sender))).second)
            timeline.records = timeline.records.drop(1)
            assertNull("the turn left open", stop("closed"))
        }

    /** MDK can hold a turn for a while after it expired. Its Stop is refused, though its row still reads as open. */
    @Test
    fun stopIsRefusedForAnExpiredTurn() =
        withOpenChat {
            val now = (System.currentTimeMillis() / 1_000).toULong()
            val others = timeline.records - turn
            val expired = turn.copy(retentionExpiresAt = now - 1uL)
            timeline.records = listOf(expired) + others
            assertNull("an expired turn", stop("expired", expired))
            val lasting = turn.copy(retentionExpiresAt = now + 600uL)
            timeline.records = listOf(lasting) + others
            assertEquals("accepted", stop("lasting", lasting))
        }

    /** The deadline can also pass while the turn is looked up, before the request goes out. */
    @Test
    fun stopIsRefusedForATurnThatExpiresDuringItsLookup() =
        withOpenChat {
            val deadline = System.currentTimeMillis() / 1_000 + 2
            val expiring = turn.copy(retentionExpiresAt = deadline.toULong())
            timeline.records = listOf(expiring) + (timeline.records - turn)
            timeline.afterRead = { while (System.currentTimeMillis() / 1_000 <= deadline) Thread.sleep(50) }
            assertNull(stop("expiring", expiring))
        }

    /** New session and settings act on the current session item whatever its state; own actions need it open. */
    @Test
    fun newSessionAndSettingsAreAcceptedForTheCurrentSessionWhateverItsState() =
        withOpenChat {
            assertEquals("accepted", newSession("open"))
            assertEquals("accepted", ownAction("open-own"))
            val item = requireNotNull(session.agentItem)
            val done = item.copy(state = AgentItemStateFfi.DONE)
            val closed = listOf(done, item.copy(state = AgentItemStateFfi.CANCELLED), done.copy(session = null))
            for ((index, agentItem) in closed.withIndex()) {
                update(session.copy(agentItem = agentItem))
                assertEquals("accepted", newSession("closed-$index"))
                assertEquals("accepted", setModel("closed-model-$index"))
                assertNull("a closed session's own action", ownAction("closed-own-$index"))
            }

            timeline.put(agent.session("s2", 9_901), index = 9_901)
            assertNull("the session was replaced", newSession("replaced"))
            assertNull("a replaced session's settings", setModel("replaced-model"))
        }

    /** A turn or session that MDK has stored refuses the controls of the one it replaced before it is announced. */
    @Test
    fun aStoredReplacementRefusesControlsBeforeItIsAnnounced() =
        withOpenChat {
            assertEquals("accepted", stop("known"))
            assertEquals("accepted", setModel("known-model"))

            timeline.put(agent.turn("t2", "s", 9_900), index = 9_900)
            assertNull("the turn was replaced", stop("replaced"))
            assertEquals("the session was not", "accepted", setModel("same-session"))

            timeline.put(agent.session("s2", 9_901), index = 9_901)
            assertNull("the session was replaced", setModel("replaced-session"))
        }

    /**
     * The agent settings show the running session behind a finished or unnamed one, and a request for the shown session
     * is sent. One for a finished, replaced or unnamed session is refused (#6056).
     */
    @Test
    fun settingsShowTheRunningSessionThatRequestsReach() =
        withOpenChat {
            timeline.records = listOf(session, turn) + agent.messages(300, from = 3)
            val placeholder = agent.placeholder(20_000)
            timeline.put(placeholder)
            assertEquals("s" to true, shownSession())
            assertEquals("accepted", setModel("behind-placeholder"))
            assertNull("no session to set", setModel("placeholder", placeholder))

            val replacement = agent.session("s2", 20_001)
            timeline.put(replacement)
            assertEquals("s2" to true, shownSession())
            assertNull("a replaced session", setModel("replaced"))
            assertEquals("accepted", setModel("replacement", replacement))

            timeline.put(replacement.finished())
            assertEquals("s" to true, shownSession())
            assertNull("a finished session", setModel("finished", replacement))
            assertEquals("accepted", setModel("still-running"))

            timeline.put(session.finished())
            assertEquals("s2" to false, shownSession())
            assertNull("non-current finished session", setModel("all-finished"))
            assertEquals(
                "current finished session accepts settings",
                "accepted",
                setModel("current-finished", replacement),
            )
            assertNull("current finished session refuses own action", ownAction("current-finished-own", replacement))
        }

    /**
     * After a cold open the first read stops behind the finished item, which keeps the composer's wait short. The next
     * one shows the running session however far back it is, and its requests are sent (#6056).
     */
    @Test
    fun settingsFindARunningSessionFarBehindAFinishedItem() =
        withOpenChat {
            timeline.records = listOf(session, turn) + agent.messages(5_000, from = 3) + agent.placeholder(20_000)
            val first = requireNotNull(controller.readAgentSession(agent.sender))
            assertNull("the unnamed item", first.session?.session)
            assertEquals(AGENT_CHECK_PAGES, timeline.olderPages())

            assertEquals("s" to AgentStatus.Working, statusAfter(first))
            assertEquals("s" to true, shownSession())
            val older = timeline.olderPages()
            assertEquals("accepted", setModel("far-session"))
            assertEquals("s" to AgentStatus.Working, statusAfter(first))
            assertEquals(older, timeline.olderPages())
        }

    /**
     * The first read settles a turn known from an earlier page only when it met that turn's session, so one running
     * further back than it looks keeps its Stop. The read that looks everywhere finds it.
     */
    @Test
    fun theFirstReadLeavesATurnItDidNotLookForAlone() =
        withOpenChat {
            val far = agent.turn("far", "other", 2)
            val replaced = agent.turn("replaced", "s", 9_990)
            val newest = agent.turn("newest", "s", 9_995)
            timeline.records =
                listOf(far) + agent.messages(5_000, from = 3) + agent.session("s", 9_985) + replaced + newest
            val shown = listOf(far, replaced).map { requireNotNull(AgentItemReader.input(it)) }
            val known = shown.mapNotNull(AgentItemReader::read)
            controller.agentTimeline.sessionReads.learn(known)

            val first = requireNotNull(controller.readAgentSession(agent.sender))
            assertEquals(newest.messageIdHex, first.turn?.rowId)
            assertEquals("the session it read", listOf(false, true), known.map(first::hasChecked))
            val read = requireNotNull(controller.readAgentSessionAndTurn(agent.sender, first, serial = 1L))
            assertEquals(listOf(far, newest).map { it.messageIdHex }, read.turns.map { it.rowId })
        }

    /** Without an earlier read, a request for the far running session is checked against the same session. */
    @Test
    fun aRequestFindsItsRunningSessionFarBehindAFinishedItem() =
        withOpenChat {
            val placeholder = agent.placeholder(20_000)
            timeline.records = listOf(session, turn) + agent.messages(5_000, from = 3) + placeholder
            assertNull("no session to set", setModel("placeholder", placeholder))
            assertEquals("accepted", setModel("far-session"))
        }

    /** A reader that leaves during the long search ends it at that page, and the next one goes on from there. */
    @Test
    fun aCancelledSearchStopsAtItsPageAndIsContinued() =
        withOpenChat {
            timeline.records = listOf(session, turn) + agent.messages(5_000, from = 3) + agent.placeholder(20_000)
            val first = requireNotNull(controller.readAgentSession(agent.sender))
            coroutineScope {
                val reading = launch { controller.readAgentSessionAndTurn(agent.sender, first, serial = 1L) }
                timeline.afterRead = { if (timeline.olderPages() == AGENT_CHECK_PAGES + 5) reading.cancel() }
                reading.join()
                assertTrue(reading.isCancelled)
            }
            timeline.afterRead = {}
            assertEquals("no page after the cancelled one", AGENT_CHECK_PAGES + 5, timeline.olderPages())
            assertEquals("s" to AgentStatus.Working, statusAfter(first))
            assertEquals("no page is read twice", 25, timeline.olderPages())
        }

    /**
     * The settings pair the running session with its own turn, so a newer session that finished with its turn does not
     * make the agent read Idle. Once that turn ends, a running turn whose session has no row keeps its Stop (#6056).
     */
    @Test
    fun aNewerFinishedSessionsTurnDoesNotHideTheRunningOne() =
        withOpenChat {
            val finished = listOf(agent.session("s2", 300).finished(), agent.turn("t2", "s2", 301).finished())
            timeline.records = listOf(session, turn) + finished
            val first = requireNotNull(controller.readAgentSession(agent.sender))
            assertEquals("the opening read", turn.messageIdHex, first.turn?.rowId)
            assertEquals("s" to AgentStatus.Working, statusAfter(first))
            assertEquals("accepted", stop("running"))

            val other = agent.turn("t3", "s3", 302)
            timeline.records = listOf(session, turn.finished()) + finished + other
            val next = requireNotNull(controller.readAgentSessionAndTurn(agent.sender, first, serial = 2L))
            assertEquals("s" to other.messageIdHex, next.session?.session to next.turn?.rowId)
        }

    /**
     * The settings show a session that has no turn yet with the turn before it. The opening read looks no further back,
     * and the next one only a few pages, for a turn that another session still works on.
     */
    @Test
    fun aNewSessionWithoutATurnReadsFewOlderPages() =
        withOpenChat {
            val ended = agent.turn("t0", "s0", 20_001).finished()
            timeline.records +=
                listOf(agent.session("s0", 20_000).finished(), ended, agent.session("new", 20_002))
            val first = requireNotNull(controller.readAgentSession(agent.sender))
            assertEquals(0, timeline.olderPages())
            repeat(2) {
                val read = requireNotNull(controller.readAgentSessionAndTurn(agent.sender, first, serial = 1L))
                assertEquals("new" to ended.messageIdHex, read.session?.session to read.turn?.rowId)
                assertEquals(AGENT_CHECK_PAGES, timeline.olderPages())
            }
        }

    /**
     * Reading a known turn again pages through the messages of its second. When the message it pages on from has left
     * the history, both settings reads start over and find the turn, no further back than its session's row (#6056).
     */
    @Test
    fun aCursorLostWhileTheTurnIsReadAgainStartsOver() =
        withOpenChat {
            val earlier = agent.messages(1_000, from = 10_000).map { it.copy(timelineAt = 0uL) }
            val sameSecond = agent.messages(450, from = 3).map { it.copy(timelineAt = turn.timelineAt) }
            timeline.records = earlier + session + turn + sameSecond + agent.messages(300, from = 600)
            val first = requireNotNull(controller.readAgentSession(agent.sender))
            assertEquals(turn.messageIdHex, first.turn?.rowId)
            val older = timeline.olderPages()

            timeline.afterRead = {
                val query = timeline.queries.last()
                if (query.since == turn.timelineAt && query.beforeMessageId == null) {
                    val page = timeline.records.filter { it.timelineAt == turn.timelineAt }.takeLast(200)
                    timeline.records -= page.first()
                }
            }
            val read = requireNotNull(controller.readAgentSessionAndTurn(agent.sender, first, serial = 1L))
            assertEquals("the turn was read", turn.messageIdHex to 1L, read.turn?.rowId to read.serial)
            assertEquals("back to the session's row once more", 2 * older, timeline.olderPages())

            val opening = requireNotNull(controller.readAgentSession(agent.sender))
            assertEquals("s" to turn.messageIdHex, opening.session?.session to opening.turn?.rowId)
            assertEquals("and once more", 3 * older, timeline.olderPages())
            assertEquals("each read lost one message", 1_750, timeline.records.size)
        }

    /**
     * A Stop that met a turn without a row before looks for it afresh, so the replacement refuses the old Stop as soon
     * as MDK stores it, more than a page back and unannounced (#6076).
     */
    @Test
    fun aReplacementStoredAfterAnEarlierStopRefusesTheNextOne() =
        withOpenChat {
            timeline.records = listOf(session, turn) + List(300) { agent.output("t2", "s", 100 + it) }
            repeat(3) { assertEquals("no other turn is stored", "accepted", stop("before-$it")) }

            timeline.put(agent.turn("t2", "s", 99), index = 2)
            assertNull("the turn was replaced", stop("replaced"))
        }

    /**
     * When the agent's newest messages belong to a turn without a row, and a bounded read cannot tell whether one is
     * stored, Stop is refused and can be pressed again. It passes once they belong to the shown turn. The session's
     * settings do not depend on the turn.
     */
    @Test
    fun stopIsRefusedWhileTheNewestTurnCannotBeSettled() =
        withOpenChat {
            assertEquals("accepted", stop("known"))
            timeline.records += agent.output("t2", "s", 20_000)
            repeat(2) {
                timeline.queries.clear()
                assertNull("the newest messages belong to another turn", stop("unsettled-$it"))
                assertTrue("the read is bounded", timeline.queries.size <= AGENT_CHECK_PAGES + 2)
            }
            assertEquals("accepted", setModel("same-session"))

            timeline.records += List(200) { agent.output("t", "s", 20_001 + it) }
            assertEquals("accepted", stop("settled"))
        }

    /**
     * With two agents working, each Stop names only its own agent and turn, and one agent's turn ending leaves the
     * other's Stop working (#6533).
     */
    @Test
    fun twoWorkingAgentsAreStoppedSeparately() =
        runTest {
            val agents = listOf(AgentHistoryRows(), AgentHistoryRows("b2".repeat(32)))
            val (first, second) = agents.map { it.turn("t", "s", 2) }
            val timeline = FakeAgentTimeline()
            timeline.records = agents.map { it.session("s", 1) } + first + second
            val published = mutableListOf<List<List<String>>>()
            val app =
                scriptedMediaSendAppState(
                    StandardTestDispatcher(testScheduler),
                    stopNative(timeline::read, published),
                )
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            val chat = OpenChat(timeline, controller)
            try {
                controller.retryMembers()
                assertEquals("accepted", chat.stop("second", second))
                assertEquals(listOf(listOf("p", second.sender)), published.single().filter { it.first() == "p" })
                assertEquals(listOf(listOf("e", second.messageIdHex)), published.single().filter { it.first() == "e" })

                timeline.put(second.finished())
                assertNull("the second agent's turn ended", chat.stop("second-again", second))
                assertEquals("accepted", chat.stop("first", first))
                assertEquals(listOf(listOf("p", first.sender)), published.last().filter { it.first() == "p" })
                assertEquals(listOf(listOf("e", first.messageIdHex)), published.last().filter { it.first() == "e" })
                assertEquals(2, published.size)
            } finally {
                controller.onCleared()
            }
        }

    /** Runs [block] in an open chat whose agent sent 10,000 messages since the turn it is still working on. */
    private fun withOpenChat(block: suspend OpenChat.() -> Unit) =
        runTest {
            val timeline = FakeAgentTimeline()
            val published = mutableListOf<List<List<String>>>()
            val native = stopNative(timeline::read, published)
            val app = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native)
            val controller = fileBackedController(app) { _, _ -> error("unused") }
            val chat = OpenChat(timeline, controller, published)
            timeline.records = listOf(chat.session, chat.turn) + chat.agent.messages(10_000, from = 3)
            try {
                controller.retryMembers()
                chat.history.streamOpened()
                chat.block()
            } finally {
                chat.history.streamClosed()
                controller.onCleared()
            }
        }

    /** An open chat with one working agent, and the controls a person would press in it. */
    private class OpenChat(
        val timeline: FakeAgentTimeline,
        val controller: ConversationController,
        val published: List<List<List<String>>> = emptyList(),
    ) {
        val agent = AgentHistoryRows()
        val session = agent.session("s", 1)
        val turn = agent.turn("t", "s", 2)
        val history =
            controller.appState.retainedConversationStates
                .agentHistory(controller.boundAccountRef, controller.group.groupIdHex)

        /** Has MDK store [row] and tell of it. */
        fun update(row: TimelineMessageRecordFfi) {
            timeline.put(row)
            val change = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.AGENT_ITEM, row)
            history.changed(agentProjectionEvent(controller.group.groupIdHex, change))
        }

        /** Presses the Stop of [target], the chat's turn by default, and returns the request, or null when refused. */
        suspend fun stop(
            token: String,
            target: TimelineMessageRecordFfi = turn,
        ): String? = send(target, AgentRequest.Interrupt(words = "Stop"), token)

        /** Picks a model in [target]'s settings and returns the sent request, or null when it was refused. */
        suspend fun setModel(
            token: String,
            target: TimelineMessageRecordFfi = session,
        ): String? {
            val request = AgentRequest.Set("model", "gpt-5.3-codex", "Model")
            return send(target, request, token)
        }

        /** The session the agent settings show, and whether they offer its requests, such as New session. */
        suspend fun shownSession(): Pair<String?, Boolean> {
            val first = requireNotNull(controller.readAgentSession(agent.sender))
            val read = requireNotNull(controller.readAgentSessionAndTurn(agent.sender, first, serial = 1L))
            assertEquals("both reads agree", first.session?.rowId, read.session?.rowId)
            val overview = agentOverviews(listOfNotNull(read.session), emptyList(), viewerPubkeyHex = null).single()
            return overview.session.session to overview.sessionCanSend
        }

        /** The session and status the agent settings show once the read after [first] lands, with no loaded items. */
        suspend fun statusAfter(first: AgentSelectorRead): Pair<String?, AgentStatus> {
            val read = requireNotNull(controller.readAgentSessionAndTurn(agent.sender, first, serial = 1L))
            val turns = mergeAgentTurns(emptyList(), mapOf(agent.sender to read))
            val overview = agentOverviews(listOfNotNull(read.session), emptyList(), null, turns).single()
            return overview.session.session to overview.status
        }

        /** Presses the session's New session and returns the sent request, or null when it was refused. */
        suspend fun newSession(token: String): String? = send(session, AgentRequest.NewSession("New session"), token)

        /** Invokes an own action on [target] and returns the sent request, or null when it was refused. */
        suspend fun ownAction(
            token: String,
            target: TimelineMessageRecordFfi = session,
        ): String? = send(target, AgentRequest.Own("compact", "Compact"), token)

        /** Sends [request] for the item shown from [row]. */
        private suspend fun send(
            row: TimelineMessageRecordFfi,
            request: AgentRequest,
            token: String,
        ): String? {
            val shown = requireNotNull(AgentItemReader.read(requireNotNull(AgentItemReader.input(row))))
            return controller.sendAgentRequest(shown, request, token)?.eventId
        }
    }

    /** A native chat whose agent has [rows], keeping the tags of each published request in [published]. */
    private fun stopNative(
        agent: String,
        published: MutableList<List<List<String>>>,
        rows: () -> List<TimelineMessageRecordFfi>,
    ) = stopNative(
        { query ->
            assertEquals(agent, query.sender)
            TimelinePageFfi(rows(), false, false)
        },
        published,
    )

    /** A native chat answering timeline reads with [read], keeping each published request's tags in [published]. */
    private fun stopNative(
        read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
        published: MutableList<List<List<String>>>,
    ): MarmotInterface {
        val boundary =
            nativeBoundary { name, _ ->
                when (name) {
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "messages" -> emptyList<AppMessageRecordFfi>()
                    else -> error("Unexpected call $name")
                }
            }
        return object : MarmotInterface by boundary {
            /** Answers here because the boundary's proxy would wrap a native failure in an undeclared exception. */
            override fun timelineMessages(
                accountRef: String,
                query: TimelineMessageQueryFfi,
            ): TimelinePageFfi = read(query)

            override suspend fun sendCustomEventWithClientToken(
                accountRef: String,
                groupIdHex: String,
                kind: ULong,
                tags: List<List<String>>,
                content: String,
                clientToken: String,
            ): LocalSendAcceptanceFfi {
                published += tags
                return LocalSendAcceptanceFfi(clientToken, "accepted")
            }
        }
    }
}
