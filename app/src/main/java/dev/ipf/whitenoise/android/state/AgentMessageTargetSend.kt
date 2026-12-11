package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.agent.addressedToAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Addresses outgoing group [text] to the chat's persisted targeted agent when the Agent shortcut is pinned and the
 * agent is still in the committed roster. Idempotent when [text] already mentions that agent, so both composer sends
 * and mounted dictation sends share the same rule.
 */
internal suspend fun WhiteNoiseAppState.addressGroupTextForAgent(
    controller: ConversationController,
    text: String,
): String {
    val targetHex =
        eligibleControllerTargetHex(
            controller = controller,
            pinned = ComposerShortcut.Agent in composerToolbarPreference.value.displayedShortcuts,
            storedHex =
                agentMessageTargetPreferences.targetPubkeyHex(
                    controller.conversationAccountRef,
                    controller.group.groupIdHex,
                ),
        ) ?: return text
    val npub = profiles.cachedNpub(targetHex) ?: withContext(Dispatchers.IO) { npubForDisplay(targetHex) }
    return addressedToAgent(text, npub)
}

/**
 * Addresses a detached dictation [text] to the chat's persisted targeted agent when the Agent shortcut is pinned,
 * the target is not the viewer, the chat is a group, and the target is still a group member.
 */
internal suspend fun WhiteNoiseAppState.addressDetachedDictationForAgent(
    accountRef: String,
    groupIdHex: String,
    text: String,
): String {
    val pinned = ComposerShortcut.Agent in composerToolbarPreference.value.displayedShortcuts
    val storedHex = if (pinned) agentMessageTargetPreferences.targetPubkeyHex(accountRef, groupIdHex) else null
    val viewerHex = accounts.firstOrNull { it.label == accountRef }?.accountIdHex
    if (storedHex == null || storedHex.equals(viewerHex, ignoreCase = true)) return text
    val stillTarget =
        runCatchingCancellable {
            marmotIo {
                val row = chatListRow(accountRef, groupIdHex)
                val members = groupMembers(accountRef, groupIdHex)
                isGroupMemberTarget(
                    targetHex = storedHex,
                    isDirect = row != null && GroupProjector.isDm(row.conversationKind, members.size, row.groupName),
                    membersLoaded = true,
                    members = members,
                )
            }
        }.getOrDefault(false)
    val npub =
        if (stillTarget) {
            profiles.cachedNpub(storedHex) ?: withContext(Dispatchers.IO) { npubForDisplay(storedHex) }
        } else {
            null
        }
    return addressedToAgent(text, npub)
}

internal fun eligibleControllerTargetHex(
    controller: ConversationController,
    pinned: Boolean,
    storedHex: String?,
): String? {
    val invalidState = !pinned || controller.isDirectConversation || controller.editingMessageId != null
    if (invalidState || storedHex == null) return null
    val isSelf = storedHex.equals(controller.conversationAccountIdHex, ignoreCase = true)
    val validMember =
        isGroupMemberTarget(
            targetHex = storedHex,
            isDirect = false,
            membersLoaded = controller.membersLoaded,
            members = controller.members,
        )
    return storedHex.takeIf { !isSelf && validMember }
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
