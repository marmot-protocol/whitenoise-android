package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.util.UUID

/** Standard chat views, seeded as editable default folders. */
enum class SystemFolderKind { CHATS, UNREAD, ARCHIVED, GROUPS }

enum class ChatFolderSort { RECENT, NAME, UNREAD }

/**
 * [systemKind] marks a folder seeded from a default template. It carries no
 * capability lock — seeded folders rename, delete, reorder, and re-rule like
 * any other — it only names which localized label an un-renamed default
 * shows, and which defaults a Restore action still needs to re-add.
 */
data class ChatFolder(
    val id: String,
    val name: String,
    val description: String,
    val order: Int,
    val systemKind: SystemFolderKind?,
    val showWhenEmpty: Boolean = false,
    val sort: ChatFolderSort = ChatFolderSort.RECENT,
)

/**
 * Optional automatic-membership rule for one folder. `chatFolderQuery` turns
 * it into a native chat-list query that MarmotKit matches over every chat;
 * participant rules, which MarmotKit cannot match yet, are evaluated against
 * the loaded chat list by `chatFolderChatIds`. Absent fields in a stored rule
 * (and a folder with no stored rule at all) fall back to these defaults —
 * folders saved before rules existed stay manual-only.
 */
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
    /** Versioned prototype payload. Preserve unsupported versions verbatim rather than opening the rule. */
    val smartFilter: String? = null,
    val includeAll: Boolean = false,
)

/** One account's folder state: ordered folders, manual memberships, rules. */
data class ChatFolderAccountState(
    val folders: List<ChatFolder> = emptyList(),
    val membership: Map<String, Set<String>> = emptyMap(),
    val rules: Map<String, ChatFolderRule> = emptyMap(),
    val exclusions: Map<String, Set<String>> = emptyMap(),
)

/**
 * Device-local chat folders, per account. Stored encrypted at rest via [ChatFolderSecureStore]
 * (Keystore-backed AES-256-GCM) with one-way migration from legacy plaintext preferences.
 */
@Suppress("TooManyFunctions")
class ChatFolderPreferences(
    context: Context,
    internal val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    private val asyncOnMain: Boolean = false,
) {
    private val appContext = context.applicationContext
    internal val secureStore: ChatFolderSecureStore by lazy {
        ChatFolderSecureStore.create(appContext, preferences)
    }
    internal val mutationLock = Any()
    internal val diskWriteLock = Any()
    internal val activeWarms = mutableListOf<ChatFolderWarmFence>()

    @VisibleForTesting
    internal var onWarmSnapshotReadForTest: (() -> Unit)? = null
    private val _state = MutableStateFlow<Map<String, ChatFolderAccountState>>(emptyMap())
    val state: StateFlow<Map<String, ChatFolderAccountState>> = _state.asStateFlow()

    /** Records an account-scoped wipe predicate for in-flight warm-ups; caller must hold [mutationLock]. */
    internal fun recordActiveAccountWipeLocked(removeAccount: (String) -> Boolean) {
        activeWarms.forEach { it.wipePredicates += removeAccount }
    }

    /** Pre-opens the encrypted store and warms [accounts] off Main, fenced per account against concurrent wipes. */
    internal fun warm(accounts: Collection<String>) {
        val normalized = accounts.mapNotNull(::normalizedAccount).distinct()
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
                    if (account !in updated && latestWipes.none { it(account) }) {
                        updated[account] = plan.first
                    }
                }
                _state.value = updated
            }
        }
    }

    private fun publishLoadedAccount(account: String) {
        if (account in _state.value) return
        warm(listOf(account))
    }

    @VisibleForTesting
    internal fun awaitPendingWrites() = secureStore.drainPendingWrites()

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

    /** Evicts cached in-memory folder state for [accounts]; caller must hold [mutationLock]. */
    internal fun dropCachedAccountsLocked(accounts: Set<String>) {
        _state.value = _state.value - accounts
    }

    /** Ordered folders for [accountRef], seeding the system folders on first read. */
    fun foldersFor(accountRef: String): List<ChatFolder> {
        val account = normalizedAccount(accountRef) ?: return emptyList()
        return synchronized(mutationLock) { loadAccount(account).folders }
    }

    fun membershipFor(
        accountRef: String,
        folderId: String,
    ): Set<String> {
        val account = normalizedAccount(accountRef) ?: return emptySet()
        return synchronized(mutationLock) { loadAccount(account).membership[folderId].orEmpty() }
    }

    fun createFolder(
        accountRef: String,
        name: String,
        description: String = "",
    ): ChatFolder? {
        val account = normalizedAccount(accountRef)
        val trimmedName = name.trim().takeIf { it.isNotEmpty() }
        if (account == null || trimmedName == null) return null
        return synchronized(mutationLock) {
            loadAccount(account)
            val current = _state.value[account] ?: return@synchronized null
            val folder =
                ChatFolder(
                    id = UUID.randomUUID().toString(),
                    name = trimmedName,
                    description = description.trim(),
                    order = (current.folders.maxOfOrNull { it.order } ?: -1) + 1,
                    systemKind = null,
                )
            persistFolders(account, current.copy(folders = current.folders + folder))
            folder
        }
    }

    /**
     * Apply every editor field in one preference edit and one observable state transition.
     * A null [name] preserves an existing folder's stored name, including an unnamed localized default.
     * The caller must first initialize this account through [foldersFor]; an unloaded account is rejected
     * without seeding, migrating or publishing. New folders require a nonblank name; missing targets are
     * never recreated. Disk persistence keeps
     * the store's existing asynchronous apply policy; this does not claim synchronous durable storage.
     */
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
        val account = normalizedAccount(accountRef)
        val trimmedName = name?.trim()
        val invalidName = trimmedName != null && trimmedName.isEmpty()
        val unnamedNewFolder = folderId == null && trimmedName == null
        if (account == null || invalidName || unnamedNewFolder) return null
        return synchronized(mutationLock) {
            val current = _state.value[account] ?: return@synchronized null
            val existing = folderId?.let { id -> current.folders.firstOrNull { it.id == id } }
            if (folderId != null && existing == null) return@synchronized null
            val visibleWhenEmpty = folderDraftVisibility(showWhenEmpty, existing)
            val folderSort = folderDraftSort(sort, existing)
            val folder =
                existing?.copy(
                    name = trimmedName ?: existing.name,
                    description = description.trim(),
                    showWhenEmpty = visibleWhenEmpty,
                    sort = folderSort,
                ) ?: ChatFolder(
                    id = UUID.randomUUID().toString(),
                    name = requireNotNull(trimmedName),
                    description = description.trim(),
                    order = (current.folders.maxOfOrNull { it.order } ?: -1) + 1,
                    systemKind = null,
                    showWhenEmpty = visibleWhenEmpty,
                    sort = folderSort,
                )
            persistFolderDraft(account, current, folder, existing == null, manualChatIds, rule)
            folder
        }
    }

    private fun folderDraftVisibility(
        requested: Boolean?,
        existing: ChatFolder?,
    ): Boolean = requested ?: existing?.showWhenEmpty ?: false

    private fun folderDraftSort(
        requested: ChatFolderSort?,
        existing: ChatFolder?,
    ): ChatFolderSort = requested ?: existing?.sort ?: ChatFolderSort.RECENT

    /**
     * Persist the entire draft atomically before publishing its single observable projection; caller holds
     * mutationLock.
     */
    @Suppress("LongParameterList")
    private fun persistFolderDraft(
        account: String,
        current: ChatFolderAccountState,
        folder: ChatFolder,
        isNew: Boolean,
        manualChatIds: Set<String>,
        rule: ChatFolderRule?,
    ) {
        val chats = manualChatIds.map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
        val folders =
            if (isNew) {
                current.folders + folder
            } else {
                current.folders.map {
                    if (it.id == folder.id) folder else it
                }
            }
        val deliberatelyAdded = chats - current.membership[folder.id].orEmpty()
        val remainingExclusions = current.exclusions[folder.id].orEmpty() - deliberatelyAdded
        val updated =
            current.copy(
                folders = folders.sortedBy { it.order },
                exclusions = current.exclusions + (folder.id to remainingExclusions),
                membership = current.membership + (folder.id to chats),
                rules = if (rule == null) current.rules - folder.id else current.rules + (folder.id to rule),
            )
        writeChangesLocked(
            mapOf(
                exclusionKey(account, folder.id) to secureStore.encodeStringSet(remainingExclusions),
                foldersKey(account) to folderListJson(updated.folders),
                membershipKey(account, folder.id) to secureStore.encodeStringSet(chats),
                ruleKey(account, folder.id) to rule?.let { ruleJson(it).toString() },
            ),
        )
        _state.value = _state.value + (account to updated)
    }

    fun renameFolder(
        accountRef: String,
        folderId: String,
        name: String,
    ): Boolean {
        val trimmed = name.trim().takeIf { it.isNotEmpty() } ?: return false
        return updateFolder(accountRef, folderId) { it.copy(name = trimmed) }
    }

    fun editFolderDescription(
        accountRef: String,
        folderId: String,
        description: String,
    ): Boolean = updateFolder(accountRef, folderId) { it.copy(description = description.trim()) }

    /** Deletes any folder, seeded defaults included — deletion is durable. */
    fun deleteFolder(
        accountRef: String,
        folderId: String,
    ): Boolean {
        val account = normalizedAccount(accountRef) ?: return false
        return synchronized(mutationLock) {
            val current = loadAccount(account)
            if (current.folders.none { it.id == folderId }) return@synchronized false
            // Purge the folder's own keys directly: persistFolders only visits
            // memberships still present in the map, so a deleted folder's
            // membership key would otherwise stay on disk forever.
            writeChangesLocked(
                mapOf(
                    ruleKey(account, folderId) to null,
                    membershipKey(account, folderId) to null,
                    exclusionKey(account, folderId) to null,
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
    }

    /** Reassigns [orderedIds]' folders their list positions; unknown ids ignored. */
    fun reorderFolders(
        accountRef: String,
        orderedIds: List<String>,
    ): Boolean {
        val account = normalizedAccount(accountRef) ?: return false
        return synchronized(mutationLock) {
            val current = loadAccount(account)
            val byId = current.folders.associateBy { it.id }
            val known = orderedIds.filter { it in byId }
            if (known.isEmpty()) return@synchronized false
            val reordered =
                known.mapIndexed { index, id -> byId.getValue(id).copy(order = index) } +
                    current.folders
                        .filterNot { it.id in known.toSet() }
                        .mapIndexed { index, folder -> folder.copy(order = known.size + index) }
            persistFolders(account, current.copy(folders = reordered.sortedBy { it.order }))
            true
        }
    }

    fun setChatInFolder(
        accountRef: String,
        folderId: String,
        chatId: String,
        included: Boolean,
    ): Boolean {
        val account = normalizedAccount(accountRef)
        val chat = chatId.trim().lowercase(java.util.Locale.ROOT).takeIf { it.isNotEmpty() }
        if (account == null || chat == null) return false
        return synchronized(mutationLock) {
            val current = loadAccount(account)
            if (current.folders.none { it.id == folderId }) return@synchronized false
            val chats = current.membership[folderId].orEmpty()
            val updated = if (included) chats + chat else chats - chat
            val excluded = current.exclusions[folderId].orEmpty()
            val remaining = if (included) excluded - chat else excluded
            if (updated == chats && remaining == excluded) return@synchronized false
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

    /** Exact conversation overrides are UI organization, never protocol membership. */
    fun excludedChats(
        accountRef: String,
        folderId: String,
    ): Set<String> {
        val account = normalizedAccount(accountRef) ?: return emptySet()
        return synchronized(mutationLock) { loadAccount(account).exclusions[folderId].orEmpty() }
    }

    fun excludeChat(
        accountRef: String,
        folderId: String,
        chatId: String,
    ): Boolean {
        val account = normalizedAccount(accountRef)
        val chat = chatId.trim().lowercase(java.util.Locale.ROOT)
        if (account == null || chat.isEmpty()) return false
        return synchronized(mutationLock) {
            val current = _state.value[account] ?: return@synchronized false
            if (current.folders.none { it.id == folderId }) return@synchronized false
            val excluded = current.exclusions[folderId].orEmpty()
            if (chat in excluded) return@synchronized false
            persistFolders(
                account,
                current.copy(
                    exclusions = current.exclusions + (folderId to (excluded + chat)),
                    membership = current.membership + (folderId to (current.membership[folderId].orEmpty() - chat)),
                ),
            )
            true
        }
    }

    fun folderRule(
        accountRef: String,
        folderId: String,
    ): ChatFolderRule? {
        val account = normalizedAccount(accountRef) ?: return null
        return synchronized(mutationLock) { loadAccount(account).rules[folderId] }
    }

    fun setFolderRule(
        accountRef: String,
        folderId: String,
        rule: ChatFolderRule?,
    ): Boolean {
        val account = normalizedAccount(accountRef) ?: return false
        return synchronized(mutationLock) {
            val current = loadAccount(account)
            if (current.folders.none { it.id == folderId }) return@synchronized false
            writeChangesLocked(mapOf(ruleKey(account, folderId) to rule?.let { ruleJson(it).toString() }))
            val rules = if (rule == null) current.rules - folderId else current.rules + (folderId to rule)
            _state.value = _state.value + (account to current.copy(rules = rules))
            true
        }
    }

    /** Sign-out/wipe hook: durably drops every folder key the account owns. */
    fun clearAllForAccount(accountRef: String): Boolean {
        val account = normalizedAccount(accountRef) ?: return false
        return removeMatchingAccounts(throwOnCommitFailure = false) { it == account }
    }

    private fun updateFolder(
        accountRef: String,
        folderId: String,
        transform: (ChatFolder) -> ChatFolder,
    ): Boolean {
        val account = normalizedAccount(accountRef) ?: return false
        return synchronized(mutationLock) {
            val current = loadAccount(account)
            val existing = current.folders.firstOrNull { it.id == folderId } ?: return@synchronized false
            val updated = transform(existing)
            if (updated == existing) return@synchronized false
            persistFolders(
                account,
                current.copy(folders = current.folders.map { if (it.id == folderId) updated else it }),
            )
            true
        }
    }

    /**
     * Re-adds whichever seeded defaults the account no longer has, with their
     * default rules, at the end of the current order. Explicit user action
     * only — a deliberately deleted default must never come back on its own.
     * Idempotent: defaults that still exist are left untouched.
     */
    fun restoreDefaultFolders(accountRef: String): Boolean {
        val account = normalizedAccount(accountRef) ?: return false
        return synchronized(mutationLock) {
            loadAccount(account)
            val current = _state.value[account] ?: return@synchronized false
            val presentIds = current.folders.mapTo(HashSet()) { it.id }
            val missing = systemFolders().filterNot { it.id in presentIds }
            if (missing.isEmpty()) return@synchronized false
            val nextOrder = (current.folders.maxOfOrNull { it.order } ?: -1) + 1
            val restored = missing.mapIndexed { index, seed -> seed.copy(order = nextOrder + index) }
            val ruleChanges = mutableMapOf<String, String?>()
            val restoredRules =
                restored.associate { folder ->
                    val rule = defaultRuleFor(folder.systemKind!!)
                    ruleChanges[ruleKey(account, folder.id)] = ruleJson(rule).toString()
                    folder.id to rule
                }
            writeChangesLocked(ruleChanges)
            persistFolders(
                account,
                current.copy(folders = current.folders + restored, rules = current.rules + restoredRules),
            )
            true
        }
    }

    // Loads (and lazily migrates) one account's state into the flow snapshot.
    private fun loadAccount(account: String): ChatFolderAccountState {
        val cached = _state.value[account]
        return when {
            cached != null -> cached
            isAsyncMainThread() -> {
                secureStore.enqueueRead { publishLoadedAccount(account) }
                ChatFolderAccountState()
            }
            else ->
                readAccountFromDisk(account)?.also { _state.value = _state.value + (account to it) }
                    ?: ChatFolderAccountState()
        }
    }

    // Fails closed when Keystore is unreadable: returns null without seeding or overwriting.
    @Suppress("ReturnCount")
    private fun readAccountFromDisk(account: String): ChatFolderAccountState? {
        val snapshot = secureStore.readSnapshotOffLock() ?: return null
        val (accountState, changes) = computeAccountPlan(account, snapshot.entries)
        val allChanges = LinkedHashMap<String, String?>(snapshot.legacyMissing)
        allChanges.putAll(changes)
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
        val parsed = stored[foldersKey(account)]?.let(::parseFolders)
        val folders =
            if (parsed == null) {
                seedDefaultChanges(account, changes)
            } else {
                collectSeededRuleChanges(account, parsed, stored, changes)
                collectChatsFolderChanges(account, parsed, stored, changes)
            }
        val effective =
            if (changes.isEmpty()) {
                stored
            } else {
                stored.toMutableMap().apply {
                    changes.forEach { (key, value) -> if (value == null) remove(key) else put(key, value) }
                }
            }
        val membership =
            folders.associate { folder ->
                folder.id to secureStore.decodeStringSet(effective[membershipKey(account, folder.id)])
            }
        val rules =
            folders
                .mapNotNull { folder -> readRule(effective[ruleKey(account, folder.id)])?.let { folder.id to it } }
                .toMap()
        val exclusions =
            folders.associate { folder ->
                folder.id to secureStore.decodeStringSet(effective[exclusionKey(account, folder.id)])
            }
        return ChatFolderAccountState(folders, membership, rules, exclusions) to changes
    }

    private fun seedDefaultChanges(
        account: String,
        changes: MutableMap<String, String?>,
    ): List<ChatFolder> {
        val seeded = systemFolders()
        changes[foldersKey(account)] = folderListJson(seeded)
        seeded.forEach { folder ->
            changes[ruleKey(account, folder.id)] = ruleJson(defaultRuleFor(folder.systemKind!!)).toString()
        }
        changes[versionKey(account)] = STORE_VERSION.toString()
        return seeded
    }

    /**
     * One-time upgrade for accounts written before defaults carried rules:
     * their behavior lived in hardcoded kind branches, so each seeded folder
     * without a stored rule gets its default rule persisted. Guarded by a
     * version stamp — a user later clearing a seeded folder's rule must not
     * see this resurrect it.
     */
    private fun collectSeededRuleChanges(
        account: String,
        folders: List<ChatFolder>,
        stored: Map<String, String>,
        changes: MutableMap<String, String?>,
    ) {
        if ((stored[versionKey(account)]?.toIntOrNull() ?: 1) >= RULE_STORE_VERSION) return
        folders
            .filter { it.systemKind != null && ruleKey(account, it.id) !in stored }
            .forEach { folder ->
                changes[ruleKey(account, folder.id)] = ruleJson(defaultRuleFor(folder.systemKind!!)).toString()
            }
        changes[versionKey(account)] = RULE_STORE_VERSION.toString()
    }

    private fun collectChatsFolderChanges(
        account: String,
        folders: List<ChatFolder>,
        stored: Map<String, String>,
        changes: MutableMap<String, String?>,
    ): List<ChatFolder> {
        if ((stored[versionKey(account)]?.toIntOrNull() ?: 1) >= STORE_VERSION) return folders
        val updated =
            if (folders.any { it.id == SYSTEM_FOLDER_CHATS_ID }) {
                folders
            } else {
                listOf(systemFolders().first()) + folders.mapIndexed { index, folder -> folder.copy(order = index + 1) }
            }
        changes[foldersKey(account)] = folderListJson(updated)
        if (folders.none { it.id == SYSTEM_FOLDER_CHATS_ID }) {
            changes[ruleKey(account, SYSTEM_FOLDER_CHATS_ID)] =
                ruleJson(defaultRuleFor(SystemFolderKind.CHATS)).toString()
        }
        changes[versionKey(account)] = STORE_VERSION.toString()
        return updated
    }

    private fun readRule(raw: String?): ChatFolderRule? = decodeChatFolderRule(raw)

    private fun ruleJson(rule: ChatFolderRule): JSONObject = encodeChatFolderRule(rule)

    private fun persistFolders(
        account: String,
        updated: ChatFolderAccountState,
    ) {
        val normalized = updated.copy(folders = updated.folders.sortedBy { it.order })
        val changes =
            buildMap<String, String?> {
                put(foldersKey(account), folderListJson(normalized.folders))
                normalized.membership.forEach { (folderId, chats) ->
                    put(membershipKey(account, folderId), secureStore.encodeStringSet(chats))
                }
                normalized.exclusions.forEach { (folderId, chats) ->
                    put(exclusionKey(account, folderId), secureStore.encodeStringSet(chats))
                }
            }
        writeChangesLocked(changes)
        _state.value = _state.value + (account to normalized)
    }

    /** Shared serialization ensures atomic editor saves retain the existing on-disk folder schema. */
    private fun folderListJson(folders: List<ChatFolder>): String = encodeChatFolderList(folders)

    // Null only when the blob is unparseable JSON — the caller then reseeds.
    // A parsed empty list is respected: deleting every folder is a valid
    // state, not corruption to repair.
    private fun parseFolders(raw: String): List<ChatFolder>? = decodeChatFolderList(raw)

    private fun normalizedAccount(accountRef: String): String? = accountRef.trim().takeIf { it.isNotEmpty() }

    companion object {
        private const val PREFERENCES_NAME = "whitenoise.chat_folders"

        // Bumped when defaults became first-class folders carrying real rules,
        // so the rule backfill for older accounts runs exactly once.
        private const val RULE_STORE_VERSION = 2
        private const val STORE_VERSION = 3
        private const val DEFAULT_GROUPS_ORDER = 3

        // Stable ids so the chip row and future deep links can reference the
        // absorbed system folders without a per-account lookup.
        const val SYSTEM_FOLDER_CHATS_ID = "system:chats"
        const val SYSTEM_FOLDER_UNREAD_ID = "system:unread"
        const val SYSTEM_FOLDER_ARCHIVED_ID = "system:archived"
        const val SYSTEM_FOLDER_GROUPS_ID = "system:groups"

        internal fun systemFolders(): List<ChatFolder> =
            listOf(
                systemFolder(SYSTEM_FOLDER_CHATS_ID, 0, SystemFolderKind.CHATS).copy(showWhenEmpty = true),
                systemFolder(SYSTEM_FOLDER_UNREAD_ID, 1, SystemFolderKind.UNREAD),
                systemFolder(SYSTEM_FOLDER_ARCHIVED_ID, 2, SystemFolderKind.ARCHIVED),
                systemFolder(SYSTEM_FOLDER_GROUPS_ID, DEFAULT_GROUPS_ORDER, SystemFolderKind.GROUPS),
            )

        private fun systemFolder(
            id: String,
            order: Int,
            kind: SystemFolderKind,
        ): ChatFolder = ChatFolder(id, name = "", description = "", order = order, systemKind = kind)

        /** The rule a default is seeded with — its old hardcoded chip behavior, expressed as a rule. */
        internal fun defaultRuleFor(kind: SystemFolderKind): ChatFolderRule =
            when (kind) {
                SystemFolderKind.CHATS -> ChatFolderRule(includeAll = true, includeMuted = true)
                SystemFolderKind.UNREAD -> ChatFolderRule(unreadOnly = true, includeMuted = true)
                SystemFolderKind.ARCHIVED -> ChatFolderRule(archivedOnly = true, includeMuted = true)
                SystemFolderKind.GROUPS -> ChatFolderRule(groupsOnly = true, includeMuted = true)
            }

        private fun accountKeyPrefix(account: String): String = "cf:$account:"

        private fun versionKey(account: String): String = "${accountKeyPrefix(account)}v"

        private fun foldersKey(account: String): String = "${accountKeyPrefix(account)}folders"

        private fun membershipKey(
            account: String,
            folderId: String,
        ): String = "${accountKeyPrefix(account)}m:$folderId"

        private fun exclusionKey(
            account: String,
            folderId: String,
        ): String = "${accountKeyPrefix(account)}x:$folderId"

        private fun ruleKey(
            account: String,
            folderId: String,
        ): String = "${accountKeyPrefix(account)}r:$folderId"
    }
}
