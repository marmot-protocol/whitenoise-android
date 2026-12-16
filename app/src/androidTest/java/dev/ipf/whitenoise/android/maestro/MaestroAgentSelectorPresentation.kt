package dev.ipf.whitenoise.android.maestro

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentComposerSelector
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentItemActions
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentLab
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRunningBarContent
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorEntry
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentSelectorSetting
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentStatus
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentWorkingTurn
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar

/**
 * The production composer and working-agent bar over two synthetic agents. Choosing a setting option records it,
 * and an agent's More settings finishes the presentation. Nothing is sent.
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
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
        AgentRunningBarContent(needsYou = null, working = MAESTRO_WORKING_TURNS)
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
            status = AgentStatus.Working,
            session = "session-1",
            lab = AgentLab.Anthropic,
            settings = emptyList(),
        ),
    )

private val MAESTRO_WORKING_TURNS =
    MAESTRO_AGENT_ENTRIES.mapIndexed { index, agent ->
        val turnId = "turn-$index"
        AgentWorkingTurn(
            turn =
                AgentItem(
                    rowId = turnId,
                    agentPubkeyHex = agent.pubkeyHex,
                    version = 1,
                    state = AgentItemState.Running,
                    title = "",
                    text = "",
                    itemId = turnId,
                    session = agent.session,
                    turn = turnId,
                    body = AgentItemBody.Turn(durationMs = null),
                ),
            name = agent.name,
            actions = AgentItemActions(agentName = agent.name, enabled = true, onSend = { error("Unexpected Stop") }),
        )
    }
