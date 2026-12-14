package dev.ipf.whitenoise.android.ui.conversation.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which agent the collapsed agent button shows in front and behind. The table is the priority spec: a reordering in
 * [agentButtonFace] has to change a row on purpose.
 */
class AgentButtonFaceTest {
    /** One row: the chat's agents, the held front and rear keys, and the expected front, rear and other workers. */
    private data class Case(
        val name: String,
        val entries: List<AgentSelectorEntry>,
        val held: AgentSelectorEntry? = null,
        val heldBehind: AgentSelectorEntry? = null,
        val shown: AgentSelectorEntry?,
        val behind: AgentSelectorEntry? = null,
        val alsoWorking: List<AgentSelectorEntry> = emptyList(),
    )

    private val codex = entry("codex", AgentLab.OpenAi)
    private val claude = entry("claude", AgentLab.Anthropic)
    private val gemini = entry("gemini", AgentLab.Google)
    private val codexWorking = codex.copy(status = AgentStatus.Working)
    private val claudeWorking = claude.copy(status = AgentStatus.Working)
    private val geminiWorking = gemini.copy(status = AgentStatus.Working)
    private val claudeTargeted = claude.copy(targeted = true)
    private val claudeTargetedWorking = claudeWorking.copy(targeted = true)
    private val geminiTargetedWorking = geminiWorking.copy(targeted = true)

    private val cases =
        listOf(
            Case("a lone agent is shown", listOf(codex), shown = codex),
            Case("idle untargeted agents share the neutral mark", listOf(codex, claude, gemini), shown = null),
            Case(
                "a working agent is shown over an idle target",
                listOf(codex.copy(targeted = true), claudeWorking, gemini),
                shown = claudeWorking,
            ),
            Case(
                "the target is shown when nobody works",
                listOf(codex, claudeTargeted, gemini),
                shown = claudeTargeted,
            ),
            Case(
                "with no hold, a working target leads other workers",
                listOf(codexWorking, claudeTargetedWorking, gemini),
                shown = claudeTargetedWorking,
                behind = codexWorking,
                alsoWorking = listOf(codexWorking),
            ),
            Case(
                "a held worker stays in front while it works",
                listOf(codexWorking, claudeWorking),
                held = claudeWorking,
                shown = claudeWorking,
                behind = codexWorking,
                alsoWorking = listOf(codexWorking),
            ),
            Case(
                "the incumbent stays in front when the target starts, and the target goes behind",
                listOf(codexWorking, claudeTargetedWorking),
                held = codexWorking,
                shown = codexWorking,
                behind = claudeTargetedWorking,
                alsoWorking = listOf(claudeTargetedWorking),
            ),
            Case("a held agent stays briefly after its turn", listOf(codex, claude), held = claude, shown = claude),
            Case(
                "a held agent keeps the front through a pause while another works",
                listOf(codexWorking, claude),
                held = claude,
                shown = claude,
                behind = codexWorking,
                alsoWorking = listOf(codexWorking),
            ),
            Case(
                "the rear mark stays through its agent's pause but is not announced as working",
                listOf(codexWorking, claude),
                held = codexWorking,
                heldBehind = claude,
                shown = codexWorking,
                behind = claude,
            ),
            Case(
                "a held rear agent takes the front when the front hold ends",
                listOf(codex, claude),
                heldBehind = claude,
                shown = claude,
            ),
            Case(
                "a third worker replaces a paused rear mark",
                listOf(codex, claude, geminiWorking),
                held = codex,
                heldBehind = claude,
                shown = codex,
                behind = geminiWorking,
                alsoWorking = listOf(geminiWorking),
            ),
            Case(
                "a working target replaces a held rear mark, so its ring shows",
                listOf(codexWorking, claudeWorking, geminiTargetedWorking),
                held = codexWorking,
                heldBehind = claudeWorking,
                shown = codexWorking,
                behind = geminiTargetedWorking,
                alsoWorking = listOf(claudeWorking, geminiTargetedWorking),
            ),
            Case("a held agent that left the chat is dropped", listOf(codex, claude), held = gemini, shown = null),
        )

    /** Every row of the priority table. */
    @Test
    fun faceFollowsThePriorityTable() {
        cases.forEach { case ->
            val face = agentButtonFace(case.entries, case.held?.pubkeyHex, case.heldBehind?.pubkeyHex)
            assertEquals("${case.name}: front", case.shown, face.shown)
            assertEquals("${case.name}: behind", case.behind, face.behind)
            assertEquals("${case.name}: also working", case.alsoWorking, face.alsoWorking)
        }
    }

    /** Two agents from the same lab drop the shared lab mark for their own avatars, so the button tells them apart. */
    @Test
    fun sameLabAgentsGetTheirOwnMarks() {
        val reviewer = entry("reviewer", AgentLab.Anthropic).copy(status = AgentStatus.Working)
        val face = agentButtonFace(listOf(claudeWorking, reviewer, codex))
        assertFalse(face.showsLabMark(claudeWorking))
        assertFalse(face.showsLabMark(reviewer))
        assertTrue(face.showsLabMark(codex))
    }

    /** Agents from different labs keep their lab marks. */
    @Test
    fun differentLabsKeepTheirMarks() {
        val face = agentButtonFace(listOf(codexWorking, claudeWorking))
        assertTrue(face.showsLabMark(codexWorking))
        assertTrue(face.showsLabMark(claudeWorking))
    }

    /** An idle agent named [name] from [lab], keyed by its padded name. */
    private fun entry(
        name: String,
        lab: AgentLab,
    ) = AgentSelectorEntry(
        pubkeyHex = name.padEnd(64, '0'),
        name = name,
        pictureUrl = null,
        status = AgentStatus.Idle,
        lab = lab,
        settings = emptyList(),
    )
}
