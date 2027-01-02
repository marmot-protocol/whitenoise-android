package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.acknowledgeFolderDraft
import dev.ipf.whitenoise.android.state.hasPendingFolderDraft
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveDestination
import dev.ipf.whitenoise.android.ui.conversation.ShellRouteLeaveGuard
import kotlinx.coroutines.launch

/** Checks storage before a relay exit. Back retries any failed acknowledgment before closing the editor. */
@Composable
internal fun rememberFolderRecoveryBack(
    store: ChatFolderPreferences,
    accountRef: String,
    folderId: String?,
    acceptedDraft: () -> FolderDraft?,
    onSaveResult: (Boolean) -> Unit,
    onBack: () -> Unit,
): () -> Unit {
    if (folderId == null) return onBack
    val clearPageState = LocalDiscardSettingsPageState.current
    val scope = rememberCoroutineScope()
    val account = accountRef.trim()
    var inProgress by remember { mutableStateOf(false) }
    var retryRequired by rememberSaveable(account, folderId) { mutableStateOf(false) }
    val latestDraft by rememberUpdatedState(acceptedDraft)
    val latestSaveResult by rememberUpdatedState(onSaveResult)

    /** Only release a still-current draft after the exact requested store revision reaches disk. */
    fun commitAndLeave(leave: () -> Unit) {
        if (inProgress) return
        val requestedDraft = acceptedDraft() ?: return
        if (!store.hasPendingFolderDraft(account, folderId)) {
            if (retryRequired) latestSaveResult(true)
            retryRequired = false
            leave()
            return
        }
        val requestedSnapshot = store.state.value[account] ?: return
        inProgress = true
        scope.launch {
            try {
                val acknowledgment = store.acknowledgeFolderDraft(account, folderId, requestedSnapshot) ?: return@launch
                if (acknowledgment.snapshot === requestedSnapshot &&
                    latestDraft() == requestedDraft &&
                    store.state.value[account] === requestedSnapshot
                ) {
                    val saved = acknowledgment.saved
                    retryRequired = !saved
                    latestSaveResult(saved)
                    if (saved) leave()
                }
            } finally {
                inProgress = false
            }
        }
    }

    ShellRouteLeaveGuard(onlyFor = ShellLeaveDestination.AccountRelays) { confirmation ->
        commitAndLeave { confirmation.proceed(clearPageState) }
    }
    return {
        if (!inProgress) {
            if (retryRequired) commitAndLeave(onBack) else onBack()
        }
    }
}
