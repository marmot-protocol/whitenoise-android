package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.retainedAgentRequestProgress
import dev.ipf.whitenoise.android.ui.conversation.composer.rememberComposerTextState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The composer's model notice when the session and its options were replaced after a model was chosen (#6551). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class AgentModelRecoveryNoticeTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** When the new session gives another id the chosen model's label, the notice and its button name exact ids. */
    @Test
    fun aReplacedSessionWithTheSameLabelShowsBothExactIds() {
        val harness = AgentTranscriptHarness()
        val controller = harness.controller(harness.appState("Atlas"), group = false, direct = true)
        try {
            val session = replacementSession()
            val agent = session.agentPubkeyHex
            val progress = controller.retainedAgentRequestProgress()
            progress.beginModelChange(
                AgentModelChange(
                    target = AgentRequestTarget("old-row", agent, isSession = true),
                    session = "old-session",
                    value = CHOSEN,
                    token = "token",
                    expiresAt = 0L,
                    status = AgentModelChangeStatus.Unconfirmed,
                    displayValue = LABEL,
                ),
            )
            composeRule.setContent {
                ComposerAgentModelStatus(
                    controller = controller,
                    target = null,
                    textState = rememberComposerTextState("draft"),
                    sessions = mapOf(agent.lowercase() to AgentSelectorRead(session, turn = null, activity = 1uL)),
                    canFollowUp = false,
                )
            }
            composeRule.onNodeWithText("Atlas hasn’t confirmed $CHOSEN for the next turn.").assertIsDisplayed()
            composeRule.onNodeWithText("Use $REPORTED").performClick()
            composeRule.runOnIdle { assertEquals(REPORTED, progress.modelChange(agent)?.value) }
            composeRule.onNodeWithText(REPORTED, substring = true).assertIsDisplayed()
        } finally {
            controller.onCleared()
        }
    }

    /** An open session whose option list gives [LABEL] to the model it reports, not to the one that was chosen. */
    private fun replacementSession() =
        AgentRecordingFixtures
            .load("codex_approval_allowed")
            .last { it.projected?.agentItem?.itemType == "session" }
            .let { requireNotNull(AgentItemReader.read(it.record, it.projected)) }
            .let { item ->
                val model =
                    AgentSessionSetting(
                        AGENT_MODEL_SETTING_ID,
                        "Model",
                        REPORTED,
                        listOf(REPORTED),
                        optionLabels = mapOf(REPORTED to LABEL),
                    )
                val everyone = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Everyone)
                val body = item.body as AgentItemBody.Session
                item.copy(state = AgentItemState.Running, body = body.copy(settings = listOf(model), rights = everyone))
            }

    private companion object {
        const val LABEL = "Sonnet 4.5"
        const val CHOSEN = "claude-sonnet-4-5"
        const val REPORTED = "claude-sonnet-4-5-20250929"
    }
}
