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
    val scope = rememberCoroutineScope()
    var inProgress by remember { mutableStateOf(false) }
    val latestDraft by rememberUpdatedState(acceptedDraft)
    val latestSaveResult by rememberUpdatedState(onSaveResult)
    ShellRouteLeaveGuard(onlyFor = ShellLeaveDestination.AccountRelays) { confirmation ->
        if (inProgress) return@ShellRouteLeaveGuard
        val requestedDraft = acceptedDraft() ?: return@ShellRouteLeaveGuard
        if (!pendingSave.value) {
            confirmation.proceed()
            return@ShellRouteLeaveGuard
        }
        inProgress = true
        scope.launch {
            try {
                val saved = store.acknowledgeFolderDraft(accountRef, folderId)
                if (latestDraft() == requestedDraft) {
                    pendingSave.value = !saved
                    latestSaveResult(saved)
                    if (saved) confirmation.proceed()
                }
            } finally {
                inProgress = false
            }
        }
    }
}
