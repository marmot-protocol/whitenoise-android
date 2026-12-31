package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemBodyParser
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.AGENT_ID
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.VIEWER_ID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The agent overview read from recorded Codex rows: its session, its status and who may act. */
class AgentOverviewModelTest {
    /** The overview reads the latest session version with its harness, version and approval-gated settings. */
    @Test
    fun overviewReadsTheRecordedSession() {
        val overview = overview(events = Int.MAX_VALUE)

        assertEquals(AGENT_ID, overview.agentPubkeyHex)
        assertEquals("codex", overview.session.harness)
        assertEquals("0.169.0", overview.body.harnessVersion)
        assertEquals(
            "low",
            overview.body.settings
                .single { it.id == "effort" }
                .value,
        )
        assertEquals(
            listOf("approval_policy", "sandbox"),
            overview.body.settings
                .filter { it.approve }
                .map { it.id },
        )
        assertTrue(overview.sessionCanSend)
        assertEquals(AgentStatus.Idle, overview.status)
    }

    /** An open turn reads as Working; its open approval reads as Waiting for you while the viewer may approve. */
    @Test
    fun statusFollowsTheOpenTurnAndApproval() {
        assertEquals(AgentStatus.Working, overview(events = 5).status)
        assertEquals(AgentStatus.WaitingForYou, overview(events = 6).status)
        assertEquals(AgentStatus.Idle, overview(events = 2).status)
    }

    /** An approval only someone else may answer reads as Waiting, not as waiting for the viewer. */
    @Test
    fun approvalForSomeoneElseReadsAsWaiting() {
        val items = pageItems(events = 6)
        val others = AgentSessionRights(prompt = members(VIEWER_ID), approve = members(OTHER_ID))

        assertEquals(AgentStatus.Waiting, agentStatus(items, others, VIEWER_ID))
        assertEquals(AgentStatus.WaitingForYou, agentStatus(items, others, OTHER_ID))
        assertEquals(AgentStatus.Waiting, agentStatus(items, others, viewerPubkeyHex = null))
    }

    /** A question waits for the viewer when the viewer may prompt, whatever the approve right says. */
    @Test
    fun questionUsesThePromptRight() {
        val question = item(AgentItemBody.Question(false, emptyList(), null), AgentItemState.Waiting)
        val rights = AgentSessionRights(prompt = AgentRightHolders.Everyone, approve = members(OTHER_ID))

        assertEquals(AgentStatus.WaitingForYou, agentStatus(listOf(question), rights, VIEWER_ID))
        assertEquals(AgentStatus.Waiting, agentStatus(listOf(question), rights.copy(prompt = members()), VIEWER_ID))
    }

    /** Items from an earlier session no longer count towards the status. */
    @Test
    fun earlierSessionsDoNotCount() {
        val session = sessionItem(events = Int.MAX_VALUE)
        val staleTurn = item(AgentItemBody.Turn(null), AgentItemState.Running).copy(session = "earlier")

        assertEquals(AgentStatus.Idle, agentOverviews(listOf(session), listOf(staleTurn), VIEWER_ID).single().status)
    }

    /** A refusal shows until the agent posts anything after it. */
    @Test
    fun refusalShowsUntilTheAgentMovesOn() {
        val session = sessionItem(events = Int.MAX_VALUE)
        val refusal = item(AgentItemBody.Notice(AgentNoticeKind.Refused, null, "not_allowed"), AgentItemState.Done)
        val later = item(AgentItemBody.Turn(null), AgentItemState.Done)

        assertEquals(refusal, agentOverviews(listOf(session), listOf(refusal), VIEWER_ID).single().refusal)
        assertNull(agentOverviews(listOf(session), listOf(refusal, later), VIEWER_ID).single().refusal)
    }

    /** Settings marked `approve` follow the approve right, the others the prompt right; no rights allow both. */
    @Test
    fun settingsFollowTheRightTheyNeed() {
        val settings = sessionItem(events = Int.MAX_VALUE).body.let { (it as AgentItemBody.Session).settings }
        val model = settings.single { it.id == "model" }
        val sandbox = settings.single { it.id == "sandbox" }
        val promptOnly = AgentSessionRights(prompt = members(VIEWER_ID), approve = members(OTHER_ID))

        assertTrue(promptOnly.allowsChange(model, VIEWER_ID))
        assertFalse(promptOnly.allowsChange(sandbox, VIEWER_ID))
        assertTrue(promptOnly.allowsChange(sandbox, OTHER_ID.uppercase()))
        assertTrue(null.allowsChange(sandbox, VIEWER_ID))
        assertFalse(promptOnly.allowsChange(model, viewerPubkeyHex = null))
    }

    /** Joined and ended sessions keep sessionCanSend false for own actions while rights still govern settings. */
    @Test
    fun joinedAndEndedSessionsGateOwnActionsWithoutBlockingSettingRights() {
        val base = sessionItem(events = Int.MAX_VALUE)
        val joined = base.copy(state = AgentItemState.Done, session = null)
        val ended = base.copy(state = AgentItemState.Done)
        assertFalse(joined.sessionCanSend)
        assertFalse(ended.sessionCanSend)
        val body = joined.body as AgentItemBody.Session
        val model = body.settings.single { it.id == "model" }
        val rights = AgentSessionRights(prompt = members(VIEWER_ID), approve = members(OTHER_ID))
        assertTrue(rights.allowsChange(model, VIEWER_ID))
        assertFalse(rights.allowsChange(model, OTHER_ID))
    }

    /** The holders read compactly: the viewer first as You, others by name, Everyone and No one as words. */
    @Test
    fun rightHoldersNameTheViewerFirst() {
        val alice: (String) -> String = { if (it == OTHER_ID) "Alice" else it }

        val label: (AgentRightHolders) -> String = { holders ->
            rightHoldersLabel(holders, VIEWER_ID, "Everyone", "You", "No one", alice)
        }

        assertEquals("You, Alice", label(members(OTHER_ID, VIEWER_ID.uppercase(), VIEWER_ID)))
        assertEquals("Alice", label(members(OTHER_ID)))
        assertEquals("Everyone", label(AgentRightHolders.Everyone))
        assertEquals("No one", label(members()))
    }

    /** The parser reads the title and both rights, and drops rights in a shape it does not know. */
    @Test
    fun parserReadsTitleAndRights() {
        fun session(rights: String) =
            AgentItemBodyParser.parse(
                JSONObject("""{"type":"session","body":{"title":"Fix the build","settings":[],"rights":$rights}}"""),
            ) as AgentItemBody.Session

        val parsed = session("""{"prompt":"everyone","approve":["$OTHER_ID"]}""")
        assertEquals("Fix the build", parsed.title)
        assertEquals(AgentSessionRights(AgentRightHolders.Everyone, members(OTHER_ID)), parsed.rights)
        assertNull(session("""{"prompt":"someone","approve":"everyone"}""").rights)
        assertNull(session("""{"prompt":"everyone"}""").rights)
        assertNull(session("null").rights)
    }

    /** An open turn read outside the page still makes the agent Working; a session alone lists the agent. */
    @Test
    fun offPageOpenTurnReadsAsWorking() {
        val session = sessionItem(events = Int.MAX_VALUE)
        val turn = item(AgentItemBody.Turn(null), AgentItemState.Running)

        assertEquals(AgentStatus.Idle, agentOverviews(listOf(session), emptyList(), VIEWER_ID).single().status)
        val working = agentOverviews(listOf(session), emptyList(), VIEWER_ID, listOf(turn)).single()
        assertEquals(AgentStatus.Working, working.status)
    }

    /** A turn that disappeared makes no agent Working, from the page or the read, and still follows a refusal. */
    @Test
    fun aDisappearedTurnIsNoWork() {
        val sessions = listOf(sessionItem(events = Int.MAX_VALUE))
        val refusal = item(AgentItemBody.Notice(AgentNoticeKind.Refused, null, "not_allowed"), AgentItemState.Done)
        val turn = item(AgentItemBody.Turn(null), AgentItemState.Running)
        val gone = setOf(turn.rowId)

        val listed = agentOverviews(sessions, listOf(refusal, turn), VIEWER_ID, listOf(turn), gone).single()
        assertEquals(AgentStatus.Idle, listed.status)
        assertNull(listed.refusal)
        val read = agentOverviews(sessions, emptyList(), VIEWER_ID, listOf(turn), gone).single()
        assertEquals(AgentStatus.Idle, read.status)
    }

    /** The page's newer version of the turn row wins over the read one; an older version loses. */
    @Test
    fun newerPageVersionOfTheTurnWins() {
        val session = sessionItem(events = Int.MAX_VALUE)
        val open = item(AgentItemBody.Turn(null), AgentItemState.Running)
        val closed = open.copy(version = open.version + 1, state = AgentItemState.Done)

        val closedOnPage = agentOverviews(listOf(session), listOf(closed), VIEWER_ID, listOf(open)).single()
        assertEquals(AgentStatus.Idle, closedOnPage.status)
        val older = closed.copy(version = open.version - 1)
        val stale = agentOverviews(listOf(session), listOf(open), VIEWER_ID, listOf(older)).single()
        assertEquals(AgentStatus.Working, stale.status)
        assertEquals(listOf(closed), listOf(open).withLatestTurn(closed))
    }

    private fun overview(events: Int): AgentOverview =
        agentOverviews(
            listOf(sessionItem(events)),
            pageItems(events),
            VIEWER_ID,
        ).single()

    private fun pageItems(events: Int): List<AgentItem> {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = events, prompt = "Run greet.py")
        val inputs = agentOverviewInputs(rows.mapNotNull { it.projected }, NOW)
        return agentOverviewItems(inputs, emptySet())
    }

    private fun sessionItem(events: Int): AgentItem = pageItems(events).last { it.body is AgentItemBody.Session }

    private fun item(
        body: AgentItemBody,
        state: AgentItemState,
    ): AgentItem =
        sessionItem(events = Int.MAX_VALUE).copy(
            rowId = "%064x".format(body.hashCode()),
            body = body,
            state = state,
        )

    private fun members(vararg keys: String) = AgentRightHolders.Members(keys.toList())

    private companion object {
        val OTHER_ID = "33".repeat(32)

        /** A clock at the epoch, before any recorded row could expire. */
        const val NOW = 0L
    }

    @Test
    fun sessionTitleNamesTheGroupOnOneLine() {
        assertEquals("Fix the greeting", sessionTitleGroupName("  Fix the\n greeting ", "Agent"))
    }

    @Test
    fun noTitleOrTheSameNameOffersNoRename() {
        assertNull(sessionTitleGroupName(null, "Agent"))
        assertNull(sessionTitleGroupName(" \n ", "Agent"))
        assertNull(sessionTitleGroupName("Fix the greeting", " Fix the greeting "))
    }

    /** Opening Agent details for a specific agent with no session keeps it unavailable instead of picking another. */
    @Test
    fun explicitRequestForMissingAgentStaysUnavailableWithoutFallingBackToAnotherAgent() {
        val agentA = overview(events = Int.MAX_VALUE)
        val agentC =
            agentA.copy(
                session = agentA.session.copy(rowId = "session-c", agentPubkeyHex = "cc".repeat(32)),
            )

        assertEquals(
            AgentOverviewSelection.Unavailable(OTHER_ID),
            resolveAgentOverviewSelection(listOf(agentA), selectedHex = OTHER_ID),
        )
        assertEquals(
            AgentOverviewSelection.Unavailable(OTHER_ID),
            resolveAgentOverviewSelection(listOf(agentA, agentC), selectedHex = OTHER_ID),
        )
        val agentB =
            agentA.copy(
                session = agentA.session.copy(rowId = "session-b", agentPubkeyHex = OTHER_ID),
            )
        assertEquals(
            AgentOverviewSelection.Overview(agentB),
            resolveAgentOverviewSelection(
                listOf(agentA, agentB),
                selectedHex = OTHER_ID.uppercase(),
            ),
        )
    }

    /** Without a choice the overview opens on the first agent, or on one that works while it cannot be read. */
    @Test
    fun theOverviewOpensOnAnAgentItCanStop() {
        val agentA = overview(events = Int.MAX_VALUE)
        val agentB = agentA.copy(session = agentA.session.copy(rowId = "session-b", agentPubkeyHex = OTHER_ID))
        val turn = agentB.session.copy(rowId = "turn-b")

        assertEquals(
            AgentOverviewSelection.Overview(agentA),
            resolveAgentOverviewSelection(listOf(agentA, agentB), selectedHex = null),
        )
        assertEquals(listOf(OTHER_ID), workingWithoutOverview(listOf(turn), listOf(agentA)))
        assertEquals(emptyList<String>(), workingWithoutOverview(listOf(turn), listOf(agentA, agentB)))
        assertEquals(
            AgentOverviewSelection.Unavailable(OTHER_ID),
            resolveAgentOverviewSelection(emptyList(), selectedHex = null, working = listOf(OTHER_ID)),
        )
        assertEquals(null, resolveAgentOverviewSelection(emptyList(), selectedHex = null))
    }

    /**
     * The overview stays on the agent it shows: that agent becomes unavailable once its overview is missing, also when
     * no other agent has one, because another agent's page would put its Stop in the same place.
     */
    @Test
    fun aShownAgentWithoutAnOverviewIsUnavailableInsteadOfFallingBack() {
        val agentA = overview(events = Int.MAX_VALUE)
        val agentB = agentA.copy(session = agentA.session.copy(rowId = "session-b", agentPubkeyHex = OTHER_ID))

        assertEquals(
            AgentOverviewSelection.Overview(agentB),
            resolveAgentOverviewSelection(listOf(agentA, agentB), OTHER_ID),
        )
        assertEquals(
            AgentOverviewSelection.Unavailable(OTHER_ID),
            resolveAgentOverviewSelection(listOf(agentA), OTHER_ID, working = listOf(agentA.agentPubkeyHex)),
        )
        assertEquals(
            AgentOverviewSelection.Unavailable(OTHER_ID),
            resolveAgentOverviewSelection(emptyList(), OTHER_ID),
        )
        assertEquals(
            "a new order keeps the shown agent",
            AgentOverviewSelection.Overview(agentA),
            resolveAgentOverviewSelection(listOf(agentB, agentA), agentA.agentPubkeyHex),
        )
        // Switching agents shows the one the person picked.
        assertEquals(
            AgentOverviewSelection.Overview(agentA),
            resolveAgentOverviewSelection(listOf(agentA), agentA.agentPubkeyHex),
        )
    }
}
