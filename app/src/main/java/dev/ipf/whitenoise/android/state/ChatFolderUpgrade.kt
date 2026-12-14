package dev.ipf.whitenoise.android.state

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
internal fun ChatFolderPreferences.moveChatFolders(
    account: String,
    previousId: String,
    currentId: String,
) {
    val old = normalizedLowerHex(previousId)
    val head = normalizedLowerHex(currentId)
    if (old == null || head == null || old == head) return
    synchronized(mutationLock) {
        val current = loadAccount(account)
        val updated =
            current.copy(
                membership = current.membership.replaceChat(old, head, current.exclusions),
                exclusions = current.exclusions.replaceChat(old, head, current.membership),
            )
        if (current != updated) persistFolders(account, updated)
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
