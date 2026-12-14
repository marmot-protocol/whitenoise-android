package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which agents the empty composer tells the viewer to mention, and when it keeps the usual hint. */
class AgentComposerHintTest {
    /** An agent answers only mentions when it names no choice, mentions, or the connector's default. */
    @Test
    fun mentionsDefaultAndNoChoiceAwaitAMention() {
        val agents = listOf(slot(A, null), slot(B, "mentions"), slot(C, "default"), slot(D, "every_message"))
        assertEquals(listOf(A, B, C), awaiting(agents))
    }

    /** A value this app does not know keeps the usual hint, so a new mode never gets a wrong instruction. */
    @Test
    fun unknownAnswersValueKeepsTheUsualHint() {
        assertEquals(emptyList<String>(), awaiting(listOf(slot(A, "threads_only"))))
    }

    /** An agent still loading has no session to read yet, so it gets no hint. */
    @Test
    fun loadingAgentGetsNoHint() {
        assertEquals(emptyList<String>(), awaiting(listOf(AgentSelectorSlot(A, null, loading = true))))
    }

    /** Replying to the agent's message already reaches it, in any case of its key. */
    @Test
    fun replyToTheAgentDropsItsHint() {
        val agents = listOf(slot(A, "mentions"), slot(B, "mentions"))
        assertEquals(listOf(B), awaiting(agents, replyingTo = A.uppercase()))
    }

    /** An agent the viewer may not prompt is not suggested. */
    @Test
    fun promptRestrictedAgentGetsNoHint() {
        val restricted = AgentSessionRights(AgentRightHolders.Members(listOf(OTHER)), AgentRightHolders.Everyone)
        val allowed = AgentSessionRights(AgentRightHolders.Members(listOf(VIEWER)), AgentRightHolders.Everyone)
        val agents = listOf(slot(A, "mentions", restricted), slot(B, "mentions", allowed))
        assertEquals(listOf(B), awaiting(agents))
    }

    /** An agent that lets nobody prompt it is not suggested either. */
    @Test
    fun agentNobodyMayPromptGetsNoHint() {
        val nobody = AgentSessionRights(AgentRightHolders.Members(emptyList()), AgentRightHolders.Everyone)
        assertEquals(emptyList<String>(), awaiting(listOf(slot(A, "mentions", nobody))))
    }

    /** An agent that left the group is not suggested. */
    @Test
    fun departedAgentGetsNoHint() {
        val agents = listOf(slot(A, "mentions"), slot(B, "mentions"))
        assertEquals(listOf(A), awaiting(agents, departed = setOf(B)))
    }

    /** The agents the viewer would be told to mention, replying to [replyingTo] with [departed] gone from the group. */
    private fun awaiting(
        agents: List<AgentSelectorSlot>,
        replyingTo: String? = null,
        departed: Set<String> = emptySet(),
    ) = agentsAwaitingMention(agents, VIEWER, replyingTo) { it in departed }

    /** A loaded agent slot for [agent] whose session reports [answers] and [rights]. */
    private fun slot(
        agent: String,
        answers: String?,
        rights: AgentSessionRights? = null,
    ): AgentSelectorSlot {
        val settings =
            listOfNotNull(
                AgentSessionSetting("model", "Model", "gpt-5.1"),
                answers?.let { AgentSessionSetting("answers", "Answers", it, listOf("default", "mentions")) },
            )
        val body = AgentItemBody.Session(settings = settings, rights = rights)
        val item =
            AgentItem(
                rowId = "row-$agent",
                agentPubkeyHex = agent,
                version = 1,
                state = AgentItemState.Running,
                title = "",
                text = "",
                itemId = "item-$agent",
                session = "session-1",
                turn = null,
                body = body,
            )
        return AgentSelectorSlot(agent, AgentSelectorAgent(AgentOverview(item, body, AgentStatus.Idle), 1u), false)
    }

    private companion object {
        val A = "a1".repeat(32)
        val B = "b2".repeat(32)
        val C = "c3".repeat(32)
        val D = "d4".repeat(32)
        val VIEWER = "ee".repeat(32)
        val OTHER = "ff".repeat(32)
    }
}
