package dev.ipf.whitenoise.android.maestro

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentComposerSelector
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentLab
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorEntry
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorSetting
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentStatus
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar

/**
 * Actual composer with the production agent button and menu over two synthetic agents. The menu's two exits report
 * through the fixture: choosing a setting option records it, and an agent's More settings finishes the presentation.
 * Nothing is sent; reading agent sessions from native history is outside this presentation.
 */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroAgentSelectorPresentation(fixture: MaestroPresentationFixture) {
    val slot: ComposerAgentSlot =
        remember(fixture) {
            { modifier, enabled, canActivate ->
                AgentComposerSelector(
                    entries = MAESTRO_AGENT_ENTRIES,
                    onSet = { _, setting, value -> fixture.record("set-${setting.id}-$value") },
                    onDetails = { fixture.finish("details") },
                    modifier = modifier,
                    enabled = enabled,
                    canActivate = canActivate,
                )
            }
        }
    ComposerBar(
        replyingTo = null,
        messageTextCopy = MessageTextCopy.Default,
        onCancelReply = {},
        onSend = { _, _ -> error("The agent menu must not send") },
        initialDraft = TextFieldValue(""),
        appState = fixture.appState,
        onPickFromGallery = {},
        agentSelector = slot,
    )
}

private val MAESTRO_AGENT_ENTRIES =
    listOf(
        AgentSelectorEntry(
            pubkeyHex = "a1".repeat(32),
            name = "Codex",
            pictureUrl = null,
            status = AgentStatus.Working,
            session = "session-1",
            lab = AgentLab.OpenAi,
            settings =
                listOf(
                    AgentSelectorSetting(
                        AgentSessionSetting("model", "Model", "gpt-5.1", listOf("gpt-5.1", "o3")),
                        true,
                    ),
                    AgentSelectorSetting(
                        AgentSessionSetting("effort", "Reasoning effort", "medium", listOf("low", "medium", "high")),
                        true,
                    ),
                ),
        ),
        AgentSelectorEntry(
            pubkeyHex = "b2".repeat(32),
            name = "Claude Code",
            pictureUrl = null,
            status = AgentStatus.Idle,
            session = "session-1",
            lab = AgentLab.Anthropic,
            settings = emptyList(),
        ),
    )
