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

/** Per-account wipe fence attached to an in-flight `ChatFolderPreferences.warm()` call. */
internal class ChatFolderWarmFence {
    val wipePredicates = mutableListOf<(String) -> Boolean>()
}

/** Filters an in-flight warm snapshot down to entries and plans belonging to accounts not wiped concurrently. */
internal fun filterSurvivingWarmPlans(
    wipes: List<(String) -> Boolean>,
    snapshot: FolderDiskSnapshot,
    plans: Map<String, Pair<ChatFolderAccountState, Map<String, String?>>>,
): Triple<Map<String, String?>, Set<String>, Map<String, Pair<ChatFolderAccountState, Map<String, String?>>>> {
    val wasWiped: (String) -> Boolean = { account -> wipes.any { it(account) } }
    val survivingLegacy =
        snapshot.legacyMissing.filterKeys { key -> chatFolderAccountFromKey(key)?.let(wasWiped) != true }
    val survivingRemovals =
        snapshot.legacyKeysToRemove.filterTo(HashSet()) { key ->
            chatFolderAccountFromKey(key)?.let(wasWiped) != true
        }
    val survivingPlans = plans.filterKeys { !wasWiped(it) }
    val allChanges = LinkedHashMap<String, String?>(survivingLegacy)
    survivingPlans.values.forEach { (_, changes) -> allChanges.putAll(changes) }
    return Triple(allChanges, survivingRemovals, survivingPlans)
}

/**
 * Queues a Main-thread folder edit onto the serialized IO queue under [diskWriteLock], dropping keys belonging to
 * any account matched by a concurrent removal recorded after the edit was queued. Caller must hold [mutationLock].
 */
internal fun ChatFolderPreferences.enqueueFencedWriteLocked(changes: Map<String, String?>) {
    val fence = ChatFolderWarmFence().also { activeWarms += it }
    secureStore.enqueueWrite {
        try {
            synchronized(diskWriteLock) {
                val wipes = synchronized(mutationLock) { fence.wipePredicates.toList() }
                val filtered =
                    if (wipes.isEmpty()) {
                        changes
                    } else {
                        changes.filterKeys { key ->
                            val account = chatFolderAccountFromKey(key)
                            account == null || wipes.none { it(account) }
                        }
                    }
                if (filtered.isNotEmpty()) secureStore.writeAllLocked(filtered)
            }
        } finally {
            synchronized(mutationLock) { activeWarms -= fence }
        }
    }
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
): Boolean {
    secureStore.drainPendingWrites()
    return synchronized(diskWriteLock) {
        synchronized(mutationLock) {
            recordActiveAccountWipeLocked(removeAccount)
            val cachedAccounts = state.value.keys.filter(removeAccount)
            val (removedFromDisk, committed) =
                secureStore.removeMatchingDurablyLocked(throwOnCommitFailure) { key ->
                    chatFolderAccountFromKey(key)?.let(removeAccount) == true
                }
            if (!committed) return@synchronized false
            if (!removedFromDisk && cachedAccounts.isEmpty()) return@synchronized false
            if (cachedAccounts.isNotEmpty()) {
                dropCachedAccountsLocked(cachedAccounts.toSet())
            }
            true
        }
    }
}

private const val CHAT_FOLDER_KEY_PREFIX = "cf:"
private const val CHAT_FOLDER_FOLDERS_SUFFIX = ":folders"
private const val CHAT_FOLDER_VERSION_SUFFIX = ":v"
private const val CHAT_FOLDER_MEMBERSHIP_INFIX = ":m:"
private const val CHAT_FOLDER_EXCLUSION_INFIX = ":x:"
private const val CHAT_FOLDER_RULE_INFIX = ":r:"
