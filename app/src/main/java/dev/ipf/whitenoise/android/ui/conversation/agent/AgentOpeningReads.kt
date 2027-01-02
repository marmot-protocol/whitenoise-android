package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.isVisibleConversationRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads the session of every agent in a chat that is starting to open, so each one's first entry in the composer has
 * its exact model even when its session row is older than the first page. The composer waits at most
 * [openingBudgetMillis] for the agents this device knows. One that only the first page makes known is listed once it
 * is read, at most [AGENT_OPENING_BUDGET_MS] later, and holds back neither the page nor the composer. In a chat without
 * agents nothing waits. A chat that is loaded again reads only agents without a read. The chat's changes are followed
 * until its screen does so, or until the caller is cancelled.
 */
internal suspend fun ConversationController.openAgents() =
    coroutineScope {
        val opening = this
        val reads = agentTimeline.sessionReads
        launch(start = CoroutineStart.UNDISPATCHED) {
            reads.open(openingBudgetMillis()) {
                val agents = openingAgents()
                reads.expect(agents)
                readOpeningAgents(agents, opening)
            }
        }
        reads.openPage(AGENT_OPENING_BUDGET_MS, ::firstPageAgents) { readOpeningAgents(it, opening) }
    }

/** Reads those of [agents] that have no read yet, each published as it lands, while [scope] follows the chat. */
private suspend fun ConversationController.readOpeningAgents(
    agents: List<String>,
    scope: CoroutineScope,
) {
    val reads = agentTimeline.sessionReads
    val unread = agents.filter { it.lowercase() !in reads.latest }
    if (unread.isEmpty()) return
    watchOpeningAgents(scope)
    coroutineScope {
        unread.forEach { agent ->
            launch {
                val read = readAgentSession(agent)
                // The screen's own reads look further, so one that has landed already is kept.
                if (agent.lowercase() !in reads.latest) reads.finish(agent, read)
            }
        }
    }
}

/**
 * How long the composer waits for the chat's first agent reads. Not at all when a failed load left messages on screen,
 * since the composer has been below them, and loading the chat again must not take it away.
 */
private fun ConversationController.openingBudgetMillis(): Long {
    val composerShown = hasPublishedAuthoritativeTimeline && timeline.any { isVisibleConversationRow(it) }
    return if (composerShown) 0L else AGENT_OPENING_BUDGET_MS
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
        val ready = members.isNotEmpty() && hasReadBlockList
        if (ready) allowedAgents(rosterKnownAgents(members, conversationAccountIdHex, known)) else null
    }.filterNotNull().first()
}

/**
 * The agents of the chat's first page that the composer does not list yet, because this device had not met them, or
 * the cached roster did not have them. Waits for that page and the viewer's block list. None in a chat that has loaded
 * without agent rows.
 */
private suspend fun ConversationController.firstPageAgents(): List<String> =
    snapshotFlow {
        val senders = agentTimeline.rows.map { it.source.sender }
        when {
            senders.isNotEmpty() && hasReadBlockList -> allowedAgents(senders)
            senders.isEmpty() && hasPublishedAuthoritativeTimeline && !isLoading -> emptyList()
            else -> null
        }
    }.filterNotNull().first().filterNot(agentTimeline.sessionReads::lists)

/** Whether the viewer's block list has been read, before which no agent is shown. */
private val ConversationController.hasReadBlockList: Boolean
    get() {
        val blocks = appState.runtimeMirrors.blocks
        return blocks.accountRef == conversationAccountRef && blocks.revision != null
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

/** Runs [read] to its end, and [release] once it has ended, was cancelled or has taken [budgetMillis]. */
internal suspend fun runReleasing(
    budgetMillis: Long,
    release: () -> Unit,
    read: suspend () -> Unit,
) {
    try {
        coroutineScope {
            val reading = launch(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { read() } }
            if (reading.isActive) withTimeoutOrNull(budgetMillis) { reading.join() }
            release()
        }
    } finally {
        release()
    }
}

/** How long a chat's composer, or an agent's entry in it, waits for the first reads. */
internal const val AGENT_OPENING_BUDGET_MS = 250L

/** How long a chat that is opening is followed before its screen must have opened its own stream. */
internal const val AGENT_OPENING_WATCH_MS = 5_000L
