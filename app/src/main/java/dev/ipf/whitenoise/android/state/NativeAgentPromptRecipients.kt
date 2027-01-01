package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.GroupProjector

/** Resolves the model choices of a prompt's recipients from live native chat data and a queued prompt's reply. */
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
                        agentPromptReplySender(account, group, replyTarget)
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

/** Reads the sender of the exact reply event. A missing event cannot establish who the reply addresses. */
internal fun MarmotInterface.agentPromptReplySender(
    account: String,
    group: String,
    replyTarget: String,
): String = checkNotNull(messages(account, group, null, null).validRawMessage(replyTarget)).sender

/** Checks an explicitly retried text prompt inside the publication lock, after any emoji artwork upload. */
internal suspend fun ConversationController.admitComposerTextModel(
    account: String,
    text: String,
    replyTarget: String?,
): List<AgentModelChange> {
    val progress = retainedAgentRequestProgress()
    val groupId = group.groupIdHex
    val changes =
        appState.nativeAgentModelChangesForPrompt(progress, account, groupId, text, replyTarget)
            ?: throw AgentModelPromptHeld()
    return appState.admitAgentModelPrompt(progress, account, groupId, changes, allowFollowUp = false)
        ?: throw AgentModelPromptHeld()
}

private data class NativeAgentPromptRecipients(
    val direct: Boolean,
    val replySender: String?,
    val memberIds: Set<String>,
    val mentions: Set<String>,
)
