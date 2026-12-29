package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.acknowledgeFolderDraft
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveDestination
import dev.ipf.whitenoise.android.ui.conversation.ShellRouteLeaveGuard
import kotlinx.coroutines.launch

/** Waits for real storage before the ordinary folder editor guard can finish a relay recovery exit. */
@Composable
internal fun FolderRecoveryDurabilityGuard(
    store: ChatFolderPreferences,
    accountRef: String,
    folderId: String?,
    pendingSave: MutableState<Boolean>,
    acceptedDraft: () -> FolderDraft?,
    onSaveResult: (Boolean) -> Unit,
) {
    if (folderId == null) return
    val clearPageState = LocalDiscardSettingsPageState.current
    val scope = rememberCoroutineScope()
    val account = accountRef.trim()
    var inProgress by remember { mutableStateOf(false) }
    val latestDraft by rememberUpdatedState(acceptedDraft)
    val latestSaveResult by rememberUpdatedState(onSaveResult)
    ShellRouteLeaveGuard(onlyFor = ShellLeaveDestination.AccountRelays) { confirmation ->
        if (inProgress) return@ShellRouteLeaveGuard
        val requestedDraft = acceptedDraft() ?: return@ShellRouteLeaveGuard
        if (!pendingSave.value) {
            confirmation.proceed(clearPageState)
            return@ShellRouteLeaveGuard
        }
        val requestedSnapshot = store.state.value[account] ?: return@ShellRouteLeaveGuard
        inProgress = true
        scope.launch {
            try {
                val acknowledgment = store.acknowledgeFolderDraft(account, folderId) ?: return@launch
                if (acknowledgment.snapshot === requestedSnapshot &&
                    latestDraft() == requestedDraft &&
                    store.state.value[account] === requestedSnapshot
                ) {
                    val saved = acknowledgment.saved
                    pendingSave.value = !saved
                    latestSaveResult(saved)
                    if (saved) confirmation.proceed(clearPageState)
                }
            } finally {
                inProgress = false
            }
        }
    }
}
