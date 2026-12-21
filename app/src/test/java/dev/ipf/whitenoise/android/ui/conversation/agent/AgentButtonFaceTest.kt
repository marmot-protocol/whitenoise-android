package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.ui.common.avatarPaletteIndex
import dev.ipf.whitenoise.android.ui.theme.AvatarPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
                "the selected agent leads while another works",
                listOf(codex.copy(targeted = true), claudeWorking, gemini),
                shown = codex.copy(targeted = true),
                behind = claudeWorking,
                alsoWorking = listOf(claudeWorking),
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
                "the selected agent leads even when the previous agent still works",
                listOf(codexWorking, claudeTargetedWorking),
                held = codexWorking,
                shown = claudeTargetedWorking,
                behind = codexWorking,
                alsoWorking = listOf(codexWorking),
            ),
            Case("the last worker disappears when idle", listOf(codex, claude), held = claude, shown = null),
            Case(
                "the selected agent leads after a worker finishes",
                listOf(codex, claudeTargeted),
                held = codex,
                shown = claudeTargeted,
            ),
            Case(
                "the remaining worker replaces a finished agent",
                listOf(codexWorking, claude),
                held = claude,
                shown = codexWorking,
            ),
            Case(
                "an idle rear agent disappears",
                listOf(codexWorking, claude),
                held = codexWorking,
                heldBehind = claude,
                shown = codexWorking,
            ),
            Case(
                "a rear worker moves front when the front worker finishes",
                listOf(codex, claudeWorking),
                held = codex,
                heldBehind = claudeWorking,
                shown = claudeWorking,
            ),
            Case(
                "only the remaining worker is shown after the front and rear finish",
                listOf(codex, claude, geminiWorking),
                held = codex,
                heldBehind = claude,
                shown = geminiWorking,
            ),
            Case(
                "the mention takes the front when all three agents work",
                listOf(codexWorking, claudeWorking, geminiTargetedWorking),
                held = codexWorking,
                heldBehind = claudeWorking,
                shown = geminiTargetedWorking,
                behind = claudeWorking,
                alsoWorking = listOf(codexWorking, claudeWorking),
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

    /** Shows the agents the draft addresses while keeping the saved menu choice. */
    @Test
    fun draftRecipientsTakePriorityWithoutChangingTheSavedSelection() {
        val entries = listOf(codexWorking, claudeTargeted, gemini)
        val face =
            agentButtonFace(entries, held = codex.pubkeyHex, mention = ComposerAgentMention(listOf(gemini.pubkeyHex)))
        assertEquals(listOf(gemini), face.targets)
        assertEquals(gemini, face.shown)
        assertEquals(codexWorking, face.behind)
        val both = agentButtonFace(entries, mention = ComposerAgentMention(listOf(gemini.pubkeyHex, codex.pubkeyHex)))
        assertEquals(listOf(gemini, codexWorking), both.targets)
        assertEquals(gemini, both.shown)
        assertEquals(codexWorking, both.behind)
        val none = agentButtonFace(entries, mention = ComposerAgentMention(emptyList()))
        assertTrue(none.targets.isEmpty())
        assertEquals(codexWorking, none.shown)
        assertEquals(listOf(claudeTargeted), agentButtonFace(entries).targets)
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

    /**
     * Two same-lab agents without pictures whose names share a first initial and whose keys pick the same palette
     * color get distinct two-word monograms in front, behind, and when targeted.
     */
    @Test
    fun sameLabSameInitialSameColorPairGetsDistinctMarksInFrontBehindAndWhenTargeted() {
        val code = entry("Claude Code", AgentLab.Anthropic, key = SAME_COLOR_KEY_A).copy(status = AgentStatus.Working)
        val reviewer =
            entry("Claude Reviewer", AgentLab.Anthropic, key = SAME_COLOR_KEY_B).copy(status = AgentStatus.Working)
        val paletteSize = AvatarPalette.colors.size
        assertEquals(
            avatarPaletteIndex(code.pubkeyHex.hashCode(), paletteSize),
            avatarPaletteIndex(reviewer.pubkeyHex.hashCode(), paletteSize),
        )

        val codeInFront = agentButtonFace(listOf(code, reviewer), held = code.pubkeyHex)
        val reviewerInFront = agentButtonFace(listOf(code, reviewer), held = reviewer.pubkeyHex)
        val targetInFront =
            agentButtonFace(
                listOf(
                    code.copy(status = AgentStatus.Idle, targeted = true),
                    reviewer.copy(status = AgentStatus.Idle),
                ),
            )
        val targetWhileAnotherWorks =
            agentButtonFace(listOf(reviewer, code.copy(targeted = true)), held = reviewer.pubkeyHex)

        listOf(codeInFront, reviewerInFront, targetInFront, targetWhileAnotherWorks).forEach { face ->
            assertFalse(face.showsLabMark(code))
            assertFalse(face.showsLabMark(reviewer))
            assertEquals("CC", face.fallbackMark(code)?.monogram)
            assertEquals("CR", face.fallbackMark(reviewer)?.monogram)
            assertNotEquals(face.fallbackMark(code)?.monogram, face.fallbackMark(reviewer)?.monogram)
        }
        assertEquals(code, codeInFront.shown)
        assertEquals(reviewer, codeInFront.behind)
        assertEquals(reviewer, reviewerInFront.shown)
        assertEquals(code, reviewerInFront.behind)
        assertEquals(listOf(code.pubkeyHex), targetInFront.targets.map { it.pubkeyHex })
        assertEquals(code.pubkeyHex, targetWhileAnotherWorks.shown?.pubkeyHex)
        assertEquals(reviewer, targetWhileAnotherWorks.behind)
    }

    /** When two-word monograms also match on a same-color pair, each agent gets a distinct palette color. */
    @Test
    fun sameLabMatchingTwoWordMonogramsAndSameColorGetDistinctPaletteColors() {
        val code = entry("Claude Code", AgentLab.Anthropic, key = SAME_COLOR_KEY_A).copy(status = AgentStatus.Working)
        val coder = entry("Claude Coder", AgentLab.Anthropic, key = SAME_COLOR_KEY_B).copy(status = AgentStatus.Working)
        val paletteSize = AvatarPalette.colors.size
        assertEquals(
            avatarPaletteIndex(code.pubkeyHex.hashCode(), paletteSize),
            avatarPaletteIndex(coder.pubkeyHex.hashCode(), paletteSize),
        )

        val forward = agentButtonFace(listOf(code, coder), held = code.pubkeyHex)
        val reversed = agentButtonFace(listOf(coder, code), held = coder.pubkeyHex)

        val codeColor = forward.fallbackMark(code)?.paletteIndex
        val coderColor = forward.fallbackMark(coder)?.paletteIndex
        assertNotEquals(codeColor, coderColor)
        assertEquals(codeColor, reversed.fallbackMark(code)?.paletteIndex)
        assertEquals(coderColor, reversed.fallbackMark(coder)?.paletteIndex)
    }

    /** Same-lab agents that have a profile picture do not trigger fallback monogram collisions. */
    @Test
    fun sameLabAgentWithPictureDoesNotTriggerFallbackCollision() {
        val codeWithPic =
            entry("Claude Code", AgentLab.Anthropic, key = SAME_COLOR_KEY_A)
                .copy(pictureUrl = "https://example.test/claude.png")
        val reviewer = entry("Claude Reviewer", AgentLab.Anthropic, key = SAME_COLOR_KEY_B)
        val face = agentButtonFace(listOf(codeWithPic, reviewer))
        assertNull(face.fallbackMark(codeWithPic))
        assertNull(face.fallbackMark(reviewer))
    }

    /**
     * Six pictureless same-lab agents with identical two-word initials ("CC") exhaust the five-color palette.
     * Even when default indices are 0, 0, 0, 0, 0, 1 and only the second and sixth agents work, every agent keeps a
     * stable, pairwise-distinct (monogram, color) mark in front, behind, and when targeted.
     */
    @Test
    fun sixSameLabSameInitialAgentsRemainDistinctWhenPaletteOverflows() {
        val paletteSize = AvatarPalette.colors.size
        val keysWithZero = keysForPaletteIndex(0, paletteSize, count = 5)
        val sixthKey = keysForPaletteIndex(1, paletteSize, count = 1, after = keysWithZero.last()).single()
        val orderedKeys = keysWithZero + sixthKey
        assertEquals(orderedKeys.sorted(), orderedKeys)
        assertEquals(listOf(0, 0, 0, 0, 0, 1), orderedKeys.map { avatarPaletteIndex(it.hashCode(), paletteSize) })

        val agents =
            orderedKeys.mapIndexed { index, key ->
                entry("Claude Code", AgentLab.Anthropic, key = key).copy(
                    status = if (index == 1 || index == 5) AgentStatus.Working else AgentStatus.Idle,
                    targeted = index == 5,
                )
            }
        val forward = agentButtonFace(agents, held = agents[1].pubkeyHex)
        val reversed = agentButtonFace(agents.reversed(), held = agents[1].pubkeyHex)

        val resolvedPairs =
            agents.map { agent ->
                val mark = checkNotNull(forward.fallbackMark(agent))
                assertEquals(mark, reversed.fallbackMark(agent))
                checkNotNull(mark.monogram) to checkNotNull(mark.paletteIndex)
            }
        assertEquals(agents.size, resolvedPairs.toSet().size)
        val secondMark = checkNotNull(forward.fallbackMark(agents[1]))
        val sixthMark = checkNotNull(forward.fallbackMark(agents[5]))
        assertNotEquals(secondMark.monogram to secondMark.paletteIndex, sixthMark.monogram to sixthMark.paletteIndex)
        assertEquals("CC", secondMark.monogram)
        assertEquals("C2", sixthMark.monogram)
        assertEquals(agents[5], forward.shown)
        assertEquals(agents[1], forward.behind)
    }

    private fun keysForPaletteIndex(
        targetIndex: Int,
        paletteSize: Int,
        count: Int,
        after: String = "",
    ): List<String> {
        val matches = mutableListOf<String>()
        var n = 1
        while (matches.size < count) {
            val candidate = "%064x".format(n)
            if (candidate > after && avatarPaletteIndex(candidate.hashCode(), paletteSize) == targetIndex) {
                matches.add(candidate)
            }
            n += 1
        }
        return matches
    }

    /** An idle agent named [name] from [lab], keyed by [key] or its padded name. */
    private fun entry(
        name: String,
        lab: AgentLab,
        key: String = name.padEnd(64, '0'),
    ) = AgentSelectorEntry(
        pubkeyHex = key,
        name = name,
        pictureUrl = null,
        status = AgentStatus.Idle,
        lab = lab,
        settings = emptyList(),
    )

    private companion object {
        val SAME_COLOR_KEY_A = "b2".repeat(32)
        val SAME_COLOR_KEY_B = "22".repeat(32)
    }
}
