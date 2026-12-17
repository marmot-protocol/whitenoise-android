@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.pendingProfileGroupContext

/**
 * Whether the latest-message row may leave the sheet for [messageIdHex] right now (#4892). The
 * presentation owner must still be current, this row must still describe the open profile, the
 * lookup must still answer with that message, and the group must still have a list row to open.
 */
internal fun canOpenProfileLastMessage(
    isCurrent: Boolean,
    contextMatches: Boolean,
    state: ProfileGroupLastMessageUiState,
    messageIdHex: String,
    hasGroupRow: Boolean,
): Boolean =
    isCurrent &&
        contextMatches &&
        hasGroupRow &&
        (state as? ProfileGroupLastMessageUiState.Found)?.messageIdHex == messageIdHex

/**
 * The group-scoped half of a member profile: the member's latest locally stored message (#4892) and
 * the moderation actions an admin may run on them. Each block renders only when its own inputs
 * exist, so profiles opened outside a group are unchanged.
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
                // The sheet may have moved on since composition: leave only while this row still
                // describes the open profile and the group still has a list row to open.
                val item = appState.chatsController?.chatItemForGroup(context.groupIdHex)
                if (canOpenProfileLastMessage(
                        isCurrent = isCurrent(),
                        contextMatches = appState.pendingProfileGroupContext == context,
                        state = lastMessage.state,
                        messageIdHex = messageIdHex,
                        hasGroupRow = item != null,
                    )
                ) {
                    onOpenAtMessage(item!!, messageIdHex)
                }
            },
            onRetry = lastMessage::retry,
        )
    }
    if (adminController != null && personHex != null) {
        ProfileSheetAdminActions(
            adminController,
            appState,
            personHex,
            isCurrent = isCurrent,
            onFeedback = onFeedback,
        )
    }
}
