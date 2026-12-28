package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.PlaybackTransportBar
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardOperationStatusHost
import dev.ipf.whitenoise.android.ui.conversation.messages.ProfileGroupInviteStatusHost

/** Visibility of the shell's non-modal background operation strips, used to coordinate status-bar padding. */
internal data class MainShellBackgroundStatus(
    val forwardVisible: Boolean,
    val inviteVisible: Boolean,
) {
    val anyVisible: Boolean
        get() = forwardVisible || inviteVisible
}

/** Observes whether forwarding or profile group-invite strips are visible for the active account and runtime. */
@Composable
internal fun rememberMainShellBackgroundStatusVisibility(appState: WhiteNoiseAppState): MainShellBackgroundStatus {
    val forwarding = appState.forwarding
    val forwardVisible by forwarding.visible.collectAsState(initial = forwarding.isVisible)
    val inviteOwner = appState.profileGroupInvites
    val inviteId by inviteOwner.operationId.collectAsState(initial = inviteOwner.currentOperationId)
    val inviteVisible = !appState.appLock.screenVisible && inviteId?.let(inviteOwner::isVisible) == true
    return MainShellBackgroundStatus(forwardVisible = forwardVisible, inviteVisible = inviteVisible)
}

/** Renders the shell's stacked top strips with exactly one top status-bar inset. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun MainShellPersistentTopBars(
    appState: WhiteNoiseAppState,
    visibility: MainShellBackgroundStatus,
    voiceCapsule: VoiceRecordingController?,
    playbackInShell: Boolean,
    onPlaybackBodyClick: () -> Unit,
) {
    ForwardOperationStatusHost(appState)
    if (visibility.inviteVisible) {
        ProfileGroupInviteStatusHost(appState.profileGroupInvites, padStatusBars = !visibility.forwardVisible)
    }
    if (voiceCapsule != null) {
        PersistentVoiceCapture(voiceCapsule, padStatusBars = !visibility.anyVisible)
    }
    if (playbackInShell) {
        Box(if (visibility.anyVisible || voiceCapsule != null) Modifier else Modifier.statusBarsPadding()) {
            PlaybackTransportBar(appState, onBodyClick = onPlaybackBodyClick)
        }
    }
}

/** Closes the active profile and conversation routes and lands directly on the chat list. */
internal fun returnToChatsFromProfile(
    appState: WhiteNoiseAppState,
    chatsController: ChatsController,
    closeConversation: () -> Unit,
    returnToChats: () -> Unit,
) {
    appState.clearPresentedProfile()
    appState.clearActiveConversation()
    chatsController.setChatListVisible(true)
    closeConversation()
    returnToChats()
}
