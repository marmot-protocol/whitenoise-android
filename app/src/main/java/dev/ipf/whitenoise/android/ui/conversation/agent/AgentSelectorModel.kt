package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting

/**
 * One agent as the composer's agent button and its menu show it. [status], [lab] and [session] stay null until a read
 * finds the agent's session; [loading] says that read is still to come.
 */
@Immutable
internal data class AgentSelectorEntry(
    val pubkeyHex: String,
    val name: String,
    val pictureUrl: String?,
    val status: AgentStatus?,
    val lab: AgentLab?,
    val settings: List<AgentSelectorSetting>,
    val loading: Boolean = false,
    val session: String? = null,
    /** The owner's name for this install of the agent, when its session gives one. */
    val label: String? = null,
    /** Names of the members who may prompt, when the agent lists some and the viewer is not among them. */
    val promptHolders: List<String> = emptyList(),
    /** True while the viewer's messages go to this agent, mentioning it first. */
    val targeted: Boolean = false,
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

/** A known agent of the chat, with its read overview once a read has found its session. */
@Immutable
internal data class AgentSelectorSlot(
    val pubkeyHex: String,
    val agent: AgentSelectorAgent?,
    val loading: Boolean,
)

/**
 * The composer's agent slots in button order: the [read] agents with sessions by urgency, then the rest of [agents].
 * A read agent no longer in [agents] is dropped at once instead of waiting for the next read.
 * An agent stays loading until a read of it succeeds; [settled] holds the lowercase keys of agents read so far.
 */
internal fun agentSelectorSlots(
    agents: List<String>,
    read: List<AgentSelectorAgent>,
    settled: Set<String>,
): List<AgentSelectorSlot> {
    val current = agents.mapTo(HashSet()) { it.lowercase() }
    val found =
        read
            .filter { it.overview.agentPubkeyHex.lowercase() in current }
            .byUrgency()
            .map { AgentSelectorSlot(it.overview.agentPubkeyHex, it, loading = false) }
    val seen = found.mapTo(HashSet()) { it.pubkeyHex.lowercase() }
    val rest =
        agents
            .filterNot { it.lowercase() in seen }
            .map { AgentSelectorSlot(it, null, loading = it.lowercase() !in settled) }
    return found + rest
}

/**
 * The agent and setting an open options page belongs to, found again in the current [entries]: null once the agent's
 * session has changed or the setting is gone or may no longer be changed.
 */
internal fun List<AgentSelectorEntry>.resolveSetting(
    agent: String,
    session: String?,
    setting: String,
): Pair<AgentSelectorEntry, AgentSessionSetting>? =
    firstOrNull { it.pubkeyHex.equals(agent, ignoreCase = true) && it.session == session }?.let { entry ->
        entry.settings.firstOrNull { it.setting.id == setting && it.opensOptions }?.let { entry to it.setting }
    }

/** The entries in the menu's [order] of agent keys, taken when it opened; agents that joined since come last. */
internal fun List<AgentSelectorEntry>.inMenuOrder(order: List<String>): List<AgentSelectorEntry> {
    val rank = order.withIndex().associate { (index, key) -> key.lowercase() to index }
    return sortedBy { rank[it.pubkeyHex.lowercase()] ?: Int.MAX_VALUE }
}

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
