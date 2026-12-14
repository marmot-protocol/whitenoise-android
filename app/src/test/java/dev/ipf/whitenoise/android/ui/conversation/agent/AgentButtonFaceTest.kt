package dev.ipf.whitenoise.android.ui.conversation.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which agent the collapsed agent button shows, and which other working agents peek out behind it. */
class AgentButtonFaceTest {
    private val codex = entry("codex", AgentStatus.Idle)
    private val claude = entry("claude", AgentStatus.Idle)
    private val gemini = entry("gemini", AgentStatus.Idle)

    /** A lone agent always shows its own mark, working or not. */
    @Test
    fun loneAgentIsShown() {
        val face = agentButtonFace(listOf(codex))
        assertEquals(codex, face.shown)
        assertEquals(emptyList<AgentSelectorEntry>(), face.alsoWorking)
    }

    /** Several idle agents with no target share the neutral mark. */
    @Test
    fun idleUntargetedAgentsShareTheNeutralMark() {
        val face = agentButtonFace(listOf(codex, claude, gemini))
        assertNull(face.shown)
        assertNull(face.target)
    }

    /** The working agent is named on the button even while the viewer's messages mention another agent. */
    @Test
    fun workingAgentIsShownOverTheTarget() {
        val working = claude.copy(status = AgentStatus.Working)
        val targeted = codex.copy(targeted = true)
        val face = agentButtonFace(listOf(targeted, working, gemini))
        assertEquals(working, face.shown)
        assertEquals(targeted, face.target)
    }

    /** With nobody working the target is shown. */
    @Test
    fun targetIsShownWhenNobodyWorks() {
        val targeted = claude.copy(targeted = true)
        assertEquals(targeted, agentButtonFace(listOf(codex, targeted, gemini)).shown)
    }

    /** Of several working agents the targeted one comes first, and the rest are listed as also working. */
    @Test
    fun targetedWorkerLeadsOtherWorkers() {
        val first = codex.copy(status = AgentStatus.Working)
        val second = claude.copy(status = AgentStatus.Working, targeted = true)
        val face = agentButtonFace(listOf(first, second, gemini))
        assertEquals(second, face.shown)
        assertEquals(listOf(first), face.alsoWorking)
    }

    /** The agent the button already shows stays while it works, so a second agent starting does not swap the face. */
    @Test
    fun heldWorkerStaysWhileItWorks() {
        val first = codex.copy(status = AgentStatus.Working)
        val second = claude.copy(status = AgentStatus.Working)
        val face = agentButtonFace(listOf(first, second), held = second.pubkeyHex)
        assertEquals(second, face.shown)
        assertEquals(listOf(first), face.alsoWorking)
    }

    /** Right after its turn ends the held agent stays for a moment instead of falling back to the neutral mark. */
    @Test
    fun heldAgentStaysBrieflyAfterItsTurn() {
        assertEquals(claude, agentButtonFace(listOf(codex, claude), held = claude.pubkeyHex).shown)
    }

    /** A held agent that has stopped yields to one that is working now. */
    @Test
    fun heldIdleAgentYieldsToAWorker() {
        val working = codex.copy(status = AgentStatus.Working)
        assertEquals(working, agentButtonFace(listOf(working, claude), held = claude.pubkeyHex).shown)
    }

    /** A held agent that left the chat is dropped. */
    @Test
    fun heldAgentThatLeftIsDropped() {
        assertNull(agentButtonFace(listOf(codex, claude), held = gemini.pubkeyHex).shown)
    }

    private fun entry(
        name: String,
        status: AgentStatus,
    ) = AgentSelectorEntry(
        pubkeyHex = name.padEnd(64, '0'),
        name = name,
        pictureUrl = null,
        status = status,
        lab = null,
        settings = emptyList(),
    )
}
