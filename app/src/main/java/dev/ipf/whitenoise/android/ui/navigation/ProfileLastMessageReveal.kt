package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.MutableState
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.canonicalMessageId

/**
 * The open context for a conversation opened from the profile sheet. A group-context profile's
 * latest-message row supplies [focusMessageId] (#4892); every other profile action opens plainly.
 * The request id continues [previousFocusRequestId], the id series of the currently open context,
 * exactly like [MainShellStateHolder]'s list opens: a separate counter would collide with search
 * opens in the same mounted chat, and the focus effect would never rerun. Continuing the series
 * also lets the conversation land the same message again when the row is used twice.
 */
internal fun profileConversationOpenContext(
    focusMessageId: String?,
    previousFocusRequestId: Long,
): ConversationOpenContext =
    if (focusMessageId == null) {
        ConversationOpenContext()
    } else {
        ConversationOpenContext(
            focusMessageId = canonicalMessageId(focusMessageId),
            focusFromSearch = true,
            focusMessageRequestId = previousFocusRequestId + 1L,
        )
    }

/**
 * The shell's profile-sheet conversation open (#635, jump form #4892), extracted from MainShell
 * so the reveal above can ride along without growing that composable. [commitExplicitConversationOpen]
 * is MainShell's local nav-state commit, passed in because it owns the saveable nav state.
 */
internal fun MainShellStateHolder.profileOpenGroupAction(
    surfaceState: ConversationSurfaceState,
    chatListReturnHeadSnap: MutableState<ChatListReturnHeadSnapState>,
    commitExplicitConversationOpen: (String) -> Unit,
    clearPresentedProfile: () -> Unit,
): (ChatListItem, Boolean, String?) -> Unit =
    { item, justCreated, focusMessageId ->
        chatListReturnHeadSnap.value = openGroupFromProfileSheet(chatListReturnHeadSnap.value)
        commitExplicitConversationOpen(item.group.groupIdHex)
        // `justCreated` is true only for freshly-created DMs; group creation and
        // existing-DM opens pass false. Reuse that DM-only invariant for the
        // open-time subtitle hint (#998).
        selectedChatJustCreated.value = justCreated
        selectedChatOpenedAsDmHint.value = justCreated
        val target =
            conversationRoute(
                item,
                profileConversationOpenContext(
                    focusMessageId,
                    selectedChatOpenContext.value.focusMessageRequestId,
                ),
            )
        surfaceState.revealForProfileJump(this@profileOpenGroupAction, target, focusMessageId)
        dispatchShellNav(ShellNavEvent.OpenConversation(target))
        clearPresentedProfile()
    }

/** Whether a profile last-message jump must reveal the transcript and offer a return to group details. */
internal data class ProfileLastMessageReveal(
    val revealTranscript: Boolean,
    val returnToGroupDetails: Boolean,
)

/**
 * The roster case (#4892): the jump targets the conversation already open underneath group
 * details, so the transcript must be revealed and Back must return to those details. A bubble
 * profile (details closed), another chat, or a plain profile open needs neither.
 */
internal fun profileLastMessageReveal(
    current: ShellRoute.Conversation?,
    target: ShellRoute.Conversation,
    detailsOpen: Boolean,
    focusMessageId: String?,
): ProfileLastMessageReveal {
    val reveal =
        focusMessageId != null &&
            detailsOpen &&
            current?.isSameChat(target.accountRef, target.groupIdHex) == true
    return ProfileLastMessageReveal(revealTranscript = reveal, returnToGroupDetails = reveal)
}

/**
 * Reveals the transcript for a profile last-message jump before its conversation opens (#4892):
 * closes details/composer settings on the shared surface, arms the one-shot return to group
 * details, and drops any chat-details sub-screens first so the open cannot retain them.
 */
internal fun ConversationSurfaceState.revealForProfileJump(
    holder: MainShellStateHolder,
    target: ShellRoute.Conversation,
    focusMessageId: String?,
) {
    val decision =
        profileLastMessageReveal(
            current = conversationRoot(holder.shellNavigator.stack),
            target = target,
            detailsOpen = showDetails.value,
            focusMessageId = focusMessageId,
        )
    if (!decision.revealTranscript) return
    revealTranscript(holder)
    returnToGroupDetailsOnBack.value = true
}

/** Shows the open chat's transcript in place of its details, composer settings and chat-details sub-screens. */
internal fun ConversationSurfaceState.revealTranscript(holder: MainShellStateHolder) {
    showDetails.value = false
    showComposerSettings.value = false
    holder.dispatchShellNav(ShellNavEvent.CloseChatDetailsScreens)
}
