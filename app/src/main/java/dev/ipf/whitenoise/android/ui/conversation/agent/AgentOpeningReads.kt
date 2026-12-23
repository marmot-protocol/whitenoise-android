package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads the session of every agent this device knows in a chat that is starting to open, so the first composer the
 * chat shows has their exact models even when their session rows are older than the first page. Each read is published
 * as it lands, and the composer waits for them at most [AGENT_OPENING_BUDGET_MS]. In a chat without such an agent
 * nothing waits. The chat's changes are followed until its screen does so, or until the caller is cancelled.
 */
internal suspend fun ConversationController.openAgents() =
    coroutineScope {
        val opening = this
        val reads = agentTimeline.sessionReads
        reads.open(AGENT_OPENING_BUDGET_MS) {
            val agents = openingAgents()
            if (agents.isEmpty()) return@open
            watchOpeningAgents(opening)
            coroutineScope {
                agents.forEach { agent ->
                    launch {
                        val read = readAgentSession(agent)
                        // The screen's own reads look further, so one that has landed already is kept.
                        if (agent.lowercase() !in reads.latest) reads.finish(agent, read)
                    }
                }
            }
        }
    }

/**
 * The known agents of the roster, as the screen will list them. Waits for the roster and the viewer's block list,
 * since a chat opened without a cached roster, such as from a notification, reads it as it opens. An account that has
 * met no agents waits for neither.
 */
private suspend fun ConversationController.openingAgents(): List<String> {
    val known = appState.knownAgentAccountsStore.snapshot(conversationAccountRef)
    if (known == KnownAgentAccounts.None) return emptyList()
    return snapshotFlow {
        val blocks = appState.runtimeMirrors.blocks
        val ready = members.isNotEmpty() && blocks.accountRef == conversationAccountRef && blocks.revision != null
        if (ready) allowedAgents(rosterKnownAgents(members, conversationAccountIdHex, known)) else null
    }.filterNotNull().first()
}

/**
 * Follows the chat's changes in [scope] from before the first read until the screen's own stream takes over, so the
 * screen keeps the lookups made here instead of paging through the chat again. Returns once the stream is open or
 * could not be.
 */
private suspend fun ConversationController.watchOpeningAgents(scope: CoroutineScope) {
    val account = conversationAccountRef ?: return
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

/** How long a chat's composer waits for the first reads of its agents. */
internal const val AGENT_OPENING_BUDGET_MS = 250L

/** How long a chat that is opening is followed before its screen must have opened its own stream. */
internal const val AGENT_OPENING_WATCH_MS = 5_000L
