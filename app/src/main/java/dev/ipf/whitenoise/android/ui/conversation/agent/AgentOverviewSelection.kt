package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * What the overview sheet displays: either a loaded session [Overview] or an explicitly requested [Unavailable] agent.
 */
internal sealed interface AgentOverviewSelection {
    val agentPubkeyHex: String

    @Immutable
    data class Overview(
        val overview: AgentOverview,
    ) : AgentOverviewSelection {
        override val agentPubkeyHex: String get() = overview.agentPubkeyHex
    }

    @Immutable
    data class Unavailable(
        override val agentPubkeyHex: String,
    ) : AgentOverviewSelection
}

/**
 * Picks which agent the overview displays: the one with [selectedHex], or when none is chosen yet the first of
 * [overviews], then of the [working] agents without one. A chosen agent stays chosen when its overview is missing or
 * goes away. Another agent's page would put its Stop where the chosen agent's was.
 */
internal fun resolveAgentOverviewSelection(
    overviews: List<AgentOverview>,
    selectedHex: String?,
    working: List<String> = emptyList(),
): AgentOverviewSelection? {
    val shown = selectedHex ?: overviews.firstOrNull()?.agentPubkeyHex ?: working.firstOrNull() ?: return null
    return overviews
        .firstOrNull { it.agentPubkeyHex.equals(shown, ignoreCase = true) }
        ?.let { AgentOverviewSelection.Overview(it) }
        ?: AgentOverviewSelection.Unavailable(shown)
}

/**
 * The agents working on [turns] that have no overview in [overviews], because their sessions cannot be read. Their
 * order does not follow the turns, so no chip changes place when one ends.
 */
internal fun workingWithoutOverview(
    turns: List<AgentItem>,
    overviews: List<AgentOverview>,
): List<String> {
    val read = overviews.mapTo(HashSet()) { it.agentPubkeyHex.lowercase() }
    return turns.map { it.agentPubkeyHex }.filterNot { it.lowercase() in read }.sorted()
}

/** Every agent Agent details offers: those with an overview, those only [working], and the one in [selection]. */
internal fun shownOverviewAgents(
    overviews: List<AgentOverview>,
    working: List<String>,
    selection: AgentOverviewSelection?,
): List<String> =
    (overviews.map { it.agentPubkeyHex } + working + listOfNotNull(selection?.agentPubkeyHex))
        .distinctBy { it.lowercase() }

/**
 * What Agent details shows for [selectedHex]; see [resolveAgentOverviewSelection]. Null also when the chosen agent has
 * no overview and is not one of [allowedAgents]: it is not named any more, and no other agent's page takes its place
 * by itself. [overviews] hold allowed agents only.
 */
internal fun ConversationController.agentOverviewSelection(
    overviews: List<AgentOverview>,
    selectedHex: String?,
    working: List<String>,
): AgentOverviewSelection? =
    resolveAgentOverviewSelection(overviews, selectedHex, working)
        ?.takeIf { it is AgentOverviewSelection.Overview || allowedAgents(listOf(it.agentPubkeyHex)).isNotEmpty() }
