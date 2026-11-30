package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting

/** One agent as the composer's agent button and its menu show it. */
@Immutable
internal data class AgentSelectorEntry(
    val pubkeyHex: String,
    val name: String,
    val pictureUrl: String?,
    val status: AgentStatus,
    val lab: AgentLab?,
    val settings: List<AgentSelectorSetting>,
)

/** A session setting in the menu; [enabled] says whether the viewer may change it now. */
@Immutable
internal data class AgentSelectorSetting(
    val setting: AgentSessionSetting,
    val enabled: Boolean,
) {
    /** True when the row opens the setting's options. A setting without options only shows its value. */
    val opensOptions: Boolean get() = enabled && setting.options.isNotEmpty()
}

/** An agent's overview with the time of its newest session or turn, which breaks ties between equally urgent agents. */
@Immutable
internal data class AgentSelectorAgent(
    val overview: AgentOverview,
    val lastActivityAt: ULong,
)

/**
 * Orders agents for the composer: an agent waiting for the viewer first, then working, then waiting for someone else,
 * then idle, and within each status the most recently active first. The button shows the first.
 */
internal fun List<AgentSelectorAgent>.byUrgency(): List<AgentSelectorAgent> =
    sortedWith(compareBy<AgentSelectorAgent> { it.overview.status.urgency }.thenByDescending { it.lastActivityAt })

private val AgentStatus.urgency: Int
    get() =
        when (this) {
            AgentStatus.WaitingForYou -> 0
            AgentStatus.Working -> 1
            AgentStatus.Waiting -> 2
            AgentStatus.Idle -> 3
        }

/**
 * The overview's settings, gated as the agent overview gates them: nothing changes while [readOnly], while the session
 * cannot take requests or while a request is in flight ([requestIdle] false), and each setting needs the right the
 * agent states for it.
 */
internal fun agentSelectorSettings(
    overview: AgentOverview,
    viewerPubkeyHex: String?,
    readOnly: Boolean,
    requestIdle: Boolean,
): List<AgentSelectorSetting> {
    val canSend = !readOnly && overview.sessionCanSend && requestIdle
    return overview.body.settings.map { setting ->
        AgentSelectorSetting(setting, canSend && overview.body.rights.allowsChange(setting, viewerPubkeyHex))
    }
}
