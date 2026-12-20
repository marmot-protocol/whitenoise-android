package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatRelayNotices
import dev.ipf.whitenoise.android.ui.chats.ChatRelayWarningBanner

/** Retains account-owned UI state across selection changes and releases it on sign-out. */
internal fun MainShellStateHolder.retainAccountUi(appState: WhiteNoiseAppState) {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    pendingCameraCaptureFiles.retainOwner("$runtime:$account")
    relayNotices.retainAccounts(account, appState.accounts.map { it.label }, runtime)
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
