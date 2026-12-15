package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.ui.markdownDocumentPromptProfileReferenceBech32s

/** Selects holds for recipients of the outgoing prompt, not the agent whose menu was open. */
internal fun AgentRequestProgress.modelChangesForPrompt(
    mentionedAgents: Set<String>,
    direct: Boolean,
    replySender: String?,
    members: Set<String>? = null,
): List<AgentModelChange> {
    val agents = trackedModelAgents
    if (agents.isEmpty()) return emptyList()
    val recipients =
        if (direct) {
            agents
        } else {
            mentionedAgents + listOfNotNull(replySender?.lowercase()) + agents.filter { answersUnaddressed(it) }
        }
    return recipients.filter { members == null || it in members }.mapNotNull(::modelChange)
}

/** Reads the agent's open session and active turn natively, or null when none is open. */
internal fun MarmotInterface.readAgentModelSession(
    account: String,
    group: String,
    agent: String,
): AgentModelSession? =
    latestAgentSession(account, group, agent)
        ?.currentAgentModelSession(latestAgentTurn(account, group, agent))

/** Selects prompt holds using verified chat membership and the current reply selection. */
internal fun ConversationController.modelChangesForPrompt(
    progress: AgentRequestProgress,
    mentionedAgents: Set<String>,
): List<AgentModelChange> {
    if (editingMessageId != null || progress.trackedModelAgents.isEmpty()) return emptyList()
    val eligible = members.takeIf { membersVerified }?.map { it.memberIdHex.lowercase() }?.toSet()
    return progress.modelChangesForPrompt(mentionedAgents, isDirectConversation, replyingTo?.sender, eligible)
}

/** Ordinary prompts skip native parsing unless their text could carry a Markdown profile reference. */
internal fun String.mayMentionAgent(): Boolean =
    contains("npub1") ||
        contains("nprofile1") ||
        '\\' in this ||
        '&' in this

/** Resolves parsed outgoing profile references, or returns null when the native read fails. */
internal suspend fun WhiteNoiseAppState.readAgentPromptMentions(text: String): Set<String>? =
    if (text.mayMentionAgent()) {
        runCatchingCancellable { marmotIo { agentPromptMentions(text) } }.getOrNull()
    } else {
        emptySet()
    }

/** The send transaction derives profile tags from the same native Markdown tokens and plaintext prefix. */
private fun MarmotInterface.agentPromptMentions(text: String): Set<String> {
    if (!text.mayMentionAgent()) return emptySet()
    return markdownDocumentPromptProfileReferenceBech32s(parseMarkdown(text))
        .mapNotNullTo(mutableSetOf()) { reference -> runCatching { accountIdHex(reference) }.getOrNull() }
}

/** Uses the outgoing recipient and keeps the reply owner pinned across native reads. */
@Suppress("ReturnCount")
internal suspend fun WhiteNoiseAppState.prepareMountedAgentModelPrompt(
    controller: ConversationController,
    progress: AgentRequestProgress,
    outgoing: String,
    allowFollowUp: Boolean,
): List<AgentModelChange>? {
    if (progress.trackedModelAgents.isEmpty() || controller.editingMessageId != null) return emptyList()
    val account = controller.boundAccountRef ?: return null
    val group = controller.group.groupIdHex
    val reply = controller.replySelectionVersion
    val admitted =
        withGroupCommitLock(account, group) {
            val mentions =
                if (controller.isDirectConversation) {
                    emptySet()
                } else {
                    readAgentPromptMentions(outgoing.trim()) ?: return@withGroupCommitLock refuseAgentModelPrompt()
                }
            val changes = controller.modelChangesForPrompt(progress, mentions)
            if (changes.any(progress::awaitingMountedModel)) return@withGroupCommitLock refuseAgentModelPrompt()
            admitAgentModelPrompt(progress, account, group, changes, allowFollowUp)
        }
    return admitted?.takeIf {
        controller.boundAccountRef == account &&
            controller.group.groupIdHex == group &&
            controller.replySelectionVersion == reply &&
            controller.editingMessageId == null
    }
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
        progress.expireModelChange(selected)
        if (progress.awaitingLiveModel(selected)) return refuseAgentModelPrompt()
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
    val awaiting = selected.eventId.takeIf { selected.status == AgentModelChangeStatus.Pending }
    val revision = progress.historyRevision
    val current =
        runCatchingCancellable {
            marmotIo {
                val history =
                    awaiting?.let { id ->
                        val replay = AgentRequestReplay(setOf(id), mapOf(id to selected))
                        agentNativeRequestHistory(account, group, listOf(selected.target), replay)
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

/** Tells the person to check the agent's model and leaves the draft unsent. */
internal fun WhiteNoiseAppState.refuseAgentModelPrompt(): Nothing? {
    present(R.string.agent_model_send_wait)
    return null
}

/** Resolves recipients from live native chat data and the reply captured by a queued prompt. */
internal suspend fun WhiteNoiseAppState.nativeAgentModelChangesForPrompt(
    progress: AgentRequestProgress,
    account: String,
    group: String,
    text: String,
    replyTarget: String?,
): List<AgentModelChange>? {
    if (progress.trackedModelAgents.isEmpty()) return emptyList()
    return runCatchingCancellable {
        val recipients =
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
                NativeAgentPromptRecipients(
                    direct = isDirect,
                    replySender = sender,
                    memberIds = members.map { it.memberIdHex.lowercase() }.toSet(),
                    mentions = if (isDirect) emptySet() else agentPromptMentions(text),
                )
            }
        progress.modelChangesForPrompt(
            recipients.mentions,
            recipients.direct,
            recipients.replySender,
            recipients.memberIds,
        )
    }.getOrElse { refuseAgentModelPrompt() }
}

private data class NativeAgentPromptRecipients(
    val direct: Boolean,
    val replySender: String?,
    val memberIds: Set<String>,
    val mentions: Set<String>,
)
