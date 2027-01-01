package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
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
 * When [allowBlank] is true (staged attachment sends), a blank caption with an active group target resolves to
 * `"@$agentNpub"`. Returns null when the captured route cannot be resolved.
 */
@Suppress("ReturnCount") // Plain text, explicit recipients and unavailable native addressing have different outcomes.
internal suspend fun WhiteNoiseAppState.addressGroupTextForAgent(
    controller: ConversationController,
    text: String,
    allowBlank: Boolean = false,
): String? {
    val targetHex = currentControllerTargetHex(controller) ?: return text
    if (!allowBlank && text.isBlank()) return text
    if (!controller.hasVerifiedRoster()) return null
    val account = controller.conversationAccountRef ?: return null
    val members = controller.members
    val replySender = controller.replyingTo?.sender
    if (replySender != null && isExplicitAgentRecipient(account, targetHex, members, replySender)) return text
    val mentions = if (text.isBlank()) emptySet() else readAgentPromptMentions(text.trim()) ?: return null
    if (mentions.any { isExplicitAgentRecipient(account, targetHex, members, it) }) return text
    val npub = profiles.cachedNpub(targetHex) ?: resolveNpubForDisplay(targetHex)
    return npub
        .takeIf { it.isNotBlank() && currentControllerTargetHex(controller) == targetHex }
        ?.let { prependAgentMention(text, it) }
}

/** A cached roster can omit a newly joined agent or still include an agent that left. */
internal fun ConversationController.hasVerifiedRoster() = membersVerified && membersLoaded && members.isNotEmpty()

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
    val addressingRosterReady = controller.hasVerifiedRoster()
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
                        addressingRosterReady == controller.hasVerifiedRoster() &&
                        blockRevision == blocks.revision &&
                        blockAccount == blocks.accountRef &&
                        knownAgentsRevision == knownAgentAccountsStore.revision.value
                )
        sameConversation && sameAddressing && sameAgentEligibility
    }
}

/** Revalidates the original send route after reading the model, leaving an altered draft available. */
@Suppress("LongParameterList") // Controller, progress, text, follow-up flag, prompt capture and blank-caption option.
internal suspend fun WhiteNoiseAppState.prepareAgentAddressedComposerPrompt(
    controller: ConversationController,
    progress: AgentRequestProgress,
    text: String,
    allowFollowUp: Boolean,
    composerPrompt: ComposerAgentPrompt? = null,
    allowBlank: Boolean = false,
): AgentAddressedComposerPrompt? {
    val sameRoute = captureAgentPromptRoute(controller)
    val addressed = addressGroupTextForAgent(controller, text, allowBlank = allowBlank)
    if (addressed == null) {
        if (!controller.hasVerifiedRoster()) present(R.string.toast_send_membership_verifying)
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
                    allowBlank = true,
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
internal fun WhiteNoiseAppState.savedAgentMessageTarget(
    accountRef: String,
    groupIdHex: String,
): String? =
    agentMessageTargetPreferences
        .targetPubkeyHex(accountRef, groupIdHex)
        ?.takeIf { agentShortcutPinned(accountRef, groupIdHex) }

/** Recognizes a saved target or an eligible agent in the committed group roster. */
internal fun WhiteNoiseAppState.isExplicitAgentRecipient(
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

/** Filters the saved target for this conversation, including membership and block state. */
internal fun eligibleControllerTargetHex(
    controller: ConversationController,
    pinned: Boolean,
    storedHex: String?,
    includeWhileEditing: Boolean = false,
): String? {
    val editing = !includeWhileEditing && controller.editingMessageId != null
    val invalidState = !pinned || controller.isDirectConversation || editing
    if (invalidState || storedHex == null) return null
    val isSelf = storedHex.equals(controller.conversationAccountIdHex, ignoreCase = true)
    val account = controller.conversationAccountRef
    val blocks = controller.appState.runtimeMirrors.blocks
    val blockedOrUnresolved = account == null || blocks.isBlockedOrUnresolved(account, storedHex)
    val validMember =
        isGroupMemberTarget(
            targetHex = storedHex,
            isDirect = false,
            membersLoaded = controller.hasVerifiedRoster(),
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
