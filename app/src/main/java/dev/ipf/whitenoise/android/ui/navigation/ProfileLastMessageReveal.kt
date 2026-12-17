package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState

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
    showDetails.value = false
    showComposerSettings.value = false
    returnToGroupDetailsOnBack.value = true
    holder.dispatchShellNav(ShellNavEvent.CloseChatDetailsScreens)
}
