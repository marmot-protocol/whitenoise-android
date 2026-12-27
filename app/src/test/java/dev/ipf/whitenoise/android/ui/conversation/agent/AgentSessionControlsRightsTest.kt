package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionAction
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies activity-history session controls enforce declared prompt and approval rights consistently
 * with the agent overview and composer selector, preserving open behavior when rights are unspecified.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentSessionControlsRightsTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Prompt-only viewer can change prompt settings and run actions, but cannot change approval settings. */
    @Test
    fun promptOnlyViewerCanPromptButNotChangeApprovalSettings() {
        val rights =
            AgentSessionRights(
                prompt = AgentRightHolders.Members(listOf(VIEWER)),
                approve = AgentRightHolders.Members(listOf(OTHER)),
            )
        val sent = renderAndExpandControls(rights = rights, viewer = VIEWER, enabled = true)

        composeRule.onNodeWithText("Sandbox").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Model").assertIsEnabled().performClick()
        composeRule.onNodeWithText("gpt-fast").performClick()
        composeRule.onNodeWithText(newSessionLabel()).assertIsEnabled().performClick()
        composeRule.onNodeWithText("Compact").assertIsEnabled().performClick()

        assertEquals(
            listOf(
                AgentRequest.Set("model", "gpt-fast", "Model · gpt-fast"),
                AgentRequest.NewSession(newSessionLabel()),
                AgentRequest.Own("compact", "Compact"),
            ),
            sent,
        )
        assertParityWithSelector(rights = rights, viewer = VIEWER, readOnly = false)
    }

    /** Approval-only viewer can change approval settings, while prompt settings and actions stay disabled. */
    @Test
    fun approvalOnlyViewerCanApproveSettingsOnly() {
        val rights =
            AgentSessionRights(
                prompt = AgentRightHolders.Members(listOf(OTHER)),
                approve = AgentRightHolders.Members(listOf(VIEWER)),
            )
        val sent = renderAndExpandControls(rights = rights, viewer = VIEWER, enabled = true)

        composeRule.onNodeWithText("Model").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText(newSessionLabel()).assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Compact").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Sandbox").assertIsEnabled().performClick()
        composeRule.onNodeWithText("workspaceWrite").performClick()

        assertEquals(
            listOf(AgentRequest.Set("sandbox", "workspaceWrite", "Sandbox · workspaceWrite")),
            sent,
        )
        assertParityWithSelector(rights = rights, viewer = VIEWER, readOnly = false)
    }

    /** A viewer with neither right cannot trigger settings, New session, or agent actions. */
    @Test
    fun viewerWithoutEitherRightCannotInvokeAnySessionControl() {
        val rights =
            AgentSessionRights(
                prompt = AgentRightHolders.Members(listOf(OTHER)),
                approve = AgentRightHolders.Members(listOf(OTHER)),
            )
        val sent = renderAndExpandControls(rights = rights, viewer = VIEWER, enabled = true)

        assertAllControlsDisabledAndSilent(sent)
        assertParityWithSelector(rights = rights, viewer = VIEWER, readOnly = false)
    }

    /** Agents that declare no rights keep all session controls enabled even without a viewer key. */
    @Test
    fun unspecifiedRightsPreserveExistingEnabledBehavior() {
        val sent = renderAndExpandControls(rights = null, viewer = null, enabled = true)

        composeRule.onNodeWithText("Model").assertIsEnabled().performClick()
        composeRule.onNodeWithText("gpt-fast").performClick()
        composeRule.onNodeWithText("Sandbox").assertIsEnabled().performClick()
        composeRule.onNodeWithText("workspaceWrite").performClick()
        composeRule.onNodeWithText(newSessionLabel()).assertIsEnabled().performClick()
        composeRule.onNodeWithText("Compact").assertIsEnabled().performClick()

        assertEquals(4, sent.size)
        assertParityWithSelector(rights = null, viewer = null, readOnly = false)
    }

    /** Read-only rows disable every session control regardless of declared rights. */
    @Test
    fun readOnlyStateDisablesEveryControlEvenWhenRightsAllowEveryone() {
        val rights = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Everyone)
        val sent = renderAndExpandControls(rights = rights, viewer = VIEWER, enabled = false)

        assertAllControlsDisabledAndSilent(sent)
        assertParityWithSelector(rights = rights, viewer = VIEWER, readOnly = true)
    }

    /** A joined or ended current session allows authorized settings and New session, while own actions stay gated. */
    @Test
    fun closedSessionAllowsAuthorizedSettingsAndNewSessionButNotOwnActions() {
        val rights =
            AgentSessionRights(
                prompt = AgentRightHolders.Members(listOf(VIEWER)),
                approve = AgentRightHolders.Members(listOf(OTHER)),
            )
        val joined = sessionItem(rights).copy(state = AgentItemState.Done, session = null)
        val sent = renderAndExpandControls(joined, viewer = VIEWER, enabled = true)

        composeRule.onNodeWithText("Model").assertIsEnabled().performClick()
        composeRule.onNodeWithText("gpt-fast").performClick()
        composeRule.onNodeWithText("Sandbox").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Compact").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText(newSessionLabel()).assertIsEnabled().performClick()
        assertEquals(
            listOf(
                AgentRequest.Set("model", "gpt-fast", "Model · gpt-fast"),
                AgentRequest.NewSession(newSessionLabel()),
            ),
            sent,
        )
    }

    /** Revoking rights while a setting disclosure is already open immediately disables its choices. */
    @Test
    fun revokingRightsDisablesAlreadyExpandedSettingChoices() {
        val sent = mutableListOf<AgentRequest>()
        var rights by mutableStateOf(
            AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Everyone),
        )
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentSessionContent(
                    item = sessionItem(rights),
                    actions =
                        AgentItemActions(
                            agentName = "Codex",
                            enabled = true,
                            onSend = { sent += it },
                            sessionControls = true,
                            viewerPubkeyHex = VIEWER,
                        ),
                )
            }
        }
        composeRule.onNodeWithText(controlsLabel()).performClick()
        composeRule.onNodeWithText("Sandbox").performClick()
        composeRule.onNodeWithText("workspaceWrite").assertIsEnabled()

        rights = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Members(listOf(OTHER)))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("workspaceWrite").assertIsNotEnabled().performClick()
        assertEquals(emptyList<AgentRequest>(), sent)
    }

    /** Timeline rows pass the bound account's viewer pubkey so session controls evaluate rights live. */
    @Test
    fun timelineRowPassesViewerPubkeyHexToSessionActions() {
        val timelineRow =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentItemTimelineRow.kt")
        val actionsFn = timelineRow.functionBody("rememberTimelineActions")
        assertTrue("viewerPubkeyHex = controller.conversationAccountIdHex" in actionsFn)
    }

    /** Shows a running session that declares [rights], opens its controls and returns the requests it sends. */
    private fun renderAndExpandControls(
        rights: AgentSessionRights?,
        viewer: String?,
        enabled: Boolean,
    ): MutableList<AgentRequest> = renderAndExpandControls(sessionItem(rights), viewer, enabled)

    /** Shows [item] as [viewer], opens its controls and returns the requests it sends. */
    private fun renderAndExpandControls(
        item: AgentItem,
        viewer: String?,
        enabled: Boolean,
    ): MutableList<AgentRequest> {
        val sent = mutableListOf<AgentRequest>()
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentSessionContent(
                    item = item,
                    actions =
                        AgentItemActions(
                            agentName = "Codex",
                            enabled = enabled,
                            onSend = { sent += it },
                            sessionControls = true,
                            viewerPubkeyHex = viewer,
                        ),
                )
            }
        }
        composeRule.onNodeWithText(controlsLabel()).performClick()
        return sent
    }

    private fun assertAllControlsDisabledAndSilent(sent: List<AgentRequest>) {
        composeRule.onNodeWithText("Model").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Sandbox").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText(newSessionLabel()).assertIsNotEnabled().performClick()
        composeRule.onNodeWithText("Compact").assertIsNotEnabled().performClick()
        assertEquals(emptyList<AgentRequest>(), sent)
    }

    private fun assertParityWithSelector(
        rights: AgentSessionRights?,
        viewer: String?,
        readOnly: Boolean,
    ) {
        val item = sessionItem(rights)
        val body = item.body as AgentItemBody.Session
        val overview = AgentOverview(item, body, AgentStatus.Idle)
        val selectorSettings = agentSelectorSettings(overview, viewer, readOnly = readOnly, requestIdle = true)
        val expected = body.settings.map { !readOnly && rights.allowsChange(it, viewer) }
        assertEquals(expected, selectorSettings.map { it.enabled })
    }

    private fun controlsLabel(): String = composeRule.activity.getString(R.string.agent_session_controls)

    private fun newSessionLabel(): String = composeRule.activity.getString(R.string.agent_session_new)

    private fun sessionItem(rights: AgentSessionRights?): AgentItem =
        AgentItem(
            rowId = "row-session-1",
            agentPubkeyHex = "bb".repeat(32),
            version = 1L,
            state = AgentItemState.Running,
            title = "Session",
            text = "",
            itemId = "session:1",
            session = "sess-1",
            turn = null,
            body =
                AgentItemBody.Session(
                    settings =
                        listOf(
                            AgentSessionSetting(
                                id = "model",
                                label = "Model",
                                value = "gpt-default",
                                options = listOf("gpt-default", "gpt-fast"),
                                approve = false,
                            ),
                            AgentSessionSetting(
                                id = "sandbox",
                                label = "Sandbox",
                                value = "readOnly",
                                options = listOf("readOnly", "workspaceWrite"),
                                approve = true,
                            ),
                        ),
                    actions = listOf(AgentSessionAction("compact", "Compact", null)),
                    rights = rights,
                ),
        )

    private companion object {
        val VIEWER = "11".repeat(32)
        val OTHER = "22".repeat(32)
    }
}
