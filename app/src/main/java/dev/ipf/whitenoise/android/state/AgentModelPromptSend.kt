package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.OfficialAccounts

/** Selects holds for recipients of the outgoing prompt, not the agent whose menu was open. */
internal fun AgentRequestProgress.modelChangesForPrompt(
    text: String,
    direct: Boolean,
    replySender: String?,
    members: Set<String>? = null,
    resolveProfile: (String) -> String? = OfficialAccounts::canonicalHexKey,
): List<AgentModelChange> {
    val agents = trackedModelAgents
    if (agents.isEmpty()) return emptyList()
    val recipients =
        if (direct) {
            agents
        } else {
            AgentPromptMentions
                .findAll(text)
                .mapNotNull { resolveProfile(it.groupValues[1]) }
                .toSet() + listOfNotNull(replySender?.lowercase())
        }
    return recipients.filter { members == null || it in members }.mapNotNull(::modelChange)
}

internal fun MarmotInterface.readAgentModelSession(
    account: String,
    group: String,
    agent: String,
): AgentModelSession? =
    latestAgentSession(account, group, agent)
        ?.currentAgentModelSession(latestAgentTurn(account, group, agent))

internal fun ConversationController.modelChangesForPrompt(
    progress: AgentRequestProgress,
    outgoing: String,
): List<AgentModelChange> {
    if (editingMessageId != null || progress.trackedModelAgents.isEmpty()) return emptyList()
    val eligible = members.takeIf { membersVerified }?.map { it.memberIdHex.lowercase() }?.toSet()
    return progress.modelChangesForPrompt(outgoing, isDirectConversation, replyingTo?.sender, eligible, appState::profileReferenceAccountIdHex)
}

/** Revalidates the live session and returns the choices a durably accepted fresh prompt can consume. */
@Suppress("ReturnCount") // The send remains unaccepted on any missing or changed recipient choice.
internal suspend fun WhiteNoiseAppState.admitAgentModelPrompt(
    progress: AgentRequestProgress,
    account: String,
    group: String,
    changes: List<AgentModelChange>,
    allowFollowUp: Boolean,
): List<AgentModelChange>? {
    if (changes.isEmpty()) return emptyList()
    val oneExplicitFollowUp = allowFollowUp && changes.size == 1
    val settled = mutableListOf<AgentModelChange>()
    for (selected in changes) {
        val session = resolveModelPromptSession(progress, account, group, selected) ?: return refuseAgentModelPrompt()
        val change =
            progress.modelChange(selected.target.agent)?.takeIf { it.samePromptChoice(selected) }
                ?: return refuseAgentModelPrompt()
        if (!change.allowsPrompt(session, oneExplicitFollowUp)) return refuseAgentModelPrompt()
        settled.add(change)
    }
    if (settled.any { progress.modelChange(it.target.agent) != it }) return refuseAgentModelPrompt()
    val followUp = settled.singleOrNull()?.takeIf { it.followUpTurnRowId != null }
    if (followUp != null) {
        progress.setModelFollowUp(followUp, null)
        return emptyList()
    }
    return settled
}

/** Detached dictation may send after the visible settlement observer has left the chat. */
private suspend fun WhiteNoiseAppState.resolveModelPromptSession(
    progress: AgentRequestProgress,
    account: String,
    group: String,
    selected: AgentModelChange,
): AgentModelSession? {
    progress.expireModelChange(selected)
    val awaiting = selected.eventId.takeIf { selected.status == AgentModelChangeStatus.Pending }
    val revision = progress.historyRevision
    val current =
        runCatchingCancellable {
            marmotIo {
                val history =
                    awaiting?.let { id ->
                        agentNativeRequestHistory(account, group, listOf(selected.target), setOf(id))
                    }
                readAgentModelSession(account, group, selected.target.agent) to history
            }
        }.getOrNull() ?: return null
    val (session, history) = current
    if (history != null) progress.reconcileHistory(history, listOf(selected.target), revision)
    val latest = progress.modelChange(selected.target.agent)
    if (latest != null && latest.token == selected.token) progress.observeModelSession(latest, session)
    return session
}

private fun WhiteNoiseAppState.refuseAgentModelPrompt(): Nothing? {
    present(R.string.agent_model_send_wait)
    return null
}

/** Resolves a detached dictation's direct peer or explicit group recipients from current native chat data. */
internal suspend fun WhiteNoiseAppState.detachedDictationAgentModelChanges(
    progress: AgentRequestProgress,
    account: String,
    group: String,
    text: String,
    replyTarget: String?,
): List<AgentModelChange>? {
    if (progress.trackedModelAgents.isEmpty()) return emptyList()
    return runCatchingCancellable {
        val (direct, replySender, memberIds) =
            marmotIo {
                val row = checkNotNull(chatListRow(account, group))
                val members = groupMembers(account, group)
                val isDirect = GroupProjector.isDm(row.conversationKind, members.size, row.groupName)
                val sender =
                    if (isDirect || replyTarget == null) {
                        null
                    } else {
                        checkNotNull(messages(account, group, null, null).validRawMessage(replyTarget)).sender
                    }
                Triple(isDirect, sender, members.map { it.memberIdHex.lowercase() }.toSet())
            }
        progress.modelChangesForPrompt(text, direct, replySender, memberIds, ::profileReferenceAccountIdHex)
    }.getOrElse { refuseAgentModelPrompt() }
}

private val AgentPromptMentions = Regex("(?<![A-Za-z0-9])(?:@|nostr:)((?:npub|nprofile)1[A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
