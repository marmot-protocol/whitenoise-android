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
        target.toggle(AGENT, "npub1agent")
        assertTrue(target.targets(AGENT.uppercase()))
        target.toggle(OTHER, "npub1other")
        assertEquals(TargetAgent(OTHER, "npub1other"), target.agent)
        assertFalse(target.targets(AGENT))
        target.toggle(OTHER, "npub1other")
        assertNull(target.agent)
    }

    /** An agent without a usable npub cannot be picked, since no mention could be written for it. */
    @Test
    fun blankNpubIsNotPicked() {
        val target = AgentMessageTarget()
        target.toggle(AGENT, "")
        assertNull(target.agent)
    }

    /** A history jump where only B posted keeps A in the menu, so a picked A can still be seen and cleared. */
    @Test
    fun historyJumpKeepsEarlierAgentsKnown() {
        val target = AgentMessageTarget()
        target.toggle(AGENT, "npub1agent")
        val seen = seenAgents(seenAgents(emptyList(), listOf(AGENT, OTHER)), listOf(OTHER))
        assertEquals(listOf(AGENT, OTHER), seen)
        assertTrue(seen.any { target.targets(it) })
    }

    /** Restoring an initial target keeps it active across changes and notifies on toggle, switch and clear. */
    @Test
    fun persistsChangesAndRestoresInitialTarget() {
        val changes = mutableListOf<TargetAgent?>()
        val initial = TargetAgent(AGENT, "npub1agent")
        val target = AgentMessageTarget(initial = initial, onChange = changes::add)
        assertEquals(initial, target.agent)
        assertTrue(changes.isEmpty())

        target.toggle(OTHER, "npub1other")
        target.toggle(OTHER, "npub1other")
        target.clear() // already null: no duplicate write
        assertEquals(listOf(TargetAgent(OTHER, "npub1other"), null), changes)

        target.restore(initial)
        assertEquals(initial, target.agent)
        target.reset()
        assertNull(target.agent)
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
