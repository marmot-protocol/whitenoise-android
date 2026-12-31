package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ProfileAccountWideGroups
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.mergeForwardTargets
import dev.ipf.whitenoise.android.state.missingRetainedForwardTargetMemberGroupIds
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.ui.profile.LocalAccountWideChats
import dev.ipf.whitenoise.android.ui.profile.ProfileAccountWideGroupsHolder
import dev.ipf.whitenoise.android.ui.profile.personSharedGroupsForProfile
import dev.ipf.whitenoise.android.ui.profile.rememberAccountWideChats
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAccountWideGroups

/**
 * The active account's chats as an open invitation needs them, including chats the retained chat-list window
 * does not hold. [settled] is false until the chat list and every readable member list are in; a count taken
 * before that could be too low.
 */
@Immutable
internal data class InviteAccountChats(
    val chats: List<ChatListItem> = emptyList(),
    val missingMemberGroupIds: Set<String> = emptySet(),
    val sharedGroupCount: Int? = null,
    val settled: Boolean = false,
)

/**
 * Reads the account's complete chat list from local storage while an invitation is on screen, then the member
 * lists it is missing; nobody's profile is requested. With [enabled] false it reads nothing and returns no
 * chats. Once a result has settled it is returned until the next one settles, so reading again does not blank
 * the card. It is kept only for the same account, runtime and inviter, and dropped when the chat list cannot be
 * read again, because it could still count a group the account has left.
 */
@Composable
internal fun rememberInviteAccountChats(
    appState: WhiteNoiseAppState,
    inviterHex: String?,
    enabled: Boolean,
): InviteAccountChats {
    val holder = LocalAccountWideChats.current ?: rememberProfileAccountWideGroups(appState, enabled)
    val accountWide = holder.current()
    val accountRef = appState.activeAccountRef
    val chatsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    val result =
        remember(inviterHex, enabled, accountRef, chatsRevision, rosterRevision, accountWide) {
            if (enabled) appState.inviteAccountChats(inviterHex, accountWide) else InviteAccountChats()
        }
    LaunchedEffect(holder, accountWide.snapshot, result.missingMemberGroupIds) {
        if (result.missingMemberGroupIds.isNotEmpty()) holder.readMembersLocally(result.missingMemberGroupIds)
    }
    val lastSettled = remember(holder, inviterHex, enabled) { LastSettledInviteChats() }
    SideEffect {
        when {
            result.settled -> lastSettled.value = result
            accountWide.readFailed -> lastSettled.value = null
        }
    }
    val kept = lastSettled.value.takeUnless { result.settled || accountWide.readFailed }
    return kept ?: result
}

/** The complete chat list that [controller]'s open invitation shares between its context card and its warning. */
@Composable
internal fun rememberInviteChatList(controller: ConversationController): ProfileAccountWideGroupsHolder? {
    if (!controller.inviteBlocksHistory) return null
    val appState = controller.appState
    return rememberAccountWideChats(appState, controller.boundAccountRef ?: appState.activeAccountRef)
}

/** Holds the newest settled result of one account, runtime and inviter. */
private class LastSettledInviteChats {
    var value: InviteAccountChats? = null
}

/** Projects the loaded chats and those [accountWide] adds; a member list that failed to load no longer holds it up. */
internal fun WhiteNoiseAppState.inviteAccountChats(
    inviterHex: String?,
    accountWide: ProfileAccountWideGroups,
): InviteAccountChats {
    val controller =
        groupPresentationChatsController?.takeIf { it.accountRef == activeAccountRef } ?: return InviteAccountChats()
    val snapshot = accountWide.snapshot?.takeIf { it.hasCurrentMembership }
    val missing =
        controller.missingRetainedForwardTargetMemberGroupIds() + snapshot?.missingMemberGroupIds().orEmpty()
    val settled = snapshot != null && accountWide.failedGroupIds.containsAll(missing)
    return InviteAccountChats(
        chats = mergeForwardTargets(forwardTargets(), accountWide.items()),
        missingMemberGroupIds = missing,
        sharedGroupCount =
            inviterHex
                ?.takeIf { settled }
                ?.let { resolvedSharedGroupCount(personSharedGroupsForProfile(it, accountWide)) },
        settled = settled,
    )
}
