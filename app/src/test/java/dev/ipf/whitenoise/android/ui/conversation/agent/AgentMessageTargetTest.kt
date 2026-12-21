package dev.ipf.whitenoise.android.ui.conversation.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The composer's message target is one agent at a time, picked and cleared from the agent menu. */
class AgentMessageTargetTest {
    /** Picking another agent moves the target to it; picking the targeted agent again clears it. */
    @Test
    fun pickingTogglesAndMovesBetweenAgents() {
        val target = AgentMessageTarget()
        target.toggle(AGENT)
        assertTrue(target.targets(AGENT.uppercase()))
        target.toggle(OTHER)
        assertEquals(OTHER, target.pubkeyHex)
        assertFalse(target.targets(AGENT))
        target.toggle(OTHER)
        assertNull(target.pubkeyHex)
    }

    /** A malformed account key cannot replace a saved agent. */
    @Test
    fun malformedKeyDoesNotChangeTheTarget() {
        val target = AgentMessageTarget(AGENT)
        target.toggle("")
        assertEquals(AGENT, target.pubkeyHex)
    }

    /** A history jump where only B posted keeps A in the menu, so a picked A can still be seen and cleared. */
    @Test
    fun historyJumpKeepsEarlierAgentsKnown() {
        val target = AgentMessageTarget()
        target.toggle(AGENT)
        val seen = seenAgents(seenAgents(emptyList(), listOf(AGENT, OTHER)), listOf(OTHER))
        assertEquals(listOf(AGENT, OTHER), seen)
        assertTrue(seen.any { target.targets(it) })
    }

    /** Restoring an initial target keeps it active across changes and notifies on toggle, switch and clear. */
    @Test
    fun persistsChangesAndRestoresInitialTarget() {
        val changes = mutableListOf<String?>()
        val initial = AGENT
        val target = AgentMessageTarget(initial = initial, onChange = changes::add)
        assertEquals(initial, target.pubkeyHex)
        assertTrue(changes.isEmpty())

        target.toggle(OTHER)
        target.toggle(OTHER)
        target.clear() // already null: no duplicate write
        assertEquals(listOf(OTHER, null), changes)

        target.restore(initial)
        assertEquals(initial, target.pubkeyHex)
        target.restore(null)
        assertNull(target.pubkeyHex)
        assertEquals(2, changes.size)
    }

    /** Departed agents are cleared only once a non-empty group roster has loaded without them. */
    @Test
    fun departedTargetClearsOnlyAfterLoadedRosterExcludesIt() {
        assertFalse(shouldClearDepartedTarget(AGENT, membersLoaded = false, memberIdsHex = listOf(OTHER)))
        assertFalse(shouldClearDepartedTarget(AGENT, membersLoaded = true, memberIdsHex = emptyList()))
        assertFalse(shouldClearDepartedTarget(AGENT, membersLoaded = true, memberIdsHex = listOf(AGENT.uppercase())))
        assertTrue(shouldClearDepartedTarget(AGENT, membersLoaded = true, memberIdsHex = listOf(OTHER)))
        assertFalse(shouldClearDepartedTarget(null, membersLoaded = true, memberIdsHex = listOf(OTHER)))
    }

    private companion object {
        val AGENT = "aa".repeat(32)
        val OTHER = "cc".repeat(32)
    }
}
