package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatRelayNotices
import dev.ipf.whitenoise.android.ui.chats.ChatRelayWarningBanner
import dev.ipf.whitenoise.android.ui.chats.LocalChatRelayNotices
import dev.ipf.whitenoise.android.ui.conversation.media.LocalPendingCameraCaptureFiles

/** Retains account-owned UI state across selection changes and releases it on sign-out. */
internal fun MainShellStateHolder.retainAccountUi(appState: WhiteNoiseAppState) {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    pendingCameraCaptureFiles.retainOwner("$runtime:$account")
    val accounts = appState.accounts
    val signedInAccounts = accounts.filterNot { it.signedOut }.map { it.label }
    // The roster can confirm sign-out before the active selection clears.
    val selectedRelayAccount = account?.takeUnless { selected -> accounts.any { it.label == selected && it.signedOut } }
    relayNotices.retainAccounts(selectedRelayAccount, signedInAccounts, runtime)
}

/** Supplies the account-owned state that [retainAccountUi] keeps to every route, including the first-run Settings. */
internal fun MainShellStateHolder.accountUiLocals(): Array<ProvidedValue<*>> =
    arrayOf(
        LocalPendingCameraCaptureFiles provides pendingCameraCaptureFiles,
        LocalChatRelayNotices provides relayNotices,
    )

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
