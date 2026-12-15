package dev.ipf.whitenoise.android.ui.conversation.agent

import org.junit.Assert.assertEquals
import org.junit.Test

/** Covers the group roster boundary for agent command availability. */
class AgentSessionCommandsTest {
    /** A loaded roster keeps only current members, using case-insensitive public keys. */
    @Test
    fun loadedRosterExcludesDepartedAgents() {
        val agents = linkedSetOf("aabb", "ccdd")
        assertEquals(setOf("ccdd"), availableAgentCommandIds(agents, listOf("CCDD", "eeee")))
        assertEquals(emptySet<String>(), availableAgentCommandIds(agents, emptyList()))
    }

    /** Direct chats and groups still loading members have no roster to filter by. */
    @Test
    fun missingRosterKeepsSeenAgents() {
        val agents = linkedSetOf("aabb", "ccdd")
        assertEquals(agents, availableAgentCommandIds(agents, null))
    }
}
