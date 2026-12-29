package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

internal fun ChatFolderPreferences.folderDraftChanges(
    account: String,
    folderId: String,
    state: ChatFolderAccountState,
): Map<String, String?> =
    mapOf(
        folderKey(account, "x", folderId) to secureStore.encodeStringSet(state.exclusions[folderId].orEmpty()),
        folderKey(account, "folders") to encodeChatFolderList(state.folders),
        folderKey(account, "m", folderId) to secureStore.encodeStringSet(state.membership[folderId].orEmpty()),
        folderKey(account, "r", folderId) to state.rules[folderId]?.let { encodeChatFolderRule(it).toString() },
    )

internal data class FolderDraftAcknowledgment(
    val snapshot: ChatFolderAccountState,
    val saved: Boolean,
)

/** Waits behind queued edits and reports which existing-folder snapshot was committed. */
internal suspend fun ChatFolderPreferences.acknowledgeFolderDraft(
    accountRef: String,
    folderId: String,
): FolderDraftAcknowledgment? {
    val account = normalizedTrimmed(accountRef) ?: return null
    return suspendCancellableCoroutine { continuation ->
        secureStore.enqueueWrite {
            if (!continuation.isActive) return@enqueueWrite
            val acknowledgment =
                synchronized(diskWriteLock) {
                    val snapshot = synchronized(mutationLock) { state.value[account] }
                    snapshot?.takeIf { it.folders.any { folder -> folder.id == folderId } }?.let {
                        val saved =
                            runCatching {
                                secureStore.writeAllDurablyLocked(folderDraftChanges(account, folderId, it))
                            }.getOrDefault(false)
                        FolderDraftAcknowledgment(it, saved)
                    }
                }
            continuation.resume(acknowledgment)
        }
    }
}

internal fun folderKey(
    account: String,
    part: String,
    id: String? = null,
): String = if (id == null) "cf:$account:$part" else "cf:$account:$part:$id"
