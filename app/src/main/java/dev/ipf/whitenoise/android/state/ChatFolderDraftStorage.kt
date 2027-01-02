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

/** A new composition inherits the store's unacknowledged edit even when its fields match the cached draft. */
internal fun ChatFolderPreferences.hasPendingFolderDraft(
    account: String,
    folderId: String,
): Boolean = synchronized(mutationLock) { (account to folderId) in pendingDrafts }

/** Waits behind queued edits without ever writing an edit that belongs later in the queue. */
internal suspend fun ChatFolderPreferences.acknowledgeFolderDraft(
    accountRef: String,
    folderId: String,
    requested: ChatFolderAccountState,
): FolderDraftAcknowledgment? {
    val account = normalizedTrimmed(accountRef) ?: return null
    return suspendCancellableCoroutine { continuation ->
        secureStore.enqueueWrite {
            if (!continuation.isActive) return@enqueueWrite
            val acknowledgment =
                synchronized(diskWriteLock) {
                    val current = synchronized(mutationLock) { state.value[account] }
                    if (current !== requested || requested.folders.none { it.id == folderId }) {
                        null
                    } else {
                        val saved =
                            runCatching {
                                val changes = folderDraftChanges(account, folderId, requested)
                                secureStore.writeAllDurablyLocked(changes)
                            }.getOrDefault(false)
                        synchronized(mutationLock) {
                            if (saved && state.value[account] === requested) pendingDrafts.remove(account to folderId)
                        }
                        FolderDraftAcknowledgment(requested, saved)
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
