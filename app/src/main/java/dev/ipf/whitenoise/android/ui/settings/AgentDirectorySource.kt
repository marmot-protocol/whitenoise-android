package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AgentDirectoryEntry
import dev.ipf.whitenoise.android.state.AgentHistoryScan
import dev.ipf.whitenoise.android.state.AgentReads
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.TimelineAgentReadSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentCandidates
import dev.ipf.whitenoise.android.state.agentDirectory
import dev.ipf.whitenoise.android.state.agentDirectoryChats
import dev.ipf.whitenoise.android.state.agentHistoryScan
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.missingRetainedForwardTargetMemberGroupIds
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.state.readRetainedPickerMembersLocally
import dev.ipf.whitenoise.android.ui.chats.newchat.rememberOffWindowRecipientRevision
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalMyAgents
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAccountWideGroups
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The agents in the active account's current chats while a screen shows them. It covers the account's complete chat
 * list and works off the main thread. Nothing of another account is returned. With [findMore] it also looks for agents
 * this device does not know yet. Those it found, and [agentIdHex] whose page is open, are in it even when the badges
 * no longer remember them.
 */
@Composable
internal fun rememberAgentDirectory(
    appState: WhiteNoiseAppState,
    findMore: Boolean = false,
    agentIdHex: String? = null,
): AgentDirectory {
    val accountRef = appState.activeAccountRef ?: return AgentDirectory()
    return key(accountRef, appState.runtimeGeneration) {
        val scan = remember { appState.agentHistoryScan(accountRef) }
        val badged = LocalKnownAgentAccounts.current
        val found = scan.agents
        val known = remember(badged, found, agentIdHex) { badged.with(found + setOfNotNull(agentIdHex)) }
        agentDirectoryOf(appState, accountRef, known, scan.takeIf { findMore })
    }
}

/** The [agents] found so far, null until the first look, and a [retry] while some chats or messages were not read. */
internal class AgentDirectory(
    val agents: List<AgentDirectoryEntry>? = null,
    val retry: (() -> Unit)? = null,
)

/**
 * Reads members only for chats that have none loaded, then works the list of [known] agents out off the main thread.
 * With [scan] it looks for more of them.
 */
@Composable
private fun agentDirectoryOf(
    appState: WhiteNoiseAppState,
    accountRef: String,
    known: KnownAgentAccounts,
    scan: AgentHistoryScan?,
): AgentDirectory {
    val viewer = appState.activeAccount?.accountIdHex
    val mine = LocalMyAgents.current
    val controller = appState.groupPresentationChatsController?.takeIf { it.accountRef == accountRef }
    // A chat that is not loaded can be renamed, left or joined without a change to the loaded rows.
    val offWindow = rememberOffWindowRecipientRevision(controller)
    val holder = rememberProfileAccountWideGroups(appState, enabled = true, refreshRevision = offWindow)
    val accountWide = holder.current()
    val chatsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    val blocks = appState.runtimeMirrors.blocks.revision
    val chats =
        remember(controller, chatsRevision, rosterRevision, accountWide, blocks) {
            controller?.agentDirectoryChats(accountWide.snapshot)
        }
    val withoutMembers =
        remember(controller, chatsRevision, rosterRevision, accountWide) {
            controller?.missingRetainedForwardTargetMemberGroupIds().orEmpty() +
                accountWide.snapshot?.missingMemberGroupIds().orEmpty()
        }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(holder, controller, accountWide.snapshot, withoutMembers, attempt) {
        when {
            withoutMembers.isEmpty() -> Unit
            // The loaded chats do not have to wait for the complete list, which may also fail.
            accountWide.snapshot == null -> controller?.readRetainedPickerMembersLocally(withoutMembers)
            else -> holder.readMembersLocally(withoutMembers)
        }
    }
    // Until then a chat that is not listed yet can have a newer report than the listed ones.
    val complete = accountWide.snapshot?.hasCurrentMembership == true && withoutMembers.isEmpty()
    val agents by
        produceState<List<AgentDirectoryEntry>?>(null, chats, viewer, known, mine, complete) {
            if (chats == null) return@produceState
            value = withContext(Dispatchers.Default) { agentDirectory(chats, viewer, known, mine, complete) }
        }
    val lookAgain = scan?.let { lookForMoreAgents(viewer, it, chats, known) }
    val chatsUnread = accountWide.readFailed || withoutMembers.any { it in accountWide.failedGroupIds }
    val retry: () -> Unit = {
        if (chatsUnread) {
            if (accountWide.snapshot == null) attempt++
            holder.readMembersLocally(withoutMembers, retry = true)
        }
        lookAgain?.invoke()
    }
    return AgentDirectory(agents, retry.takeIf { chatsUnread || lookAgain != null })
}

/**
 * Looks with [scan] through the stored messages of [chats] for agents that are not [known] yet, once there are chats.
 * Returns how to go on with that look while a part of the messages could not be read.
 */
@Composable
private fun lookForMoreAgents(
    viewer: String?,
    scan: AgentHistoryScan,
    chats: List<ChatListItem>?,
    known: KnownAgentAccounts,
): (() -> Unit)? {
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(chats, viewer, known, attempt, scan.gaps) {
        if (chats == null) return@LaunchedEffect
        val candidates = withContext(Dispatchers.Default) { agentCandidates(chats, viewer, known) }
        scan.look(chats, candidates)
    }
    val again: () -> Unit = { attempt++ }
    return again.takeIf { scan.failed }
}

/** Reads the chats again that could not be read, below the agents that were found. */
@Composable
internal fun AgentsRetryButton(onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.testTag("agents.retry")) { Text(stringResource(R.string.retry)) }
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

/** Runs [read] at once and then every minute while the screen is visible, because what an agent reported gets old. */
@Composable
internal fun RepeatedAgentRead(
    key: Any?,
    read: suspend () -> Unit,
) {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val visible = state.isAtLeast(Lifecycle.State.STARTED)
    LaunchedEffect(visible, key) {
        while (visible) {
            read()
            delay(AGENT_READ_INTERVAL_MS)
        }
    }
}

internal const val AGENT_READ_INTERVAL_MS = 60_000L
