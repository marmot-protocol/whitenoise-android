package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatRelayNotices
import dev.ipf.whitenoise.android.ui.chats.ChatRelayWarningBanner

/** Releases account-owned UI state when onboarding replaces the shell after sign-out. */
internal fun MainShellStateHolder.retainAccountUi(appState: WhiteNoiseAppState) {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    pendingCameraCaptureFiles.retainOwner("$runtime:$account")
    if (account == null) relayNotices.forAccount(null, runtime)
}

/** The Chats notice can open Settings only while the same chat list still owns navigation. */
@Composable
internal fun ShellRelayWarning(
    notices: ChatRelayNotices,
    visible: () -> Boolean,
    sameAccount: () -> Boolean,
    onReview: () -> Unit,
) {
    if (!visible()) return
    ChatRelayWarningBanner(notices.critical, notices.pendingChanges.isNotEmpty()) {
        if (visible() && sameAccount()) onReview()
    }
}
