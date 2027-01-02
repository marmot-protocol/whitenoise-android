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

    /** Report the durable result only while this exact draft and revision still own the request. */
    fun commitForExit(afterWrite: (Boolean) -> Unit) {
        if (inProgress) return
        val requestedDraft = acceptedDraft() ?: return
        if (!store.hasPendingFolderDraft(account, folderId)) {
            latestSaveResult(true)
            retryRequired = false
            afterWrite(true)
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
                    afterWrite(saved)
                }
            } finally {
                inProgress = false
            }
        }
    }

    ShellRouteLeaveGuard(onlyFor = ShellLeaveDestination.AccountRelays) { confirmation ->
        commitForExit { saved -> if (saved) confirmation.proceed(clearPageState) }
    }
    return {
        if (!inProgress) {
            // The editor handles a failed Back once and permits leaving on a second Back.
            if (retryRequired) commitForExit { onBack() } else onBack()
        }
    }
}
