package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.GroupProjector

/** Resolves recipients from live native chat data and the reply captured by a queued prompt. */
internal suspend fun WhiteNoiseAppState.nativeAgentModelChoicesForPrompt(
    progress: AgentRequestProgress,
    account: String,
    group: String,
    text: String,
    replyTarget: String?,
): AgentModelPromptChoices? {
    if (progress.trackedModelAgents.isEmpty()) return AgentModelPromptChoices(emptySet(), emptyList())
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
        AgentModelPromptChoices(
            recipients.mentions,
            progress.modelChangesForPrompt(
                recipients.mentions,
                recipients.direct,
                recipients.replySender,
                recipients.memberIds,
            ),
        )
    }.getOrElse { refuseAgentModelPrompt() }
}

/** Reads the sender of the exact reply event. A missing event cannot establish who the reply addresses. */
internal fun MarmotInterface.agentPromptReplySender(
    account: String,
    group: String,
    replyTarget: String,
): String = checkNotNull(messages(account, group, null, null).validRawMessage(replyTarget)).sender

/** Rejects an automatic release if any of its current recipients or model identities changed. */
internal fun WhiteNoiseAppState.requireMatchingAgentModelChoices(
    expected: AgentModelPromptChoices?,
    actual: AgentModelPromptChoices,
) {
    if (expected?.matches(actual) == false) {
        refuseAgentModelPrompt()
        throw AgentModelPromptHeld()
    }
}

/** Checks a released or explicitly retried text prompt inside the publication lock, after any emoji artwork upload. */
internal suspend fun ConversationController.admitComposerTextModel(
    account: String,
    text: String,
    replyTarget: String?,
    expected: AgentModelPromptChoices?,
): List<AgentModelChange> {
    val progress = retainedAgentRequestProgress()
    val groupId = group.groupIdHex
    val choices =
        appState.nativeAgentModelChoicesForPrompt(progress, account, groupId, text, replyTarget)
            ?: throw AgentModelPromptHeld()
    appState.requireMatchingAgentModelChoices(expected, choices)
    return appState.admitAgentModelPrompt(progress, account, groupId, choices.models, allowFollowUp = false)
        ?: throw AgentModelPromptHeld()
}

/** Dictation uses the current native model selection and has no mounted composer release. */
internal suspend fun WhiteNoiseAppState.nativeAgentModelChangesForPrompt(
    progress: AgentRequestProgress,
    account: String,
    group: String,
    text: String,
    replyTarget: String?,
): List<AgentModelChange>? = nativeAgentModelChoicesForPrompt(progress, account, group, text, replyTarget)?.models

private data class NativeAgentPromptRecipients(
    val direct: Boolean,
    val replySender: String?,
    val memberIds: Set<String>,
    val mentions: Set<String>,
)
