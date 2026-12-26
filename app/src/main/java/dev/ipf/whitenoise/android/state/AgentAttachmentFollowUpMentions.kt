package dev.ipf.whitenoise.android.state

/**
 * Extracts eligible group-agent npubs addressed by [addressedCaption] so follow-up chunks of a multi-message
 * attachment send keep reaching the same agent(s) without repeating the caption body.
 */
@Suppress("ReturnCount") // Direct chats, blank captions and unaddressed sends each return empty immediately.
internal suspend fun WhiteNoiseAppState.resolveFollowUpAgentMentions(
    controller: ConversationController,
    addressedCaption: String?,
): List<String> {
    if (controller.isDirectConversation) return emptyList()
    val text = addressedCaption?.trim()?.takeIf(String::isNotBlank) ?: return emptyList()
    val account = controller.conversationAccountRef ?: return emptyList()
    val targetHex = currentControllerTargetHex(controller)
    val mentionedHexes = readAgentPromptMentions(text) ?: return emptyList()
    if (mentionedHexes.isEmpty()) return emptyList()
    val members = controller.members
    val verified = controller.hasVerifiedRoster()
    val blocks = runtimeMirrors.blocks
    val selfHex = controller.conversationAccountIdHex
    val eligibleAgents =
        mentionedHexes
            .filter { hex ->
                val isTarget = targetHex != null && hex.equals(targetHex, ignoreCase = true)
                val isGroupAgent =
                    knownAgentAccountsStore.isKnownAgent(account, hex) &&
                        isGroupMemberTarget(hex, isDirect = false, membersLoaded = verified, members = members)
                !hex.equals(selfHex, ignoreCase = true) &&
                    !blocks.isBlockedOrUnresolved(account, hex) &&
                    (isTarget || isGroupAgent)
            }.distinctBy { it.lowercase() }
    return eligibleAgents
        .mapNotNull { hex -> (profiles.cachedNpub(hex) ?: resolveNpubForDisplay(hex)).takeIf(String::isNotBlank) }
        .distinct()
}
