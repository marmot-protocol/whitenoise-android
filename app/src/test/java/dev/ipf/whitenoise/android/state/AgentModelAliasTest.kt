package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    /** A held draft is released once, and is forgotten when the choice that held it is finished. */
    @Test
    fun aHeldDraftIsReleasedOnceAndForgottenWithItsChoice() {
        val composer = Any()
        val change = selection("sonnet")
        val replacement = change.copy(value = "opus")
        val choices = AgentModelPromptChoices(setOf(AGENT), listOf(change))
        val settled = choices.copy(models = listOf(replacement))
        val prompt = HeldAgentModelPrompt("hello", choices, composer) { true }
        val held = AgentModelHeldSend()
        held.release(change, replacement)
        assertEquals("nothing was held, so nothing is released", 0L, held.releases)

        held.hold(prompt)
        held.showOutgoing(composer, "hello", choices)
        held.release(change, replacement)
        assertEquals(1L, held.releases)
        assertEquals(settled, held.take("hello", settled, composer)?.choices)
        assertNull(held.take("hello", settled, composer))

        val progress = AgentRequestProgress()
        progress.beginModelChange(change)
        progress.heldSend.hold(prompt)
        progress.finishModelPrompt(change)
        progress.heldSend.release(change, replacement)
        assertEquals(0L, progress.heldSend.releases)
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
