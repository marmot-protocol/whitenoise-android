package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The header names a chat after the most recently started agent session that has a title. */
class AgentSessionChatTitleTest {
    @Test
    fun newestSessionWithATitleWins() {
        val sessions =
            listOf(session("Old plan", at = 10uL), session("Fix login", at = 30uL), session("Mid", at = 20uL))
        assertEquals("Fix login", newestAgentSessionTitle(sessions))
    }

    /** A newer session without a title, or with a blank one, leaves the older title in place. */
    @Test
    fun untitledAndBlankSessionsAreSkipped() {
        val sessions = listOf(session("Release notes", at = 10uL), session(null, at = 40uL), session("  ", at = 50uL))
        assertEquals("Release notes", newestAgentSessionTitle(sessions))
    }

    /** No session, or none with a title, keeps the chat's own name. */
    @Test
    fun noTitleGivesNull() {
        assertNull(newestAgentSessionTitle(emptyList()))
        assertNull(newestAgentSessionTitle(listOf(session(null, at = 1uL))))
    }

    /** An item that is not a session never names the chat. */
    @Test
    fun otherItemsAreIgnored() {
        val other = session("Not a session", at = 99uL).copy(body = AgentItemBody.Unknown("turn"))
        assertEquals("Session", newestAgentSessionTitle(listOf(other, session("Session", at = 1uL))))
    }

    private fun session(
        title: String?,
        at: ULong,
    ) = AgentItem(
        rowId = "row-$at",
        agentPubkeyHex = "aa".repeat(32),
        version = 1,
        state = AgentItemState.Running,
        title = "",
        text = "",
        itemId = "item-$at",
        session = "session-$at",
        turn = null,
        body = AgentItemBody.Session(settings = emptyList(), title = title),
        timelineAt = at,
    )
}
