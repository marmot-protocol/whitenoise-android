package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.agent.addressedToAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Warms the targeted agent's npub before dictation dispatch so mounted admission never suspends on cache miss. */
internal suspend fun warmAgentTargetNpub(controller: ConversationController?) {
    val targetHex = controller?.let { it.appState.currentControllerTargetHex(it) }
    if (controller != null && targetHex != null && controller.appState.profiles.cachedNpub(targetHex) == null) {
        withContext(Dispatchers.IO) { controller.appState.npubForDisplay(targetHex) }
    }
}

/**
 * Addresses outgoing group [text] to the chat's persisted targeted agent when the Agent shortcut is pinned and the
 * agent is still in the committed roster. Idempotent when [text] already mentions that agent, so both composer sends
 * and mounted dictation sends share the same rule.
 */
internal suspend fun WhiteNoiseAppState.addressGroupTextForAgent(
    controller: ConversationController,
    text: String,
): String {
    val targetHex = currentControllerTargetHex(controller) ?: return text
    val cached = profiles.cachedNpub(targetHex)
    val npub =
        if (cached != null) {
            cached
        } else {
            val resolved = withContext(Dispatchers.IO) { npubForDisplay(targetHex) }
            resolved.takeIf { currentControllerTargetHex(controller) == targetHex }
        }
    return addressedToAgent(text, npub)
}

/** Captures the send route before a prompt can wait for address resolution, model admission or attachment consent. */
internal fun WhiteNoiseAppState.captureAgentPromptRoute(controller: ConversationController): () -> Boolean {
    val account = controller.boundAccountRef
    val group = controller.group.groupIdHex
    val reply = controller.replySelectionVersion
    val editing = controller.editingMessageId
    val runtime = runtimeGeneration
    val target = currentControllerTargetHex(controller)
    return {
        val sameConversation =
            account == controller.boundAccountRef &&
                group == controller.group.groupIdHex &&
                runtime == runtimeGeneration
        val sameAddressing =
            reply == controller.replySelectionVersion &&
                editing == controller.editingMessageId &&
                target == currentControllerTargetHex(controller)
        sameConversation && sameAddressing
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
 * Publication checks again after upload. With no tracked choice and the agent's npub cached, the handoff happens
 * within the tap.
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

/**
 * Addresses a detached dictation [text] to the chat's persisted targeted agent when the Agent shortcut is pinned,
 * the target is not the viewer, the chat is a group, and the target is still a group member.
 */
internal suspend fun WhiteNoiseAppState.addressDetachedDictationForAgent(
    accountRef: String,
    groupIdHex: String,
    text: String,
): String {
    val pinned = agentShortcutPinned(accountRef, groupIdHex)
    val storedHex = if (pinned) agentMessageTargetPreferences.targetPubkeyHex(accountRef, groupIdHex) else null
    val viewerHex = accounts.firstOrNull { it.label == accountRef }?.accountIdHex
    val blockedOrUnresolved =
        storedHex != null && runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, storedHex)
    if (storedHex == null || storedHex.equals(viewerHex, ignoreCase = true) || blockedOrUnresolved) return text
    val stillTarget =
        runCatchingCancellable {
            marmotIo {
                val row = chatListRow(accountRef, groupIdHex)
                val members = groupMembers(accountRef, groupIdHex)
                isDetachedGroupMemberTarget(
                    targetHex = storedHex,
                    rowPresent = row != null,
                    isDirect = row != null && GroupProjector.isDm(row.conversationKind, members.size, row.groupName),
                    members = members,
                )
            }
        }.getOrDefault(false)
    val stillAllowed = stillTarget && !runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, storedHex)
    val resolvedNpub =
        if (stillAllowed) {
            profiles.cachedNpub(storedHex) ?: withContext(Dispatchers.IO) { npubForDisplay(storedHex) }
        } else {
            null
        }
    val npub = resolvedNpub.takeIf { !runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, storedHex) }
    return addressedToAgent(text, npub)
}

internal fun isDetachedGroupMemberTarget(
    targetHex: String,
    rowPresent: Boolean,
    isDirect: Boolean,
    members: List<AppGroupMemberRecordFfi>,
): Boolean =
    if (!rowPresent || members.isEmpty()) {
        false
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
