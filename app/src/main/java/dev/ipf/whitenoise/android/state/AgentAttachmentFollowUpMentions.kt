package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi

/**
 * Extracts eligible group-agent npubs addressed by [addressedCaption] so follow-up chunks of a multi-message
 * attachment send keep reaching the same agent(s) without repeating the caption body.
 *
 * Returns `emptyList()` when no eligible group agent is addressed, or `null` when recipient lookup fails
 * (failed native mention read, unresolved block list for a mentioned agent, or failed npub lookup) so the caller
 * rejects the send and keeps the picks and caption in the composer instead of silently dropping follow-up mentions.
 */
@Suppress("ReturnCount") // Direct chats, blank captions and lookup failures have distinct outcomes.
internal suspend fun WhiteNoiseAppState.resolveFollowUpAgentMentions(
    controller: ConversationController,
    addressedCaption: String?,
): List<String>? {
    if (controller.isDirectConversation) return emptyList()
    val text = addressedCaption?.trim()?.takeIf(String::isNotBlank) ?: return emptyList()
    val account = controller.conversationAccountRef ?: return null
    val mentionedHexes = readAgentPromptMentions(text) ?: return null
    if (mentionedHexes.isEmpty()) return emptyList()
    val eligibleAgents = resolveEligibleFollowUpAgents(controller, account, mentionedHexes) ?: return null
    val npubs = mutableListOf<String>()
    for (hex in eligibleAgents) {
        val npub = (profiles.cachedNpub(hex) ?: resolveNpubForDisplay(hex)).takeIf(String::isNotBlank) ?: return null
        npubs += npub
    }
    return npubs.distinct()
}

/** Filters [mentionedHexes] to eligible unblocked group agents, or returns null when block state is unavailable. */
private fun WhiteNoiseAppState.resolveEligibleFollowUpAgents(
    controller: ConversationController,
    account: String,
    mentionedHexes: Set<String>,
): List<String>? {
    val targetHex = currentControllerTargetHex(controller)
    val members = controller.members
    val verified = controller.hasVerifiedRoster()
    val blocks = runtimeMirrors.blocks
    val selfHex = controller.conversationAccountIdHex
    val candidates =
        mentionedHexes
            .distinctBy { it.lowercase() }
            .filter { hex ->
                !hex.equals(selfHex, ignoreCase = true) &&
                    isEligibleFollowUpAgent(account, hex, targetHex, verified, members)
            }
    val eligible = mutableListOf<String>()
    for (hex in candidates) {
        when (blocks.automaticHoldFor(account, hex)) {
            null -> eligible += hex
            AutomaticAttachmentHold.BlockedSender -> Unit
            else -> return null
        }
    }
    return eligible
}

/** True when [hex] is either the active group target or a known agent present in the group roster. */
private fun WhiteNoiseAppState.isEligibleFollowUpAgent(
    account: String,
    hex: String,
    targetHex: String?,
    verified: Boolean,
    members: List<AppGroupMemberRecordFfi>,
): Boolean {
    val isTarget = targetHex != null && hex.equals(targetHex, ignoreCase = true)
    val isGroupAgent =
        knownAgentAccountsStore.isKnownAgent(account, hex) &&
            isGroupMemberTarget(hex, isDirect = false, membersLoaded = verified, members = members)
    return isTarget || isGroupAgent
}
