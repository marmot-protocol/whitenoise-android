package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.suspendCancellableCoroutine

/** An exclusion alone can be the only surviving reference to a retired chat. */
internal fun ChatFolderPreferences.upgradeCandidates(account: String): Set<String> =
    synchronized(mutationLock) {
        val current = loadAccount(account)
        buildSet {
            current.membership.values.forEach { addAll(it) }
            current.exclusions.values.forEach { addAll(it) }
        }
    }

/** Persist both maps in one encrypted transaction, preserving any decision already made for the head. */
internal suspend fun ChatFolderPreferences.moveChatFolders(
    account: String,
    previousId: String,
    currentId: String,
    stillCurrent: () -> Boolean = { true },
) {
    val old = normalizedLowerHex(previousId)
    val head = normalizedLowerHex(currentId)
    if (old == null || head == null || old == head) return
    // Serialize behind earlier Main-thread edits so they cannot resurrect the retired id on disk.
    suspendCancellableCoroutine<Unit> { continuation ->
        secureStore.enqueueWrite {
            continuation.resumeWith(
                runCatching { replaceFolderEntries(account, old, head) { continuation.isActive && stillCurrent() } },
            )
        }
    }
}

/** A transient key or disk failure must leave the upgrade pending, unlike an empty account. */
private fun ChatFolderPreferences.loadAccountForMigration(account: String): ChatFolderAccountState =
    state.value[account] ?: checkNotNull(readAccountFromDisk(account)) { "Folder store unavailable" }

/** The latest UI snapshot includes edits enqueued while the migration waited to run. */
internal fun ChatFolderPreferences.commitMigratedFolders(edits: Map<String, String?>) {
    check(secureStore.commitSnapshotMigrationLocked(edits, emptySet()))
    activeWarms.forEach { it.supersededKeys += edits.keys }
}

/** Take the same lock order as warm and wipe, publishing only a durably committed replacement. */
private fun ChatFolderPreferences.replaceFolderEntries(
    account: String,
    old: String,
    head: String,
    stillCurrent: () -> Boolean,
) {
    synchronized(diskWriteLock) {
        synchronized(mutationLock) {
            if (!stillCurrent()) return
            val current = loadAccountForMigration(account)
            val updated =
                current.copy(
                    membership = current.membership.replaceChat(old, head, current.exclusions),
                    exclusions = current.exclusions.replaceChat(old, head, current.membership),
                )
            if (current != updated && stillCurrent()) persistFolders(account, updated, durable = true)
        }
    }
}

/** Remove every old reference, even when the opposite choice on the head takes precedence. */
private fun Map<String, Set<String>>.replaceChat(
    old: String,
    head: String,
    opposite: Map<String, Set<String>>,
): Map<String, Set<String>> =
    mapValues { (folder, chats) ->
        when {
            old !in chats -> chats
            head in opposite[folder].orEmpty() -> chats - old
            else -> chats - old + head
        }
    }
