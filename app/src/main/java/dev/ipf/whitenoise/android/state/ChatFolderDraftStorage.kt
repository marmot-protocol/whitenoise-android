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

/** Waits behind queued edits and confirms the existing folder's latest draft reached storage. */
internal suspend fun ChatFolderPreferences.acknowledgeFolderDraft(
    accountRef: String,
    folderId: String,
): Boolean {
    val account = normalizedTrimmed(accountRef) ?: return false
    return suspendCancellableCoroutine { continuation ->
        secureStore.enqueueWrite {
            if (!continuation.isActive) return@enqueueWrite
            val saved =
                runCatching {
                    synchronized(diskWriteLock) {
                        val changes =
                            synchronized(mutationLock) {
                                state.value[account]
                                    ?.takeIf { it.folders.any { folder -> folder.id == folderId } }
                                    ?.let { folderDraftChanges(account, folderId, it) }
                            }
                        changes?.let(secureStore::writeAllDurablyLocked) ?: false
                    }
                }.getOrDefault(false)
            continuation.resume(saved)
        }
    }
}

internal fun folderKey(
    account: String,
    part: String,
    id: String? = null,
): String = if (id == null) "cf:$account:$part" else "cf:$account:$part:$id"
