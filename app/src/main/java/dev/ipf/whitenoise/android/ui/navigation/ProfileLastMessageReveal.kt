package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.MutableState
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.canonicalMessageId

/**
 * The open context for a conversation opened from the profile sheet. A group-context profile's
 * latest-message row supplies [focusMessageId] (#4892). An [existingDirectChat] opens with the same
 * initial transcript reveal as a Chats row.
 * The request id continues [previousFocusRequestId], the id series of the currently open context,
 * exactly like [MainShellStateHolder]'s list opens: a separate counter would collide with search
 * opens in the same mounted chat, and the focus effect would never rerun. Continuing the series
 * also lets the conversation land the same message again when the row is used twice.
 */
internal fun profileConversationOpenContext(
    focusMessageId: String?,
    previousFocusRequestId: Long,
    existingDirectChat: Boolean = false,
): ConversationOpenContext =
    if (focusMessageId == null) {
        ConversationOpenContext(chatListOpen = existingDirectChat)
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
                    existingDirectChat = !justCreated && item.isDm(),
                ),
            )
        surfaceState.revealForProfileOpen(this@profileOpenGroupAction, target, focusMessageId)
        dispatchShellNav(ShellNavEvent.OpenConversation(target))
        clearPresentedProfile()
    }

/** Transcript and Back behavior when a profile opens a conversation that is already selected. */
internal data class ProfileConversationReveal(
    val revealTranscript: Boolean,
    val returnToGroupDetails: Boolean,
)

/**
 * The shell retains a same-chat details stack. Reveal the transcript for an existing DM's Message
 * action, and preserve the return to details only for the focused roster jump (#4892).
 */
internal fun profileConversationReveal(
    current: ShellRoute.Conversation?,
    target: ShellRoute.Conversation,
    detailsOpen: Boolean,
    focusMessageId: String?,
): ProfileConversationReveal {
    val sameChat = current?.isSameChat(target.accountRef, target.groupIdHex) == true
    val rosterJump = sameChat && detailsOpen && focusMessageId != null
    return ProfileConversationReveal(
        revealTranscript = rosterJump || (sameChat && target.open.chatListOpen),
        returnToGroupDetails = rosterJump,
    )
}

/**
 * Reveals an already-selected transcript before its profile open can retain detail sub-screens.
 */
private fun ConversationSurfaceState.revealForProfileOpen(
    holder: MainShellStateHolder,
    target: ShellRoute.Conversation,
    focusMessageId: String?,
) {
    val decision =
        profileConversationReveal(
            current = conversationRoot(holder.shellNavigator.stack),
            target = target,
            detailsOpen = showDetails.value,
            focusMessageId = focusMessageId,
        )
    if (!decision.revealTranscript) return
    revealTranscript(holder)
    returnToGroupDetailsOnBack.value = decision.returnToGroupDetails
}

/**
 * Shows the transcript when [event] asks for the chat that is already open but hidden, or asks for it from another
 * section. The chat itself was asked for, not the details it was left on.
 */
internal fun MainShellStateHolder.revealRequestedTranscript(event: ShellNavEvent) {
    val target = event.requestedConversation ?: return
    val open = conversationRoot(shellNavigator.stack)
    if (open?.isSameChat(target.accountRef, target.groupIdHex) != true) return
    if (paneStops.conversationHidden || event is ShellNavEvent.JumpToConversation) revealOpenTranscript()
}

/** Brings the open chat back on its transcript when the list hides it. Beside the list the chat stays as it is. */
internal fun MainShellStateHolder.revealHiddenConversation() {
    if (!paneStops.conversationHidden) return
    revealOpenTranscript()
    paneStops.revealConversation()
}

/** Shows the open chat's transcript in place of whatever covers it. */
internal fun MainShellStateHolder.revealOpenTranscript() {
    paneStops.openSurface?.revealTranscript(this)
}

/** Shows the open chat's transcript in place of its details, composer settings and chat-details sub-screens. */
internal fun ConversationSurfaceState.revealTranscript(holder: MainShellStateHolder) {
    showDetails.value = false
    showComposerSettings.value = false
    holder.dispatchShellNav(ShellNavEvent.CloseChatDetailsScreens)
}
