package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A model chosen for an agent that takes prompts into its running turn, while a look into its other session fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class ComposerFollowUpModelTest : AgentStopRoutesCase() {
    private val other = claude.turn("o1", "old", 3)
    private val shown = claude.turn("n1", "new", 8)
    private lateinit var progress: AgentRequestProgress
    private var sessions = emptyMap<String, AgentSelectorRead>()

    /**
     * The choice to follow up in the running turn ends with that turn, although every read since the choice failed to
     * look into the other session. The next prompt may then go out.
     */
    @Test
    fun aFollowUpEndsWithItsTurnWhileAnotherSessionCannotBeRead() {
        native.records = listOf(claude.session("old", 0), other, foldingSession(), shown)
        alongside = {
            progress = rememberAgentRequestProgress(controller)
            sessions = rememberComposerModelSessions(controller)
        }
        open()
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.rowId == shown.messageIdHex
        }
        composeRule.runOnIdle { chooseReportedModel() }
        settle()
        native.failingWhen = { it.sender == claude.sender && it.since == other.timelineAt }
        composeRule.runOnIdle { progress.setModelFollowUp(choice(), shown.messageIdHex) }
        await { native.failures > 0 }
        settle()
        assertEquals(shown.messageIdHex, choice().followUpTurnRowId)
        assertTrue("a follow-up may go out while its turn runs", allowsPrompt())

        native.put(claude.turn("n1", "new", 8, version = 2).finished())
        await { sessions[claude.sender.lowercase()]?.turn?.state?.isOpen == false }
        settle()
        assertEquals("the turn to follow up in has ended", null, choice().followUpTurnRowId)
        assertTrue("the next prompt may go out", allowsPrompt())
    }

    /** Accepts the model the agent reports, as the composer's "Use" does for a choice the agent left unconfirmed. */
    private fun chooseReportedModel() {
        val target = AgentRequestTarget(foldingSession().messageIdHex, claude.sender, isSession = true)
        progress.beginModelChange(AgentModelChange(target, "new", "other-model", "token"))
        progress.observeModelSession(choice(), null)
        val reported = activity.sessions?.read(claude.sender)?.modelSession()
        assertNotNull(reported)
        progress.useCurrentModel(choice(), requireNotNull(reported))
        assertEquals(AgentModelChangeStatus.Confirmed, choice().status)
    }

    private fun choice(): AgentModelChange = requireNotNull(progress.modelChange(claude.sender))

    /** The composer's own condition for Send with this choice. */
    private fun allowsPrompt(): Boolean {
        val current = sessions[claude.sender.lowercase()]?.modelSession()
        return choice().allowsPrompt(current, allowFollowUp = true)
    }

    /** The row of the shown session, which takes prompts into the turn it works on. */
    private fun foldingSession(): TimelineMessageRecordFfi {
        val row = claude.session("new", 5, model = "model")
        val item = checkNotNull(row.agentItem)
        val fields = JSONObject(item.fieldsJson)
        fields.getJSONObject("body").put("capabilities", JSONObject().put("mid_turn", "fold"))
        return row.copy(agentItem = item.copy(fieldsJson = fields.toString()))
    }
}
