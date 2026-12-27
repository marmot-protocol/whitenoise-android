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
        val returnsToDetails = surfaceState.revealForProfileOpen(this@profileOpenGroupAction, target, focusMessageId)
        dispatchShellNav(ShellNavEvent.OpenConversation(target))
        // Only now, since bringing back a hidden chat forgets the return an earlier jump left pending.
        if (returnsToDetails) surfaceState.returnToGroupDetailsOnBack.value = true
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
 * Reveals an already-selected transcript before its profile open can retain detail sub-screens. Returns whether Back
 * then goes to the details it covered.
 */
private fun ConversationSurfaceState.revealForProfileOpen(
    holder: MainShellStateHolder,
    target: ShellRoute.Conversation,
    focusMessageId: String?,
): Boolean {
    val decision =
        profileConversationReveal(
            current = conversationRoot(holder.shellNavigator.stack),
            target = target,
            detailsOpen = showDetails.value,
            focusMessageId = focusMessageId,
        )
    if (!decision.revealTranscript) return false
    revealTranscript(holder)
    returnToGroupDetailsOnBack.value = false
    return decision.returnToGroupDetails
}

/**
 * Shows the transcript when [event] asks for the chat that is already open but hidden, or jumps to a message in it. The
 * chat itself was asked for, not the details it was left on. A visible chat asked for without a message stays as it is.
 */
internal fun MainShellStateHolder.revealRequestedTranscript(event: ShellNavEvent) {
    val target = event.requestedConversation ?: return
    val open = conversationRoot(shellNavigator.stack)
    if (open?.isSameChat(target.accountRef, target.groupIdHex) != true) return
    val hidden = paneStops.conversationHidden
    // The support chat passes the open context on, so only another one asks for a message.
    val jumpsToMessage =
        event is ShellNavEvent.JumpToConversation && target.open.focusMessageId != null && target.open != open.open
    when {
        // The event itself replaces every screen above the chat, so the route changes once.
        event is ShellNavEvent.CommitNotificationRoute -> if (hidden) paneStops.openSurface?.closeSettings()
        hidden || jumpsToMessage -> revealOpenTranscript()
    }
    if (hidden) forgetDetailsReturn()
}

/** Brings the open chat back on its transcript when the list hides it. Beside the list the chat stays as it is. */
internal fun MainShellStateHolder.revealHiddenConversation() {
    if (!paneStops.conversationHidden) return
    revealOpenTranscript()
    forgetDetailsReturn()
    paneStops.revealConversation()
}

/** Back from a chat that was asked for anew leaves it, instead of the details an earlier jump came from. */
private fun MainShellStateHolder.forgetDetailsReturn() {
    paneStops.openSurface?.returnToGroupDetailsOnBack?.value = false
}

/** Shows the open chat's transcript in place of whatever covers it. */
internal fun MainShellStateHolder.revealOpenTranscript() {
    paneStops.openSurface?.revealTranscript(this)
}

/** Shows the open chat's transcript in place of its details, composer settings and chat-details sub-screens. */
internal fun ConversationSurfaceState.revealTranscript(holder: MainShellStateHolder) {
    closeSettings()
    holder.dispatchShellNav(ShellNavEvent.CloseChatDetailsScreens)
}

/** Closes the chat's details and composer settings, which cover its transcript without being routes. */
private fun ConversationSurfaceState.closeSettings() {
    showDetails.value = false
    showComposerSettings.value = false
}
