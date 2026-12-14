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

    /** A held agent between turns keeps the front while another agent works, so a short pause does not swap the marks. */
    @Test
    fun heldIdleAgentKeepsTheFrontDuringAPause() {
        val working = codex.copy(status = AgentStatus.Working)
        val face = agentButtonFace(listOf(working, claude), held = claude.pubkeyHex)
        assertEquals(claude, face.shown)
        assertEquals(listOf(working), face.alsoWorking)
        assertEquals(working, face.behind)
    }

    /** The targeted agent comes to the front once it works, so its ring stays visible over a held agent. */
    @Test
    fun workingTargetTakesTheFrontFromAHeldAgent() {
        val held = codex.copy(status = AgentStatus.Working)
        val targeted = claude.copy(status = AgentStatus.Working, targeted = true)
        val face = agentButtonFace(listOf(held, targeted), held = held.pubkeyHex, heldBehind = targeted.pubkeyHex)
        assertEquals(targeted, face.shown)
        assertEquals(held, face.behind)
    }

    /** The mark behind stays through its agent's pause, but is not announced as working. */
    @Test
    fun heldBehindMarkStaysDuringAPause() {
        val front = codex.copy(status = AgentStatus.Working)
        val face = agentButtonFace(listOf(front, claude), held = front.pubkeyHex, heldBehind = claude.pubkeyHex)
        assertEquals(front, face.shown)
        assertEquals(claude, face.behind)
        assertEquals(emptyList<AgentSelectorEntry>(), face.alsoWorking)
    }

    /** When the front's hold ends while the agent behind it pauses, that agent moves to the front instead of the shared mark. */
    @Test
    fun heldBehindAgentTakesTheFrontWhenTheFrontHoldEnds() {
        val face = agentButtonFace(listOf(codex, claude), heldBehind = claude.pubkeyHex)
        assertEquals(claude, face.shown)
        assertNull(face.behind)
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
