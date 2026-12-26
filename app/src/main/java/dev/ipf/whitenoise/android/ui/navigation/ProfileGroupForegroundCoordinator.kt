package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.pendingProfileInvite
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupFlow
import dev.ipf.whitenoise.android.ui.common.HoldInvitePictures
import dev.ipf.whitenoise.android.ui.common.WindowSecureFlag
import dev.ipf.whitenoise.android.ui.profile.ProfileSheet

/**
 * The profile sheet and the new-group flow it starts, drawn over [content] (the shell or a conversation).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming")
@Composable
internal fun ProfileGroupForegroundCoordinator(
    appState: WhiteNoiseAppState,
    conversationController: ConversationController?,
    profileGroupForegroundState: ProfileGroupForegroundState,
    secureWindowEnabled: Boolean?,
    profileSecurePolicy: SecureFlagPolicy,
    // (item, justCreated, focusMessageId): focusMessageId is non-null only when a group-context
    // profile's latest-message row opens the conversation on that message (#4892).
    onOpenConversation: (ChatListItem, Boolean, String?) -> Unit,
    onGroupCreateSubmitted: () -> Long = { 0L },
    onGroupCreateCompletedOpen: (ChatListItem, Long) -> Unit = { item, _ -> onOpenConversation(item, false, null) },
    onGroupCreateFlowSuperseded: () -> Unit = {},
    onDismissProfile: () -> Unit,
    onClosePicker: () -> Unit,
    onReturnToChats: () -> Unit = onDismissProfile,
    content: @Composable () -> Unit,
) {
    val foregroundState = profileGroupForegroundState
    val route =
        profileForegroundRoute(
            pendingProfileNpub = appState.pendingProfileNpub,
            startGroupMember = foregroundState.initialMember,
            conversationOpen = conversationController != null,
        )
    when (route) {
        is ProfileForegroundRoute.NewGroup -> {
            secureWindowEnabled?.let { WindowSecureFlag(enabled = it) }
            StartGroupPage(appState, conversationController, foregroundState, route.initialMember) {
                NewGroupFlow(
                    appState = appState,
                    initialMembers = listOf(route.initialMember),
                    onCreateCompletedOpen = { item, requestToken ->
                        foregroundState.close()
                        onGroupCreateCompletedOpen(item, requestToken)
                    },
                    onCreateSubmitted = onGroupCreateSubmitted,
                    onCreateFlowSuperseded = onGroupCreateFlowSuperseded,
                    onClose = {
                        onClosePicker()
                        foregroundState.close()
                        onGroupCreateFlowSuperseded()
                    },
                )
            }
            return
        }
        else -> content()
    }
    val profileNpub = profileForegroundNpub(route)
    profileNpub?.let {
        key(appState.pendingProfilePresentationId) {
            val invite = appState.pendingProfileInvite
            HoldInvitePictures(appState, conversationController, invite, appState.profileReferenceAccountIdHex(it)) {
                ProfileSheet(
                    appState = appState,
                    npub = it,
                    onOpenGroup = { item, justCreated -> onOpenConversation(item, justCreated, null) },
                    onOpenGroupAtMessage = { item, messageIdHex -> onOpenConversation(item, false, messageIdHex) },
                    onStartGroupMeasured = { candidate, origin, contour ->
                        appState.clearPresentedProfile()
                        foregroundState.open(candidate, origin, contour, invite)
                    },
                    onStartGroup = { candidate ->
                        appState.clearPresentedProfile()
                        foregroundState.open(candidate, invite = invite)
                    },
                    onDismiss = onDismissProfile,
                    onReturnToChats = onReturnToChats,
                    adminController = conversationController,
                    securePolicy = profileSecurePolicy,
                    openGroupsInCommon = appState.pendingProfileGroupsInCommon,
                )
            }
        }
    }
}

/** The page [foregroundState] starts a group on, where [member]'s picture waits like on the profile it came from. */
@Suppress("FunctionNaming")
@Composable
private fun StartGroupPage(
    appState: WhiteNoiseAppState,
    conversation: ConversationController?,
    foregroundState: ProfileGroupForegroundState,
    member: RecipientSearch.Candidate,
    content: @Composable () -> Unit,
) {
    HoldInvitePictures(appState, conversation, foregroundState.invite, member.accountIdHex) {
        ProfileGroupOpeningPage(foregroundState.launchOrigin, member, foregroundState.launchContour, content)
    }
}

/** The npub to present for [route], or null when the route shows no profile. */
private fun profileForegroundNpub(route: ProfileForegroundRoute): String? =
    when (route) {
        is ProfileForegroundRoute.ShellProfile -> route.npub
        is ProfileForegroundRoute.ConversationProfile -> route.npub
        else -> null
    }
