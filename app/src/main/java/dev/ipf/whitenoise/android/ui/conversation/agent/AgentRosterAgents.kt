package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts

/** The keys of [members] this device knows as agents, in roster order, without [viewerHex]. */
internal fun rosterKnownAgents(
    members: List<AppGroupMemberRecordFfi>,
    viewerHex: String?,
    knownAgents: KnownAgentAccounts,
): List<String> =
    members
        .map { it.memberIdHex }
        .filter { !it.equals(viewerHex, ignoreCase = true) && knownAgents.contains(it) }

/**
 * The chat's current members this device knows as agents. Agent controls start from these as well as the agents in
 * the loaded rows, so an agent whose rows are all older than the loaded timeline keeps its controls, and an agent that
 * leaves the roster drops out. Callers still filter blocked and unresolved agents. Empty while the chat belongs to an
 * account other than the one whose known agents are provided.
 */
@Composable
internal fun rememberRosterAgents(controller: ConversationController): List<String> {
    val known = LocalKnownAgentAccounts.current
    val members = controller.members
    val viewer = controller.conversationAccountIdHex
    val sameAccount = controller.conversationAccountRef == controller.appState.activeAccountRef
    return remember(known, members, viewer, sameAccount) {
        if (sameAccount) rosterKnownAgents(members, viewer, known) else emptyList()
    }
}
