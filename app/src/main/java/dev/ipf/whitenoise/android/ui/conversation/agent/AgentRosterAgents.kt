package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts

/** A verified roster can exclude historical participants. An unverified roster cannot prove that they left. */
internal fun ConversationController.verifiedAgentRoster(): Set<String>? {
    if (!membersVerified) return null
    return members.mapTo(HashSet()) { it.memberIdHex.lowercase() }
}

/**
 * [found] without repeats, the viewer, blocked or unresolved accounts, or agents outside the verified roster: the only
 * agents this chat reads and shows.
 */
internal fun ConversationController.allowedAgents(found: List<String>): List<String> {
    val blocks = appState.runtimeMirrors.blocks
    val roster = verifiedAgentRoster()
    return found
        .distinctBy { it.lowercase() }
        .filter { roster == null || it.lowercase() in roster }
        .filterNot {
            it.equals(conversationAccountIdHex, ignoreCase = true) ||
                blocks.isBlockedOrUnresolved(conversationAccountRef, it)
        }
}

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
 * The chat's current members this device knows as agents, without blocked or unresolved ones. Agent controls start
 * from these as well as the agents in the loaded rows, so an agent whose rows are all older than the loaded timeline
 * keeps its controls, and an agent that leaves the roster drops out. Empty while the chat belongs to an account other
 * than the one whose known agents are provided.
 */
@Composable
internal fun rememberRosterAgents(controller: ConversationController): List<String> {
    val known = LocalKnownAgentAccounts.current
    val members = controller.members
    val viewer = controller.conversationAccountIdHex
    val account = controller.conversationAccountRef
    val sameAccount = account == controller.appState.activeAccountRef
    val roster =
        remember(known, members, viewer, sameAccount) {
            if (sameAccount) rosterKnownAgents(members, viewer, known) else emptyList()
        }
    // Read while composing so a block-list change recomposes the callers.
    val blocks = controller.appState.runtimeMirrors.blocks
    return roster.filterNot { blocks.isBlockedOrUnresolved(account, it) }
}
