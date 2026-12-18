package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.agent.prependAgentMention

/** Warms the targeted agent's npub before dictation dispatch so mounted admission never suspends on cache miss. */
internal suspend fun warmAgentTargetNpub(controller: ConversationController?) {
    val targetHex = controller?.let { it.appState.currentControllerTargetHex(it) }
    if (controller != null && targetHex != null && controller.appState.profiles.cachedNpub(targetHex) == null) {
        controller.appState.resolveNpubForDisplay(targetHex)
    }
}

/**
 * Adds the saved group target only when neither a reply nor the native parser supplies an explicit agent recipient.
 * Returns null when the captured route cannot be resolved.
 */
@Suppress("ReturnCount") // Plain text, explicit recipients and unavailable native addressing have different outcomes.
internal suspend fun WhiteNoiseAppState.addressGroupTextForAgent(
    controller: ConversationController,
    text: String,
): String? {
    val targetHex = currentControllerTargetHex(controller) ?: return text
    if (text.isBlank()) return text
    if (!controller.hasAgentAddressingRoster()) return null
    val account = controller.conversationAccountRef ?: return null
    val members = controller.members
    val replySender = controller.replyingTo?.sender
    if (replySender != null && isExplicitAgentRecipient(account, targetHex, members, replySender)) return text
    val mentions = readAgentPromptMentions(text.trim()) ?: return null
    if (mentions.any { isExplicitAgentRecipient(account, targetHex, members, it) }) return text
    val npub = profiles.cachedNpub(targetHex) ?: resolveNpubForDisplay(targetHex)
    return npub.takeIf { it.isNotBlank() && currentControllerTargetHex(controller) == targetHex }
        ?.let { prependAgentMention(text, it) }
}

private fun ConversationController.hasAgentAddressingRoster(): Boolean = membersLoaded && members.isNotEmpty()

/** Captures the send route before a prompt can wait for address resolution, model admission or attachment consent. */
internal fun WhiteNoiseAppState.captureAgentPromptRoute(
    controller: ConversationController,
    hasRecipientPreview: Boolean = false,
): () -> Boolean {
    val account = controller.boundAccountRef
    val group = controller.group.groupIdHex
    val reply = controller.replySelectionVersion
    val editing = controller.editingMessageId
    val runtime = runtimeGeneration
    val activeAccount = activeAccountRef
    val target = currentControllerTargetHex(controller)
    val members = controller.members
    val membersLoaded = controller.membersLoaded
    val blocks = runtimeMirrors.blocks
    val blockRevision = blocks.revision
    val blockAccount = blocks.accountRef
    val knownAgentsRevision = knownAgentAccountsStore.revision.value
    return {
        val sameConversation =
            account == controller.boundAccountRef &&
                group == controller.group.groupIdHex &&
                runtime == runtimeGeneration &&
                activeAccount == activeAccountRef
        val sameAddressing =
            reply == controller.replySelectionVersion &&
                editing == controller.editingMessageId &&
                target == currentControllerTargetHex(controller)
        val sameAgentEligibility =
            (!hasRecipientPreview && target == null) ||
                (
                    members == controller.members &&
                        membersLoaded == controller.membersLoaded &&
                        blockRevision == blocks.revision &&
                        blockAccount == blocks.accountRef &&
                        knownAgentsRevision == knownAgentAccountsStore.revision.value
                )
        sameConversation && sameAddressing && sameAgentEligibility
    }
}

/** Revalidates the original send route after reading the model, leaving an altered draft available. */
internal suspend fun WhiteNoiseAppState.prepareAgentAddressedComposerPrompt(
    controller: ConversationController,
    progress: AgentRequestProgress,
    text: String,
    allowFollowUp: Boolean,
    composerPrompt: ComposerAgentPrompt? = null,
): AgentAddressedComposerPrompt? {
    val sameRoute = captureAgentPromptRoute(controller)
    val addressed = addressGroupTextForAgent(controller, text)
    if (addressed == null) {
        if (!controller.hasAgentAddressingRoster()) present(R.string.toast_send_membership_verifying)
        return null
    }
    val models =
        if (sameRoute()) {
            prepareMountedAgentModelPrompt(controller, progress, addressed, allowFollowUp, composerPrompt)
        } else {
            null
        }
    return models?.let { AgentAddressedComposerPrompt(addressed, it) }?.takeIf { sameRoute() }
}

/**
 * Addresses the attachment [caption] and validates any model choice before handing it to [send].
 * Publication checks again after upload. Plain captions with a cached agent npub and no tracked model choice
 * can hand off within the tap.
 */
internal fun WhiteNoiseAppState.sendAgentAddressedCaption(
    controller: ConversationController,
    caption: ComposerAgentPrompt,
    onResult: (Boolean) -> Unit,
    send: (caption: String) -> Unit,
) {
    launchMutation {
        var handedOff = false
        try {
            val progress = controller.retainedAgentRequestProgress()
            val prompt =
                prepareAgentAddressedComposerPrompt(
                    controller,
                    progress,
                    caption.text,
                    allowFollowUp = false,
                    composerPrompt = caption,
                ) ?: return@launchMutation
            handedOff = true
            send(prompt.text)
        } finally {
            if (!handedOff) onResult(false)
        }
    }
}

/**
 * The saved Agent target [controller]'s chat addresses, or null when its toolbar hides Agent or the target is not
 * eligible.
 */
internal fun WhiteNoiseAppState.currentControllerTargetHex(controller: ConversationController): String? =
    eligibleControllerTargetHex(
        controller = controller,
        pinned = agentShortcutPinned(controller.conversationAccountRef, controller.group.groupIdHex),
        storedHex =
            agentMessageTargetPreferences.targetPubkeyHex(
                controller.conversationAccountRef,
                controller.group.groupIdHex,
            ),
    )

/** The saved target only applies while the chat's Agent shortcut is shown. */
internal fun WhiteNoiseAppState.savedAgentMessageTarget(accountRef: String, groupIdHex: String): String? =
    agentMessageTargetPreferences
        .targetPubkeyHex(accountRef, groupIdHex)
        ?.takeIf { agentShortcutPinned(accountRef, groupIdHex) }

/** Applies the captured default to detached dictation if the native group has no explicitly addressed agent. */
@Suppress("ReturnCount") // Direct chats, blocked targets and missing evidence keep distinct outcomes.
internal suspend fun WhiteNoiseAppState.addressDetachedDictationForAgent(
    accountRef: String,
    groupIdHex: String,
    text: String,
    storedHex: String?,
    replyTarget: String?,
): String? {
    val viewerHex = accounts.firstOrNull { it.label == accountRef }?.accountIdHex
    if (storedHex == null || storedHex.equals(viewerHex, ignoreCase = true) || text.isBlank()) return text
    val blocks = runtimeMirrors.blocks
    if (blocks.isBlockedOrUnresolved(accountRef, storedHex)) return text
    val needsDefault =
        runCatchingCancellable {
            marmotIo {
                val row = chatListRow(accountRef, groupIdHex)
                val members = groupMembers(accountRef, groupIdHex)
                val isDirect = row != null && GroupProjector.isDm(row.conversationKind, members.size, row.groupName)
                isDetachedGroupMemberTarget(storedHex, row != null, isDirect, members)?.let { targetIsMember ->
                    fun isAddressedAgent(id: String) = isExplicitAgentRecipient(accountRef, storedHex, members, id)
                    targetIsMember &&
                        !agentPromptMentions(text.trim()).any(::isAddressedAgent) &&
                        (replyTarget == null || !isAddressedAgent(agentPromptReplySender(accountRef, groupIdHex, replyTarget)))
                }
            }
        }.getOrNull()
    if (blocks.isBlockedOrUnresolved(accountRef, storedHex) || needsDefault == false) return text
    if (needsDefault == null) return null
    val npub = profiles.cachedNpub(storedHex) ?: resolveNpubForDisplay(storedHex)
    if (blocks.isBlockedOrUnresolved(accountRef, storedHex)) return text
    return npub.takeIf(String::isNotBlank)?.let { prependAgentMention(text, it) }
}

private fun WhiteNoiseAppState.isExplicitAgentRecipient(
    accountRef: String,
    targetHex: String,
    members: List<AppGroupMemberRecordFfi>,
    id: String,
): Boolean =
    id.equals(targetHex, ignoreCase = true) ||
        (
            knownAgentAccountsStore.isKnownAgent(accountRef, id) &&
                members.any { it.memberIdHex.equals(id, ignoreCase = true) } &&
                !runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, id)
        )

/** Null means the required chat or membership data was unavailable. */
internal fun isDetachedGroupMemberTarget(
    targetHex: String,
    rowPresent: Boolean,
    isDirect: Boolean,
    members: List<AppGroupMemberRecordFfi>,
): Boolean? =
    if (!rowPresent || members.isEmpty()) {
        null
    } else {
        isGroupMemberTarget(targetHex, isDirect = isDirect, membersLoaded = true, members = members)
    }

internal fun eligibleControllerTargetHex(
    controller: ConversationController,
    pinned: Boolean,
    storedHex: String?,
): String? {
    val invalidState = !pinned || controller.isDirectConversation || controller.editingMessageId != null
    if (invalidState || storedHex == null) return null
    val isSelf = storedHex.equals(controller.conversationAccountIdHex, ignoreCase = true)
    val account = controller.conversationAccountRef
    val blocks = controller.appState.runtimeMirrors.blocks
    val blockedOrUnresolved = account == null || blocks.isBlockedOrUnresolved(account, storedHex)
    val validMember =
        isGroupMemberTarget(
            targetHex = storedHex,
            isDirect = false,
            membersLoaded = controller.membersLoaded,
            members = controller.members,
        )
    return storedHex.takeIf { !isSelf && !blockedOrUnresolved && validMember }
}

internal fun isGroupMemberTarget(
    targetHex: String,
    isDirect: Boolean,
    membersLoaded: Boolean,
    members: List<AppGroupMemberRecordFfi>,
): Boolean =
    when {
        isDirect -> false
        !membersLoaded || members.isEmpty() -> true
        else -> members.any { it.memberIdHex.equals(targetHex, ignoreCase = true) }
    }
