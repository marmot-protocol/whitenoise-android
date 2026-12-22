package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads the session of every agent in a chat that is about to show, so the first frame with the composer has their
 * exact models even when their session rows are older than the first page, [records]. Each read is published as it
 * lands. The caller bounds the wait, and the screen's own reads pick up any agent this one had to leave.
 */
internal suspend fun ConversationController.readOpeningAgents(records: List<TimelineMessageRecordFfi>) {
    val agents = openingAgents(records)
    if (agents.isEmpty()) return
    watchOpeningAgents()
    val reads = agentTimeline.sessionReads
    coroutineScope {
        agents.filter { it.lowercase() !in reads.latest }.forEach { agent ->
            launch { reads.finish(agent, readAgentSession(agent)) }
        }
    }
}

/**
 * The senders of agent rows among [records] and the roster's known agents, as the screen will list them. A chat opened
 * without a cached roster, such as from a notification, reads its roster beside this page, so an account that knows
 * agents waits for it.
 */
private suspend fun ConversationController.openingAgents(records: List<TimelineMessageRecordFfi>): List<String> {
    val known = withContext(Dispatchers.IO) { appState.knownAgentAccountsStore.snapshot(conversationAccountRef) }
    if (known != KnownAgentAccounts.None) snapshotFlow { members }.first { it.isNotEmpty() }
    val senders = records.filter { it.agentItem != null }.map { it.sender }
    return allowedAgents(senders + rosterKnownAgents(members, conversationAccountIdHex, known))
}

/**
 * Follows the chat's changes from before the first read until the screen's own stream takes over, so the screen keeps
 * the lookups made here instead of paging through the chat again. Returns once the stream is open or could not be.
 */
private suspend fun ConversationController.watchOpeningAgents() {
    val account = conversationAccountRef
    val scope = conversationScope
    if (account == null || scope == null) return
    if (appState.retainedConversationStates.agentHistory(account, group.groupIdHex).watched) return
    val opened = CompletableDeferred<Unit>()
    scope.launch {
        withTimeoutOrNull(AGENT_OPENING_WATCH_MS) {
            observeAgentSessionChanges(
                this@watchOpeningAgents,
                account,
                group.groupIdHex,
                Channel(Channel.CONFLATED),
                opened,
            )
        }
    }
    opened.await()
}

/** How long a chat that is opening is followed before its screen must have opened its own stream. */
internal const val AGENT_OPENING_WATCH_MS = 5_000L
