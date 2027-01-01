package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A short model name the agent confirmed stays confirmed once the agent reports the full id it resolved. */
class AgentModelAliasTest {
    /** A short name matches a full id that holds it as a whole part followed only by version numbers. */
    @Test
    fun aShortNameMatchesTheFullIdItResolvedTo() {
        listOf(
            "sonnet" to "claude-sonnet-4-5",
            "sonnet" to "claude-sonnet-4-5-20250929",
            "sonnet" to "claude-3-5-sonnet-20241022",
            "opus" to "claude-opus-4-1@20250805",
            "Sonnet" to "anthropic/claude-sonnet-4.5",
            "gpt-5" to "gpt-5",
        ).forEach { (chosen, reported) -> assertTrue("$chosen ~ $reported", agentModelMatches(chosen, reported)) }
    }

    /** Another family, a variant, a longer name, a chosen full id and "default" all need the exact value. */
    @Test
    fun otherModelsDoNotMatch() {
        listOf(
            "opus" to "claude-sonnet-4-5",
            "o3" to "o3-mini",
            "son" to "claude-sonnet-4-5",
            "gpt-5" to "gpt-5-codex",
            "claude-sonnet-4-5" to "claude-sonnet-4-5-20250929",
            "default" to "claude-sonnet-4-5",
            "" to "claude-sonnet-4-5",
            "sonnet" to null,
        ).forEach { (chosen, reported) -> assertFalse("$chosen ~ $reported", agentModelMatches(chosen, reported)) }
        assertTrue(agentModelMatches("default", "default"))
    }

    /** The agent confirms "sonnet", then reports "claude-sonnet-4-5" at the next turn, and Send stays open. */
    @Test
    fun theFullIdReportedAfterConfirmationKeepsTheChoiceConfirmed() {
        val progress = AgentRequestProgress()
        val change = selection("sonnet")
        progress.beginModelChange(change)
        progress.admitModelChange(change.target, change.token, AgentRequestAdmission("request"))
        progress.observeModelSettlements(
            sequenceOf(AgentModelSettlement(AGENT, "request", "row", "session", "sonnet", false, 5L)),
        )
        val confirmed = requireNotNull(progress.modelChange(AGENT))
        assertEquals(AgentModelChangeStatus.Confirmed, confirmed.status)

        val nextTurn = session(model = "claude-sonnet-4-5", version = 6L)
        progress.observeModelSession(confirmed, nextTurn, now = 0L)
        assertEquals(confirmed, progress.modelChange(AGENT))
        assertTrue(confirmed.allowsPrompt(nextTurn, allowFollowUp = false))
    }

    /** A receipt that names the full id confirms the short name the person chose. */
    @Test
    fun aReceiptWithTheFullIdConfirmsTheShortName() {
        val progress = AgentRequestProgress()
        val change = selection("sonnet")
        progress.beginModelChange(change)
        progress.admitModelChange(change.target, change.token, AgentRequestAdmission("request"))
        val receipt = AgentModelSettlement(AGENT, "request", "row", "session", "claude-opus-4-1", false, 5L)
        progress.observeModelSettlements(sequenceOf(receipt))
        assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(AGENT)?.status)

        progress.observeModelSettlements(sequenceOf(receipt.copy(model = "claude-sonnet-4-5")))
        assertEquals(AgentModelChangeStatus.Confirmed, progress.modelChange(AGENT)?.status)
    }

    /** A different model reported after confirmation still asks the person to choose. */
    @Test
    fun anotherModelReportedAfterConfirmationStillHolds() {
        val progress = AgentRequestProgress()
        val confirmed = selection("sonnet").copy(status = AgentModelChangeStatus.Confirmed, confirmedVersion = 5L)
        progress.beginModelChange(confirmed)
        progress.observeModelSession(confirmed, session(model = "claude-opus-4-1", version = 6L), now = 0L)
        assertEquals(AgentModelChangeStatus.Unconfirmed, progress.modelChange(AGENT)?.status)
    }

    /** Two ids the agent gives one label are named by their ids; any other pair keeps its labels. */
    @Test
    fun oneLabelForTwoModelsNamesBothByTheirIds() {
        val chosen = selection("claude-sonnet-4-5").copy(displayValue = "Sonnet 4.5")
        val dated = session("claude-sonnet-4-5-20250929", 6L)
        assertEquals(
            "claude-sonnet-4-5" to "claude-sonnet-4-5-20250929",
            chosen.namesBeside(dated.copy(modelLabel = "sonnet 4.5")),
        )
        assertEquals("Sonnet 4.5" to "Sonnet (dated)", chosen.namesBeside(dated.copy(modelLabel = "Sonnet (dated)")))
        assertEquals(
            "Sonnet 4.5" to "Sonnet 4.5",
            chosen.namesBeside(session("claude-sonnet-4-5", 6L).copy(modelLabel = "Sonnet 4.5")),
        )
        assertEquals("Sonnet 4.5" to null, chosen.namesBeside(null))
    }

    /** Two ids that differ only by a space at the end are told apart in writing and in speech. */
    @Test
    fun aSpaceAtTheEndOfAnIdIsWrittenOut() {
        val chosen = selection("local-model")
        val withSpace = selection("local-model ")
        assertEquals("local-model" to "local-model\\u0020", chosen.namesBeside(session("local-model ", 6L)))
        assertEquals("local-model\\u0020" to "local-model", withSpace.namesBeside(session("local-model", 6L)))
    }

    /** An id that spells out the code of a space is told apart from the one that ends with that space. */
    @Test
    fun anIdSpellingOutASpaceIsToldApart() {
        val spelled = "local-model\\u0020"
        val withSpace = selection("local-model ").copy(displayValue = "Local")
        val literal = selection(spelled).copy(displayValue = "Local")
        assertEquals("local-model" to spelled, withSpace.namesBeside(session(spelled, 6L).copy(modelLabel = "Local")))
        assertEquals(
            spelled to "local-model",
            literal.namesBeside(session("local-model ", 6L).copy(modelLabel = "Local")),
        )
    }

    /** Taking the model of a replacement session keeps naming it by the id the person was offered. */
    @Test
    fun usingTheReplacementSessionsModelKeepsItsExactId() {
        val progress = AgentRequestProgress()
        val lost =
            selection("claude-sonnet-4-5").copy(
                displayValue = "Sonnet 4.5",
                status = AgentModelChangeStatus.Unconfirmed,
            )
        progress.beginModelChange(lost)
        val replacement =
            session("claude-sonnet-4-5-20250929", 9L).copy(
                rowId = "row-2",
                session = "session-2",
                modelLabel = "Sonnet 4.5",
            )
        progress.useCurrentModel(lost, replacement)
        val used = requireNotNull(progress.modelChange(AGENT))
        assertEquals("claude-sonnet-4-5-20250929", used.value)
        assertEquals("claude-sonnet-4-5-20250929", used.displayValue)
        assertEquals("session-2", used.session)
    }

    private fun selection(model: String): AgentModelChange =
        AgentModelChange(
            target = AgentRequestTarget("row", AGENT, isSession = true),
            session = "session",
            value = model,
            token = "token",
            expiresAt = 45_000L,
        )

    private fun session(
        model: String,
        version: Long,
    ): AgentModelSession =
        AgentModelSession(
            rowId = "row",
            session = "session",
            model = model,
            foldsPromptsIntoActiveTurn = true,
            activeTurnRowId = null,
            version = version,
        )

    private companion object {
        const val AGENT = "e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3e3"
    }
}
