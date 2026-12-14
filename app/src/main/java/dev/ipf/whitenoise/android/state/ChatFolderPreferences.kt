package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.GeneralSecurityException
import java.util.UUID

enum class SystemFolderKind { CHATS, UNREAD, ARCHIVED, GROUPS }

enum class ChatFolderSort { RECENT, NAME, UNREAD }

data class ChatFolder(
    val id: String,
    val name: String,
    val description: String,
    val order: Int,
    val systemKind: SystemFolderKind?,
    val showWhenEmpty: Boolean = false,
    val sort: ChatFolderSort = ChatFolderSort.RECENT,
)

data class ChatFolderRule(
    val includeMemberPubkeys: Set<String> = emptySet(),
    val unreadOnly: Boolean = false,
    val includeMuted: Boolean = false,
    val keyword: String? = null,
    val groupsOnly: Boolean = false,
    val archivedOnly: Boolean = false,
    val unreadMentionsOnly: Boolean = false,
    val directChatsOnly: Boolean = false,
    val pinnedOnly: Boolean = false,
    val smartFilter: String? = null,
    val includeAll: Boolean = false,
)

data class ChatFolderAccountState(
    val folders: List<ChatFolder> = emptyList(),
    val membership: Map<String, Set<String>> = emptyMap(),
    val rules: Map<String, ChatFolderRule> = emptyMap(),
    val exclusions: Map<String, Set<String>> = emptyMap(),
)

/** Device-local chat folders per account, stored encrypted at rest via [ChatFolderSecureStore]. */
@Suppress("TooManyFunctions")
class ChatFolderPreferences(
    context: Context,
    internal val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    private val asyncOnMain: Boolean = false,
) {
    private val appContext = context.applicationContext
    internal val secureStore: ChatFolderSecureStore by lazy { ChatFolderSecureStore.create(appContext, preferences) }
    internal val mutationLock = Any()
    internal val diskWriteLock = Any()
    internal val activeWarms = mutableListOf<ChatFolderWarmFence>()

    @VisibleForTesting
    internal var onWarmSnapshotReadForTest: (() -> Unit)? = null
    private val _state = MutableStateFlow<Map<String, ChatFolderAccountState>>(emptyMap())
    val state: StateFlow<Map<String, ChatFolderAccountState>> = _state.asStateFlow()

    internal fun recordActiveAccountWipeLocked(removeAccount: (String) -> Boolean) {
        activeWarms.forEach { it.wipePredicates += removeAccount }
    }

    internal fun warm(accounts: Collection<String>) {
        val normalized = accounts.mapNotNull(::normalizedTrimmed).distinct()
        val fence = ChatFolderWarmFence()
        synchronized(mutationLock) { activeWarms += fence }
        try {
            val snapshot = secureStore.readSnapshotOffLock() ?: return
            val plans = normalized.associateWith { account -> computeAccountPlan(account, snapshot.entries) }
            onWarmSnapshotReadForTest?.invoke()
            commitWarmPlans(fence, snapshot, plans)
        } finally {
            synchronized(mutationLock) { activeWarms -= fence }
        }
    }

    private fun commitWarmPlans(
        fence: ChatFolderWarmFence,
        snapshot: FolderDiskSnapshot,
        plans: Map<String, Pair<ChatFolderAccountState, Map<String, String?>>>,
    ) {
        synchronized(diskWriteLock) {
            val wipes = synchronized(mutationLock) { fence.wipePredicates.toList() }
            val (allChanges, survivingRemovals, survivingPlans) = filterSurvivingWarmPlans(wipes, snapshot, plans)
            val committed =
                try {
                    secureStore.commitSnapshotMigrationLocked(allChanges, survivingRemovals)
                } catch (_: GeneralSecurityException) {
                    false
                }
            if (!committed) return
            synchronized(mutationLock) {
                val latestWipes = fence.wipePredicates.toList()
                val updated = _state.value.toMutableMap()
                survivingPlans.forEach { (account, plan) ->
                    if (account !in updated && latestWipes.none { it(account) }) updated[account] = plan.first
                }
                _state.value = updated
            }
        }
    }

    @VisibleForTesting internal fun awaitPendingWrites() = secureStore.drainPendingWrites()

    private fun isAsyncMainThread(): Boolean = asyncOnMain && Looper.myLooper() == Looper.getMainLooper()

    private fun writeChangesLocked(changes: Map<String, String?>) {
        if (changes.isEmpty()) return
        if (isAsyncMainThread()) {
            enqueueFencedWriteLocked(changes)
        } else {
            try {
                secureStore.writeAllLocked(changes)
            } catch (_: GeneralSecurityException) {
                // Keep UI click handlers from crashing on transient Keystore faults.
            }
        }
    }

    internal fun dropCachedAccountsLocked(accounts: Set<String>) {
        _state.value = _state.value - accounts
    }

    private inline fun <T> withAccountLocked(
        accountRef: String,
        default: T,
        block: (String) -> T,
    ): T {
        val account = normalizedTrimmed(accountRef) ?: return default
        return synchronized(mutationLock) { block(account) }
    }

    fun foldersFor(accountRef: String): List<ChatFolder> {
        val account = normalizedTrimmed(accountRef) ?: return emptyList()
        return synchronized(mutationLock) { loadAccount(account).folders }
    }

    fun membershipFor(
        accountRef: String,
        folderId: String,
    ): Set<String> = withAccountLocked(accountRef, emptySet()) { loadAccount(it).visibleMembers(folderId) }

    fun createFolder(
        accountRef: String,
        name: String,
        description: String = "",
    ): ChatFolder? {
        val trimmedName = normalizedTrimmed(name) ?: return null
        return withAccountLocked(accountRef, null) { account ->
            loadAccount(account)
            val current = _state.value[account] ?: return@withAccountLocked null
            val folder =
                ChatFolder(UUID.randomUUID().toString(), trimmedName, description.trim(), nextOrder(current), null)
            persistFolders(account, current.copy(folders = current.folders + folder))
            folder
        }
    }

    @Suppress("LongParameterList")
    fun commitFolderDraft(
        accountRef: String,
        folderId: String?,
        name: String?,
        description: String,
        manualChatIds: Set<String>,
        rule: ChatFolderRule?,
        showWhenEmpty: Boolean? = null,
        sort: ChatFolderSort? = null,
    ): ChatFolder? {
        val trimmedName = name?.trim()
        if (!isValidDraftName(folderId, trimmedName)) return null
        return withAccountLocked(accountRef, null) { account ->
            val current = _state.value[account] ?: return@withAccountLocked null
            val existing = folderId?.let { id -> current.folders.firstOrNull { it.id == id } }
            if (folderId != null && existing == null) return@withAccountLocked null
            val folder =
                buildDraftFolder(
                    existing = existing,
                    trimmedName = trimmedName,
                    description = description.trim(),
                    order = nextOrder(current),
                    showWhenEmpty = showWhenEmpty,
                    sort = sort,
                )
            persistFolderDraft(account, current, folder, existing == null, manualChatIds, rule)
            folder
        }
    }

    private fun isValidDraftName(
        folderId: String?,
        trimmedName: String?,
    ): Boolean =
        when {
            trimmedName != null -> trimmedName.isNotEmpty()
            else -> folderId != null
        }

    @Suppress("LongParameterList")
    private fun buildDraftFolder(
        existing: ChatFolder?,
        trimmedName: String?,
        description: String,
        order: Int,
        showWhenEmpty: Boolean?,
        sort: ChatFolderSort?,
    ): ChatFolder {
        val visibleWhenEmpty = showWhenEmpty ?: existing?.showWhenEmpty ?: false
        val folderSort = sort ?: existing?.sort ?: ChatFolderSort.RECENT
        return existing?.copy(
            name = trimmedName ?: existing.name,
            description = description,
            showWhenEmpty = visibleWhenEmpty,
            sort = folderSort,
        ) ?: ChatFolder(
            UUID.randomUUID().toString(),
            requireNotNull(trimmedName),
            description,
            order,
            null,
            visibleWhenEmpty,
            folderSort,
        )
    }

    @Suppress("LongParameterList")
    private fun persistFolderDraft(
        account: String,
        current: ChatFolderAccountState,
        folder: ChatFolder,
        isNew: Boolean,
        manualChatIds: Set<String>,
        rule: ChatFolderRule?,
    ) {
        val chats = manualChatIds.mapNotNull(::normalizedLowerHex).toSet()
        val folders =
            if (isNew) {
                current.folders + folder
            } else {
                current.folders.map { if (it.id == folder.id) folder else it }
            }
        val remainingExclusions = current.exclusions[folder.id].orEmpty() - (chats - current.visibleMembers(folder.id))
        val kept = current.keptMembers(folder.id, chats, remainingExclusions)
        val updated =
            current.copy(
                folders = folders.sortedBy { it.order },
                exclusions = current.exclusions + (folder.id to remainingExclusions),
                membership = current.membership + (folder.id to kept),
                rules = if (rule == null) current.rules - folder.id else current.rules + (folder.id to rule),
            )
        writeChangesLocked(
            mapOf(
                folderKey(account, "x", folder.id) to secureStore.encodeStringSet(remainingExclusions),
                folderKey(account, "folders") to encodeChatFolderList(updated.folders),
                folderKey(account, "m", folder.id) to secureStore.encodeStringSet(kept),
                folderKey(account, "r", folder.id) to rule?.let { encodeChatFolderRule(it).toString() },
            ),
        )
        _state.value = _state.value + (account to updated)
    }

    fun renameFolder(
        accountRef: String,
        folderId: String,
        name: String,
    ): Boolean {
        val trimmed = normalizedTrimmed(name) ?: return false
        return updateFolder(accountRef, folderId) { it.copy(name = trimmed) }
    }

    fun editFolderDescription(
        accountRef: String,
        folderId: String,
        description: String,
    ): Boolean = updateFolder(accountRef, folderId) { it.copy(description = description.trim()) }

    fun deleteFolder(
        accountRef: String,
        folderId: String,
    ): Boolean =
        withAccountLocked(accountRef, false) { account ->
            val current = loadAccount(account)
            if (current.folders.none { it.id == folderId }) return@withAccountLocked false
            writeChangesLocked(
                mapOf(
                    folderKey(account, "r", folderId) to null,
                    folderKey(account, "m", folderId) to null,
                    folderKey(account, "x", folderId) to null,
                ),
            )
            persistFolders(
                account,
                ChatFolderAccountState(
                    folders = current.folders.filterNot { it.id == folderId },
                    membership = current.membership - folderId,
                    rules = current.rules - folderId,
                    exclusions = current.exclusions - folderId,
                ),
            )
            true
        }

    fun reorderFolders(
        accountRef: String,
        orderedIds: List<String>,
    ): Boolean =
        withAccountLocked(accountRef, false) { account ->
            val current = loadAccount(account)
            val byId = current.folders.associateBy { it.id }
            val known = orderedIds.filter { it in byId }
            if (known.isEmpty()) return@withAccountLocked false
            val knownSet = known.toSet()
            val reordered =
                known.mapIndexed { index, id -> byId.getValue(id).copy(order = index) } +
                    current.folders
                        .filterNot { it.id in knownSet }
                        .mapIndexed { index, folder -> folder.copy(order = known.size + index) }
            persistFolders(account, current.copy(folders = reordered.sortedBy { it.order }))
            true
        }

    fun setChatInFolder(
        accountRef: String,
        folderId: String,
        chatId: String,
        included: Boolean,
    ): Boolean {
        val chat = normalizedLowerHex(chatId) ?: return false
        return withAccountLocked(accountRef, false) { account ->
            val current = loadAccount(account)
            if (current.folders.none { it.id == folderId }) return@withAccountLocked false
            val chats = current.membership[folderId].orEmpty()
            val updated = if (included) chats + chat else chats - chat
            val excluded = current.exclusions[folderId].orEmpty()
            val remaining = if (included) excluded - chat else excluded
            if (updated == chats && remaining == excluded) return@withAccountLocked false
            persistFolders(
                account,
                current.copy(
                    membership = current.membership + (folderId to updated),
                    exclusions = current.exclusions + (folderId to remaining),
                ),
            )
            true
        }
    }

    fun excludedChats(
        accountRef: String,
        folderId: String,
    ): Set<String> = withAccountLocked(accountRef, emptySet()) { loadAccount(it).exclusions[folderId].orEmpty() }

    fun excludeChat(
        accountRef: String,
        folderId: String,
        chatId: String,
    ): Boolean {
        val chat = normalizedLowerHex(chatId) ?: return false
        return withAccountLocked(accountRef, false) { account ->
            val current = _state.value[account] ?: return@withAccountLocked false
            if (current.folders.none { it.id == folderId }) return@withAccountLocked false
            val excluded = current.exclusions[folderId].orEmpty()
            if (chat in excluded) return@withAccountLocked false
            persistFolders(account, current.copy(exclusions = current.exclusions + (folderId to (excluded + chat))))
            true
        }
    }

    fun folderRule(
        accountRef: String,
        folderId: String,
    ): ChatFolderRule? = withAccountLocked(accountRef, null) { loadAccount(it).rules[folderId] }

    fun setFolderRule(
        accountRef: String,
        folderId: String,
        rule: ChatFolderRule?,
    ): Boolean =
        withAccountLocked(accountRef, false) { account ->
            val current = loadAccount(account)
            if (current.folders.none { it.id == folderId }) return@withAccountLocked false
            val encodedRule = rule?.let { encodeChatFolderRule(it).toString() }
            writeChangesLocked(mapOf(folderKey(account, "r", folderId) to encodedRule))
            val rules = if (rule == null) current.rules - folderId else current.rules + (folderId to rule)
            _state.value = _state.value + (account to current.copy(rules = rules))
            true
        }

    fun clearAllForAccount(accountRef: String): Boolean =
        normalizedTrimmed(accountRef)?.let { account ->
            removeMatchingAccounts(throwOnCommitFailure = false) { it == account }
        } == true

    private fun updateFolder(
        accountRef: String,
        folderId: String,
        transform: (ChatFolder) -> ChatFolder,
    ): Boolean =
        withAccountLocked(accountRef, false) { account ->
            val current = loadAccount(account)
            val existing = current.folders.firstOrNull { it.id == folderId } ?: return@withAccountLocked false
            val updated = transform(existing)
            if (updated == existing) return@withAccountLocked false
            persistFolders(
                account,
                current.copy(folders = current.folders.map { if (it.id == folderId) updated else it }),
            )
            true
        }

    fun restoreDefaultFolders(accountRef: String): Boolean =
        withAccountLocked(accountRef, false) { account ->
            loadAccount(account)
            val current = _state.value[account] ?: return@withAccountLocked false
            val presentIds = current.folders.mapTo(HashSet()) { it.id }
            val missing = systemFolders().filterNot { it.id in presentIds }
            if (missing.isEmpty()) return@withAccountLocked false
            val startOrder = nextOrder(current)
            val restored = missing.mapIndexed { index, seed -> seed.copy(order = startOrder + index) }
            val ruleChanges = mutableMapOf<String, String?>()
            val restoredRules =
                restored.associate { folder ->
                    val rule = defaultRuleFor(folder.systemKind!!)
                    ruleChanges[folderKey(account, "r", folder.id)] = encodeChatFolderRule(rule).toString()
                    folder.id to rule
                }
            writeChangesLocked(ruleChanges)
            persistFolders(
                account,
                current.copy(folders = current.folders + restored, rules = current.rules + restoredRules),
            )
            true
        }

    internal fun loadAccount(account: String): ChatFolderAccountState {
        val cached = _state.value[account]
        return when {
            cached != null -> cached
            isAsyncMainThread() -> {
                secureStore.enqueueRead { if (account !in _state.value) warm(listOf(account)) }
                ChatFolderAccountState()
            }
            else ->
                readAccountFromDisk(account)?.also { _state.value = _state.value + (account to it) }
                    ?: ChatFolderAccountState()
        }
    }

    @Suppress("ReturnCount")
    private fun readAccountFromDisk(account: String): ChatFolderAccountState? {
        val snapshot = secureStore.readSnapshotOffLock() ?: return null
        val (accountState, changes) = computeAccountPlan(account, snapshot.entries)
        val allChanges = LinkedHashMap<String, String?>(snapshot.legacyMissing).apply { putAll(changes) }
        val committed =
            try {
                secureStore.commitSnapshotMigrationLocked(allChanges, snapshot.legacyKeysToRemove)
            } catch (_: GeneralSecurityException) {
                false
            }
        return if (committed) accountState else null
    }

    private fun computeAccountPlan(
        account: String,
        stored: Map<String, String>,
    ): Pair<ChatFolderAccountState, Map<String, String?>> {
        val changes = LinkedHashMap<String, String?>()
        val parsed = stored[folderKey(account, "folders")]?.let(::decodeChatFolderList)
        val folders =
            if (parsed == null) {
                seedDefaultChanges(account, changes)
            } else {
                upgradeExistingFolders(account, parsed, stored, changes)
            }
        val effective = if (changes.isEmpty()) stored else applySecureMapChanges(stored, changes)
        val membership =
            folders.associate { it.id to secureStore.decodeStringSet(effective[folderKey(account, "m", it.id)]) }
        val rules =
            folders
                .mapNotNull { folder ->
                    decodeChatFolderRule(effective[folderKey(account, "r", folder.id)])?.let { folder.id to it }
                }.toMap()
        val exclusions =
            folders.associate { it.id to secureStore.decodeStringSet(effective[folderKey(account, "x", it.id)]) }
        return ChatFolderAccountState(folders, membership, rules, exclusions) to changes
    }

    private fun seedDefaultChanges(
        account: String,
        changes: MutableMap<String, String?>,
    ): List<ChatFolder> {
        val seeded = systemFolders()
        changes[folderKey(account, "folders")] = encodeChatFolderList(seeded)
        seeded.forEach { changes[folderKey(account, "r", it.id)] = encodedDefaultRule(it.systemKind!!) }
        changes[folderKey(account, "v")] = STORE_VERSION.toString()
        return seeded
    }

    private fun upgradeExistingFolders(
        account: String,
        folders: List<ChatFolder>,
        stored: Map<String, String>,
        changes: MutableMap<String, String?>,
    ): List<ChatFolder> {
        val version = stored[folderKey(account, "v")]?.toIntOrNull() ?: 1
        if (version < RULE_STORE_VERSION) {
            folders
                .filter { it.systemKind != null && folderKey(account, "r", it.id) !in stored }
                .forEach { changes[folderKey(account, "r", it.id)] = encodedDefaultRule(it.systemKind!!) }
            changes[folderKey(account, "v")] = RULE_STORE_VERSION.toString()
        }
        if (version >= STORE_VERSION) return folders
        val hasChats = folders.any { it.id == SYSTEM_FOLDER_CHATS_ID }
        val updated =
            if (hasChats) {
                folders
            } else {
                listOf(systemFolders().first()) + folders.mapIndexed { i, f -> f.copy(order = i + 1) }
            }
        changes[folderKey(account, "folders")] = encodeChatFolderList(updated)
        if (!hasChats) {
            changes[folderKey(account, "r", SYSTEM_FOLDER_CHATS_ID)] = encodedDefaultRule(SystemFolderKind.CHATS)
        }
        changes[folderKey(account, "v")] = STORE_VERSION.toString()
        return updated
    }

    internal fun persistFolders(
        account: String,
        updated: ChatFolderAccountState,
        durable: Boolean = false,
    ) {
        val normalized = updated.copy(folders = updated.folders.sortedBy { it.order })
        val changes =
            buildMap<String, String?> {
                put(folderKey(account, "folders"), encodeChatFolderList(normalized.folders))
                normalized.membership.forEach { (id, chats) ->
                    put(folderKey(account, "m", id), secureStore.encodeStringSet(chats))
                }
                normalized.exclusions.forEach { (id, chats) ->
                    put(folderKey(account, "x", id), secureStore.encodeStringSet(chats))
                }
            }
        if (durable) {
            check(secureStore.commitSnapshotMigrationLocked(changes, emptySet()))
        } else {
            writeChangesLocked(changes)
        }
        _state.value = _state.value + (account to normalized)
    }

    companion object {
        private const val PREFERENCES_NAME = "whitenoise.chat_folders"
        private const val RULE_STORE_VERSION = 2
        private const val STORE_VERSION = 3
        private const val DEFAULT_GROUPS_ORDER = 3

        const val SYSTEM_FOLDER_CHATS_ID = "system:chats"
        const val SYSTEM_FOLDER_UNREAD_ID = "system:unread"
        const val SYSTEM_FOLDER_ARCHIVED_ID = "system:archived"
        const val SYSTEM_FOLDER_GROUPS_ID = "system:groups"

        internal fun systemFolders(): List<ChatFolder> =
            listOf(
                ChatFolder(SYSTEM_FOLDER_CHATS_ID, "", "", 0, SystemFolderKind.CHATS, showWhenEmpty = true),
                ChatFolder(SYSTEM_FOLDER_UNREAD_ID, "", "", 1, SystemFolderKind.UNREAD),
                ChatFolder(SYSTEM_FOLDER_ARCHIVED_ID, "", "", 2, SystemFolderKind.ARCHIVED),
                ChatFolder(SYSTEM_FOLDER_GROUPS_ID, "", "", DEFAULT_GROUPS_ORDER, SystemFolderKind.GROUPS),
            )

        internal fun defaultRuleFor(kind: SystemFolderKind): ChatFolderRule =
            when (kind) {
                SystemFolderKind.CHATS -> ChatFolderRule(includeAll = true, includeMuted = true)
                SystemFolderKind.UNREAD -> ChatFolderRule(unreadOnly = true, includeMuted = true)
                SystemFolderKind.ARCHIVED -> ChatFolderRule(archivedOnly = true, includeMuted = true)
                SystemFolderKind.GROUPS -> ChatFolderRule(groupsOnly = true, includeMuted = true)
            }

        private fun nextOrder(state: ChatFolderAccountState): Int = (state.folders.maxOfOrNull { it.order } ?: -1) + 1

        private fun encodedDefaultRule(kind: SystemFolderKind): String {
            val rule = defaultRuleFor(kind)
            return encodeChatFolderRule(rule).toString()
        }

        private fun folderKey(
            account: String,
            part: String,
            id: String? = null,
        ): String = if (id == null) "cf:$account:$part" else "cf:$account:$part:$id"
    }
}
