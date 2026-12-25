package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.AgentModelSession
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerModelSendCheck
import dev.ipf.whitenoise.android.ui.conversation.composer.SendReleasedDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The recovery that accepts an agent's current model says "Send with" exactly when that tap leads to the held draft
 * being sent, with two agents on one draft. Each test reads the label, taps, lets every pending agent confirm and
 * checks what the composer sent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentModelRecoverySendTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val progress = AgentRequestProgress()
    private val composer = Any()
    private val draft = mutableStateOf<List<AgentModelChange>>(emptyList())
    private val allowed = mutableStateOf(false)
    private val sent = mutableListOf<String>()

    private val read = sessionRead()
    private val sessionA = requireNotNull(read.modelSession())
    private val agentA = requireNotNull(read.session).agentPubkeyHex
    private val a =
        AgentModelChange(
            AgentRequestTarget(sessionA.rowId, agentA, isSession = true),
            sessionA.session,
            "requested-a",
            "a",
            status = AgentModelChangeStatus.Unconfirmed,
        )
    private val b =
        AgentModelChange(
            AgentRequestTarget("row-b", AGENT_B, isSession = true),
            "session-b",
            "requested-b",
            "b",
            status = AgentModelChangeStatus.Unconfirmed,
        )
    private val sessionB = AgentModelSession("row-b", "session-b", "current-b", false, null, 1L)

    /**
     * Retrying A gives its choice a new token, so the Send held for A's old choice no longer matches the draft and B's
     * recovery cannot send it. B's button must not say "Send with".
     */
    @Test
    fun aRetriedChoiceForAnotherAgentLeavesTheRecoveryOnlyAccepting() {
        start(a, b)
        hold()
        val retried =
            a.copy(
                token = "retry",
                value = requireNotNull(sessionA.model),
                status = AgentModelChangeStatus.Confirmed,
                confirmedVersion = sessionA.version,
            )
        progress.beginModelChange(retried)
        draft.value = listOf(retried, b)

        assertFalse(label(b))
        assertLabelMatchesOutcome(b, sessionB)
    }

    /**
     * B is still waiting for its own confirmation, which needs no tap. Accepting A's model sends the held draft once B
     * confirms, so A's button must say "Send with".
     */
    @Test
    fun anotherAgentStillPendingLetsTheRecoverySendAndSaysSo() {
        start(a, b.copy(status = AgentModelChangeStatus.Pending))
        hold()

        assertTrue(label(a))
        assertLabelMatchesOutcome(a, sessionA)
    }

    /** With both agents unconfirmed, only the second recovery sends the draft, and only it says "Send with". */
    @Test
    fun anotherUnconfirmedAgentNeedsItsOwnRecoveryFirst() {
        start(a, b)
        hold()

        assertFalse(label(a))
        assertLabelMatchesOutcome(a, sessionA)
        assertTrue(label(b))
        assertLabelMatchesOutcome(b, sessionB)
    }

    /** Whether the notice would name the recovery for [selected] as a send. */
    private fun label(selected: AgentModelChange): Boolean {
        val recipients = draft.value
        return composeRule.runOnIdle { progress.recoverySends(selected, composer, MENTIONS, recipients) }
    }

    /**
     * Taps the recovery for [selected] with [current] as the agent's reported session, lets every pending agent confirm
     * on its own, and checks the draft went out exactly when the label said it would.
     */
    private fun assertLabelMatchesOutcome(
        selected: AgentModelChange,
        current: AgentModelSession,
    ) {
        val says = label(selected)
        val before = sent.size
        composeRule.runOnIdle {
            progress.useCurrentModel(selected, current)
            val accepted = requireNotNull(progress.modelChange(selected.target.agent))
            val confirmed = AgentModelChangeStatus.Confirmed
            draft.value =
                draft.value.map {
                    when {
                        it == selected -> accepted
                        it.status == AgentModelChangeStatus.Pending -> it.copy(status = confirmed)
                        else -> it
                    }
                }
            allowed.value = draft.value.all { it.status == AgentModelChangeStatus.Confirmed }
        }
        composeRule.waitForIdle()
        assertEquals("the label said the tap sends: $says", says, sent.size > before)
    }

    /** Begins every choice, makes them the draft's choices and shows a composer that sends what is released. */
    private fun start(vararg changes: AgentModelChange) {
        changes.forEach { progress.beginModelChange(it) }
        draft.value = changes.toList()
        composeRule.setContent {
            val check = check()
            check.SendReleasedDraft(DRAFT, { true }) { released ->
                check.submission(released.outgoing, released)?.let { sent += it.text }
            }
        }
        composeRule.waitForIdle()
    }

    /** Presses Send while the model check blocks it, which holds the draft. */
    private fun hold() {
        composeRule.runOnIdle { assertNull(check().submission(DRAFT)) }
    }

    /** The model check of the composer's draft, owned for as long as the test runs. */
    private fun check() =
        ComposerModelSendCheck(
            outgoing = DRAFT,
            allowed = allowed.value,
            held = progress.heldSend,
            composer = composer,
            readChoices = { AgentModelPromptChoices(MENTIONS, draft.value) },
            captureOwner = { { true } },
        )

    /** A recorded session whose selector read reports a model and no running turn. */
    private fun sessionRead(): AgentSelectorRead {
        val row = AgentRecordingFixtures.load("codex_approval_allowed", events = 1).single()
        val projected = requireNotNull(row.projected)
        return AgentSelectorRead(AgentItemReader.read(row.record, projected), null, 0uL, projected)
    }

    private companion object {
        const val DRAFT = "hello"
        const val AGENT_B = "b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0"
        val MENTIONS = setOf("a", "b")
    }
}
