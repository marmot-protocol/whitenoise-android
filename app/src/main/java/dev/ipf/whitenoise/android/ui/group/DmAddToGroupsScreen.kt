package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ProfileGroupInviteTarget
import dev.ipf.whitenoise.android.state.ProfileGroupPickerState
import dev.ipf.whitenoise.android.state.profileInvite
import dev.ipf.whitenoise.android.ui.common.HoldInvitePictures
import dev.ipf.whitenoise.android.ui.profile.ProfileAddToGroupsScreen

/**
 * Chat info's group picker for the person of a direct chat, whose picture waits while that chat is an unanswered
 * invitation (#6279), as it does in the same picker on their profile.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun DmAddToGroupsScreen(
    controller: ConversationController,
    target: RecipientSearch.Candidate,
    state: ProfileGroupPickerState,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onAdd: (List<ProfileGroupInviteTarget>) -> Unit,
) {
    // Read once, because a decline also ends the pending state while this page is still open.
    val invite = remember(controller) { controller.profileInvite }
    HoldInvitePictures(controller.appState, controller, invite, target.accountIdHex) {
        ProfileAddToGroupsScreen(controller.appState, target, state, busy = false, onClose, onRetry, onAdd)
    }
}
