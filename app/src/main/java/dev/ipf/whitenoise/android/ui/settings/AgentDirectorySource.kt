package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.AgentDirectoryEntry
import dev.ipf.whitenoise.android.state.AgentReads
import dev.ipf.whitenoise.android.state.TimelineAgentReadSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentDirectory
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.mergeForwardTargets
import dev.ipf.whitenoise.android.state.missingRetainedForwardTargetMemberGroupIds
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalMyAgents
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAccountWideGroups
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The agents in the active account's current chats while a screen shows them, or null until they were first worked out.
 * It covers the account's complete chat list and works off the main thread. Nothing of another account is returned.
 */
@Composable
internal fun rememberAgentDirectory(appState: WhiteNoiseAppState): List<AgentDirectoryEntry>? {
    val accountRef = appState.activeAccountRef ?: return null
    return key(accountRef, appState.runtimeGeneration) { agentDirectoryOf(appState, accountRef) }
}

/** Reads members only for chats that have none loaded, then works the list out off the main thread. */
@Composable
private fun agentDirectoryOf(
    appState: WhiteNoiseAppState,
    accountRef: String,
): List<AgentDirectoryEntry>? {
    val viewer = appState.activeAccount?.accountIdHex
    val known = LocalKnownAgentAccounts.current
    val mine = LocalMyAgents.current
    val holder = rememberProfileAccountWideGroups(appState, enabled = true)
    val accountWide = holder.current()
    val chatsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    val blocks = appState.runtimeMirrors.blocks.revision
    val controller = appState.groupPresentationChatsController?.takeIf { it.accountRef == accountRef }
    val chats =
        remember(controller, chatsRevision, rosterRevision, accountWide, blocks) {
            controller?.let { mergeForwardTargets(appState.forwardTargets(), accountWide.items()) }
        }
    val withoutMembers =
        remember(controller, chatsRevision, rosterRevision, accountWide) {
            controller?.missingRetainedForwardTargetMemberGroupIds().orEmpty() +
                accountWide.snapshot?.missingMemberGroupIds().orEmpty()
        }
    LaunchedEffect(holder, accountWide.snapshot, withoutMembers) {
        if (withoutMembers.isNotEmpty()) holder.readMembersLocally(withoutMembers)
    }
    val agents by
        produceState<List<AgentDirectoryEntry>?>(null, chats, viewer, known, mine) {
            if (chats != null) value = withContext(Dispatchers.Default) { agentDirectory(chats, viewer, known, mine) }
        }
    return agents
}

/** The reads of an open agents screen for the active account; another account or runtime starts new ones. */
@Composable
internal fun rememberAgentReads(appState: WhiteNoiseAppState): AgentReads? {
    val accountRef = appState.activeAccountRef
    val viewer = appState.activeAccount?.accountIdHex
    return remember(appState, accountRef, viewer, appState.runtimeGeneration) {
        if (accountRef == null || viewer == null) {
            null
        } else {
            AgentReads(TimelineAgentReadSource(appState, accountRef, viewer))
        }
    }
}
