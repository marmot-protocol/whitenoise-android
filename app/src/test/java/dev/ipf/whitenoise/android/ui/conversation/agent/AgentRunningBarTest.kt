package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentQuestionOption
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the running bar surfaces, and that a secret answer is never echoed into history text. */
class AgentRunningBarTest {
    @Test
    fun waitingItemsKeepOnlyWaitingApprovalsAndQuestionsInOrder() {
        val items =
            listOf(
                item("a1", AgentItemState.Waiting, AgentItemBody.Approval(emptyList(), null)),
                item("a2", AgentItemState.Done, AgentItemBody.Approval(emptyList(), "ok")),
                item("t1", AgentItemState.Waiting, AgentItemBody.Turn(durationMs = null)),
                item("q1", AgentItemState.Waiting, AgentItemBody.Question(false, emptyList(), null)),
            )
        assertEquals(listOf("a1", "q1"), agentWaitingItems(items).map { it.rowId })
    }

    /** Each agent offers only its latest open turn, newest first, and none without send rights. */
    @Test
    fun severalAgentsEachKeepTheirOpenTurnNewestFirst() {
        val items =
            listOf(
                item("t1", AgentItemState.Running, AgentItemBody.Turn(null), agent = "c0de"),
                item("t2", AgentItemState.Running, AgentItemBody.Turn(null), agent = "c1a0"),
                item("t3", AgentItemState.Done, AgentItemBody.Turn(null), agent = "c0de"),
            )
        assertEquals(listOf("t2"), composerStopTurns(items, canSendControls = true).map { it.rowId })
        assertTrue(composerStopTurns(items, canSendControls = false).isEmpty())
        val both = items.take(2)
        assertEquals(listOf("t2", "t1"), composerStopTurns(both, canSendControls = true).map { it.rowId })
    }

    /** The plain answer summary leaves out secret answers and answers to unknown questions. */
    @Test
    fun answerSummaryNeverRepeatsASecretOrUnknownAnswer() {
        val plain = question("p", secret = false)
        val secret = question("s", secret = true)
        val answers =
            listOf(
                AgentQuestionAnswer("p", listOf("o1"), "typed"),
                AgentQuestionAnswer("s", emptyList(), "hunter2"),
                AgentQuestionAnswer("gone", emptyList(), "mystery"),
            )
        assertEquals("One, typed", agentAnswerSummary(listOf(plain, secret), answers))
        assertEquals("", agentAnswerSummary(listOf(secret), answers.drop(1)))
    }

    /** The session's approve and prompt rights decide which requests wait for the viewer. */
    @Test
    fun waitingForViewerHonoursTheAgentsRights() {
        val items =
            listOf(
                item("a1", AgentItemState.Waiting, AgentItemBody.Approval(emptyList(), null)),
                item("q1", AgentItemState.Waiting, AgentItemBody.Question(false, emptyList(), null)),
            )

        fun session(rights: AgentSessionRights?): AgentItem {
            val body = AgentItemBody.Session(settings = emptyList(), rights = rights)
            return item("s1", AgentItemState.Running, body)
        }

        val approveOnly = AgentSessionRights(AgentRightHolders.Members(listOf("other")), AgentRightHolders.Everyone)
        val nobody = AgentSessionRights(AgentRightHolders.Members(emptyList()), AgentRightHolders.Members(emptyList()))

        fun waiting(
            sessions: List<AgentItem>,
            viewer: String = "me",
        ) = agentWaitingForViewer(items, emptyList(), sessions, viewer) { true }.map { it.rowId }

        assertEquals(listOf("a1", "q1"), waiting(listOf(session(null))))
        assertEquals(listOf("a1"), waiting(listOf(session(approveOnly))))
        assertEquals(emptyList<String>(), waiting(listOf(session(nobody)), viewer = "ME"))
        // No session read (none published, or the read failed) states no rights, so nothing waits for the viewer.
        assertEquals(emptyList<String>(), waiting(emptyList()))
    }

    /** The newest session's highest version supplies rights, even while a read still names an older session. */
    @Test
    fun waitingForViewerUsesTheNewestSessionAndItsLatestVersion() {
        val items = listOf(item("a1", AgentItemState.Waiting, AgentItemBody.Approval(emptyList(), null)))
        val nobody = AgentSessionRights(AgentRightHolders.Members(emptyList()), AgentRightHolders.Members(emptyList()))

        fun session(
            id: String,
            version: Long,
            rights: AgentSessionRights?,
            timelineAt: ULong = 1uL,
        ): AgentItem {
            val body = AgentItemBody.Session(settings = emptyList(), rights = rights)
            return item(id, AgentItemState.Running, body).copy(version = version, timelineAt = timelineAt)
        }

        fun waiting(sessions: List<AgentItem>): List<String> {
            val loaded = sessions.dropLast(1)
            return agentWaitingForViewer(items, loaded, sessions.takeLast(1), "me") { true }.map { it.rowId }
        }

        // The loaded row is version 2 and revokes the viewer; the read still returns version 1.
        assertEquals(emptyList<String>(), waiting(listOf(session("s1", 2, nobody), session("s1", 1, null))))
        assertEquals(listOf("a1"), waiting(listOf(session("s1", 1, nobody), session("s1", 2, null))))
        // A newer session from the read replaces an older loaded session even with a lower version.
        assertEquals(listOf("a1"), waiting(listOf(session("s1", 5, nobody), session("s2", 1, null, 2uL))))
        // A newer loaded session also wins when the read still names the previous session.
        assertEquals(emptyList<String>(), waiting(listOf(session("s1", 1, nobody, 2uL), session("s2", 5, null))))
        // For sessions at the same time, MDK orders by row ID.
        assertEquals(emptyList<String>(), waiting(listOf(session("s2", 1, nobody), session("s1", 5, null))))
        // A later epoch wins although its clock ran behind.
        val before = session("s2", 1, nobody, 9uL).copy(sourceEpoch = 1uL)
        assertEquals(listOf("a1"), waiting(listOf(before, session("s1", 1, null, 4uL).copy(sourceEpoch = 2uL))))
        // Loaded rows keep their places: a session from before the chat's upgrade stays earlier despite its epoch.
        val upgraded = session("s1", 1, null, 10uL).copy(sourceEpoch = 0uL)
        assertEquals(listOf("a1"), waiting(listOf(before, upgraded, upgraded)))
    }

    /** Review skips questions the card would refuse: secret ones and ones answered by message. */
    @Test
    fun waitingForViewerSkipsQuestionsTheCardCannotAnswer() {
        val secret = AgentItemBody.Question(false, listOf(question("s", secret = true)), null)
        val byMessage = AgentItemBody.Question(true, listOf(question("m", secret = false)), null)
        val plain = AgentItemBody.Question(false, listOf(question("p", secret = false)), null)
        val items =
            listOf(
                item("q-secret", AgentItemState.Waiting, secret),
                item("q-message", AgentItemState.Waiting, byMessage),
                item("q-plain", AgentItemState.Waiting, plain),
            )
        val session = item("s1", AgentItemState.Running, AgentItemBody.Session(settings = emptyList(), rights = null))
        val asked = mutableListOf<String>()
        val refused =
            agentWaitingForViewer(items, emptyList(), listOf(session), "me") { agent ->
                asked += agent
                false
            }
        assertEquals("the oldest answerable request is first", listOf("q-plain"), refused.map { it.rowId })
        assertEquals("the asking agent is the one checked", listOf("c0de"), asked)
        val allowed = agentWaitingForViewer(items, emptyList(), listOf(session), "me") { true }
        assertEquals(listOf("q-secret", "q-plain"), allowed.map { it.rowId })
    }

    /** Secret answers need a verified roster of exactly the viewer and the asking agent. */
    @Test
    fun secretAnswersNeedTheAskingAgentAndExactlyTwoMembers() {
        val me = AppGroupMemberRecordFfi("me", null, true)
        val agent = AppGroupMemberRecordFfi("c0de", null, false)
        val other = AppGroupMemberRecordFfi("bob", null, false)
        assertFalse(secretAnswersAllowed(false, listOf(me, agent), "c0de"))
        assertTrue(secretAnswersAllowed(true, listOf(me, agent), "C0DE"))
        assertFalse("two humans, the agent removed", secretAnswersAllowed(true, listOf(me, other), "c0de"))
        assertFalse(secretAnswersAllowed(true, listOf(me, agent, other), "c0de"))
    }

    /** A secret answer checks the roster when it is sent and reports MDK's admission. */
    @Test
    fun secretCheckedSendReadsTheRosterAsTheAnswerLeaves() {
        val body = AgentItemBody.Question(false, listOf(question("q", secret = true)), null)
        val item = item("q1", AgentItemState.Waiting, body)
        val answers = listOf(AgentQuestionAnswer("q", emptyList(), "hunter2"))
        val secret = AgentRequest.Questions(answers, "Answered", secret = true)
        val sent = mutableListOf<AgentRequest>()
        val asked = mutableListOf<String>()
        var qualifies = true
        val rosterAllows = { agent: String ->
            asked += agent
            qualifies
        }
        var admits = true
        val send =
            secretCheckedSend(item, rosterAllows) { request, onAdmitted ->
                sent += request
                onAdmitted(admits)
            }
        val admitted = mutableListOf<Boolean>()

        assertTrue(send(secret) { admitted += it })
        assertEquals(listOf(secret), sent)
        assertEquals("the asking agent is the one checked", listOf("c0de"), asked)

        admits = false
        assertTrue(send(secret) { admitted += it })
        assertEquals("a refusal after the tap reaches the card", listOf(true, false), admitted)
        sent.removeAt(sent.lastIndex)

        qualifies = false
        assertFalse("a member change after the card drew refuses the send", send(secret) { admitted += it })
        assertEquals("nothing more went out", listOf(secret), sent)
        assertEquals("a send that never started reports nothing", 2, admitted.size)

        val plain = AgentRequest.Questions(answers, "hunter2")
        assertTrue("an ordinary answer does not need the roster", send(plain) {})
        assertEquals(listOf(secret, plain), sent)
        assertEquals(3, asked.size)
    }

    /** A question [id] with one option, secret when [secret] is set. */
    private fun question(
        id: String,
        secret: Boolean,
    ) = AgentQuestion(
        id = id,
        header = null,
        text = "Q $id",
        options = listOf(AgentQuestionOption("o1", "One", null)),
        multiple = false,
        allowText = true,
        secret = secret,
    )

    /** An item from [agent] in [state] with [body]. */
    private fun item(
        rowId: String,
        state: AgentItemState,
        body: AgentItemBody,
        agent: String = "c0de",
    ) = AgentItem(
        rowId = rowId,
        agentPubkeyHex = agent,
        version = 1,
        state = state,
        title = "",
        text = "",
        itemId = rowId,
        session = "s",
        turn = rowId,
        body = body,
    )
}
