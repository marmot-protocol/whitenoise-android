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
        assertEquals(listOf("a1", "q1"), agentWaitingForViewer(items, listOf(session(null)), "me").map { it.rowId })
        assertEquals(listOf("a1"), agentWaitingForViewer(items, listOf(session(approveOnly)), "me").map { it.rowId })
        assertEquals(emptyList<AgentItem>(), agentWaitingForViewer(items, listOf(session(nobody)), "ME"))
        // No session read (none published, or the read failed) states no rights, so nothing waits for the viewer.
        assertEquals(emptyList<AgentItem>(), agentWaitingForViewer(items, emptyList(), "me"))
    }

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
