@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.pendingProfileGroupContext
import kotlinx.coroutines.launch

/**
 * Whether the latest-message row may leave the sheet for [messageIdHex] right now (#4892). The
 * presentation owner must still be current, this row must still describe the open profile, the
 * lookup must still answer with that message.
 */
internal fun canOpenProfileLastMessage(
    isCurrent: Boolean,
    contextMatches: Boolean,
    state: ProfileGroupLastMessageUiState,
    messageIdHex: String,
): Boolean =
    isCurrent &&
        contextMatches &&
        (state as? ProfileGroupLastMessageUiState.Found)?.messageIdHex == messageIdHex

/** Resolves off-window groups on tap, without adding them to the loaded chat-list window. */
internal suspend fun openProfileLastMessageGroup(
    controller: ChatsController,
    context: ProfileGroupContext,
    canOpen: () -> Boolean,
    onUnavailable: () -> Unit,
    onOpen: (ChatListItem) -> Unit,
) {
    if (!canOpen()) return
    val owner =
        controller.captureChatListActionOwner(canOpen)?.takeIf { it.accountRef == context.accountRef } ?: return
    val item = controller.resolveChatListActionItem(context.groupIdHex, owner)
    // A native keyed read can outlive this profile, its Found result, or its account binding.
    if (controller.chatListActionIsCurrent(owner) && canOpen()) {
        if (item == null) onUnavailable() else onOpen(item)
    }
}

/**
 * The group-scoped half of a member profile: the member's latest locally stored message (#4892), their
 * invitation while it is pending (#5931) and the moderation actions an admin may run on them. Each
 * block renders only when its own inputs exist, so profiles opened outside a group are unchanged.
 *
 * The latest-message lookup belongs to this composition, so dismissing the sheet, changing the
 * profile presentation, switching accounts or opening another group cancels the read and drops a
 * late answer; the conversation this row opens stays the authority on whether that exact message is
 * still landable.
 */
@Suppress("LongParameterList") // Sheet inputs plus presentation gate, feedback and jump callbacks.
@Composable
internal fun ProfileSheetGroupSection(
    appState: WhiteNoiseAppState,
    adminController: ConversationController?,
    personHex: String?,
    isCurrent: () -> Boolean,
    onFeedback: (ToastMessage?) -> Unit,
    onOpenAtMessage: (ChatListItem, String) -> Unit,
) {
    val context = appState.pendingProfileGroupContext
    val openScope = rememberCoroutineScope()
    val lastMessage =
        rememberProfileGroupLastMessageController(
            appState = appState,
            context = context,
            presentationId = appState.pendingProfilePresentationId,
            canApply = isCurrent,
        )
    if (context != null) {
        ProfileGroupLastMessageRow(
            state = lastMessage.state,
            onOpen = { messageIdHex ->
                val chatsController = appState.chatsController
                if (chatsController != null) {
                    openScope.launch {
                        openProfileLastMessageGroup(
                            controller = chatsController,
                            context = context,
                            canOpen = {
                                canOpenProfileLastMessage(
                                    isCurrent = isCurrent(),
                                    contextMatches = appState.pendingProfileGroupContext == context,
                                    state = lastMessage.state,
                                    messageIdHex = messageIdHex,
                                )
                            },
                            onUnavailable = {
                                onFeedback(ToastMessage(AppText.Resource(R.string.search_result_open_failed_retry)))
                            },
                            onOpen = { onOpenAtMessage(it, messageIdHex) },
                        )
                    }
                }
            },
            onRetry = lastMessage::retry,
        )
    }
    if (adminController != null && personHex != null) {
        ProfileSheetPendingInvite(appState, adminController, personHex)
        ProfileSheetAdminActions(
            adminController,
            appState,
            personHex,
            isCurrent = isCurrent,
            onFeedback = onFeedback,
        )
    }
}
