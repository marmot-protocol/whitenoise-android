package dev.ipf.whitenoise.android.state

/**
 * Extracts the exact stored account key from a `whitenoise.chat_folders` preference key without breaking existing
 * `cf:<account>:...` entries or mis-attributing accounts that contain `:` separators.
 */
internal fun chatFolderAccountFromKey(key: String): String? {
    if (!key.startsWith(CHAT_FOLDER_KEY_PREFIX)) return null
    val body = key.removePrefix(CHAT_FOLDER_KEY_PREFIX)
    val account =
        when {
            body.endsWith(CHAT_FOLDER_FOLDERS_SUFFIX) -> body.removeSuffix(CHAT_FOLDER_FOLDERS_SUFFIX)
            body.endsWith(CHAT_FOLDER_VERSION_SUFFIX) -> body.removeSuffix(CHAT_FOLDER_VERSION_SUFFIX)
            else -> {
                val boundary =
                    listOf(CHAT_FOLDER_MEMBERSHIP_INFIX, CHAT_FOLDER_EXCLUSION_INFIX, CHAT_FOLDER_RULE_INFIX)
                        .maxOf { body.lastIndexOf(it) }
                if (boundary > 0) body.substring(0, boundary) else null
            }
        }
    return account?.takeIf(String::isNotEmpty)
}

/**
 * Durably drops every folder preference key and in-memory snapshot for accounts accepted by [removeAccount].
 * Throws if the synchronous commit does not reach disk so account residue reconciliation retries on the next list.
 */
internal fun ChatFolderPreferences.removeAccounts(removeAccount: (String) -> Boolean) {
    removeMatchingAccounts(throwOnCommitFailure = true, removeAccount = removeAccount)
}

/**
 * Removes every stored key and cached state matching [removeAccount] with a synchronous disk commit.
 * When [throwOnCommitFailure] is false, returns false and preserves in-memory state if the commit fails.
 */
internal fun ChatFolderPreferences.removeMatchingAccounts(
    throwOnCommitFailure: Boolean,
    removeAccount: (String) -> Boolean,
): Boolean =
    synchronized(mutationLock) {
        val keys =
            preferences.all.keys.filter { key ->
                chatFolderAccountFromKey(key)?.let(removeAccount) == true
            }
        val cachedAccounts = state.value.keys.filter(removeAccount)
        if (keys.isEmpty() && cachedAccounts.isEmpty()) return@synchronized false
        if (keys.isNotEmpty()) {
            val edit = preferences.edit()
            keys.forEach(edit::remove)
            val saved = edit.commit()
            if (!saved) {
                check(!throwOnCommitFailure) { "chat folder cleanup not saved" }
                return@synchronized false
            }
        }
        if (cachedAccounts.isNotEmpty()) {
            dropCachedAccountsLocked(cachedAccounts.toSet())
        }
        true
    }

private const val CHAT_FOLDER_KEY_PREFIX = "cf:"
private const val CHAT_FOLDER_FOLDERS_SUFFIX = ":folders"
private const val CHAT_FOLDER_VERSION_SUFFIX = ":v"
private const val CHAT_FOLDER_MEMBERSHIP_INFIX = ":m:"
private const val CHAT_FOLDER_EXCLUSION_INFIX = ":x:"
private const val CHAT_FOLDER_RULE_INFIX = ":r:"
