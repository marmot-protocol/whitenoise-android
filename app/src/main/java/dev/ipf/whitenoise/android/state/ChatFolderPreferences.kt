package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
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
 * Device-local chat folders, per account. Same local UI-state pattern as the
 * contact nickname/notes and mute stores: plain SharedPreferences, no engine
 * or protocol involvement — folders are private organization, never shared
 * group state. The three legacy filter chips are migrated to system folders
 * on an account's first read, so ordering and hide-when-empty become uniform
 * across system and custom folders with no user-visible behavior change.
 */
@Suppress("TooManyFunctions")
class ChatFolderPreferences(
    context: Context,
    internal val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
) {
    internal val mutationLock = Any()
    private val _state = MutableStateFlow<Map<String, ChatFolderAccountState>>(emptyMap())
    val state: StateFlow<Map<String, ChatFolderAccountState>> = _state.asStateFlow()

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
            val current = loadAccount(account)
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
        val edit = preferences.edit()
        if (remainingExclusions.isEmpty()) {
            edit.remove(exclusionKey(account, folder.id))
        } else {
            edit.putStringSet(exclusionKey(account, folder.id), remainingExclusions)
        }
        edit.putString(foldersKey(account), folderListJson(updated.folders))
        if (chats.isEmpty()) {
            edit.remove(membershipKey(account, folder.id))
        } else {
            edit.putStringSet(membershipKey(account, folder.id), chats)
        }
        if (rule == null) {
            edit.remove(ruleKey(account, folder.id))
        } else {
            edit.putString(ruleKey(account, folder.id), ruleJson(rule).toString())
        }
        edit.apply()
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
            preferences
                .edit()
                .remove(ruleKey(account, folderId))
                .remove(membershipKey(account, folderId))
                .remove(exclusionKey(account, folderId))
                .apply()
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

    /** Drops one exact exclusion without adding the chat to the folder's manual members. */
    fun restoreExcludedChat(
        accountRef: String,
        folderId: String,
        chatId: String,
    ): Boolean {
        val account = normalizedAccount(accountRef)
        val chat = chatId.trim().lowercase(java.util.Locale.ROOT)
        if (account == null || chat.isEmpty()) return false
        return synchronized(mutationLock) {
            val current = loadAccount(account)
            if (current.folders.none { it.id == folderId }) return@synchronized false
            val excluded = current.exclusions[folderId].orEmpty()
            if (chat !in excluded) return@synchronized false
            persistFolders(account, current.copy(exclusions = current.exclusions + (folderId to (excluded - chat))))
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
            val edit = preferences.edit()
            if (rule == null) {
                edit.remove(ruleKey(account, folderId))
            } else {
                edit.putString(ruleKey(account, folderId), ruleJson(rule).toString())
            }
            edit.apply()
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
            val current = loadAccount(account)
            val presentIds = current.folders.mapTo(HashSet()) { it.id }
            val missing = systemFolders().filterNot { it.id in presentIds }
            if (missing.isEmpty()) return@synchronized false
            val nextOrder = (current.folders.maxOfOrNull { it.order } ?: -1) + 1
            val restored = missing.mapIndexed { index, seed -> seed.copy(order = nextOrder + index) }
            val edit = preferences.edit()
            val restoredRules =
                restored.associate { folder ->
                    val rule = defaultRuleFor(folder.systemKind!!)
                    edit.putString(ruleKey(account, folder.id), ruleJson(rule).toString())
                    folder.id to rule
                }
            edit.apply()
            persistFolders(
                account,
                current.copy(folders = current.folders + restored, rules = current.rules + restoredRules),
            )
            true
        }
    }

    // Loads (and lazily migrates) one account's state into the flow snapshot.
    private fun loadAccount(account: String): ChatFolderAccountState {
        _state.value[account]?.let { return it }
        val storedFolders = preferences.getString(foldersKey(account), null)
        // A stored empty list is a real user state (every folder deleted) and
        // must survive reloads — only a never-seeded account (no key) or an
        // unparseable blob seeds the defaults.
        val folders =
            (storedFolders?.let(::parseFolders) ?: seedDefaults(account))
                .also { migrateSeededRules(account, it) }
                .let { migrateChatsFolder(account, it) }
        val membership =
            folders.associate { folder ->
                folder.id to
                    preferences
                        .getStringSet(membershipKey(account, folder.id), emptySet())
                        .orEmpty()
                        .toSet()
            }
        val rules =
            folders
                .mapNotNull { folder -> readRule(account, folder.id)?.let { folder.id to it } }
                .toMap()
        val exclusions =
            folders.associate { folder ->
                folder.id to preferences.getStringSet(exclusionKey(account, folder.id), emptySet()).orEmpty().toSet()
            }
        val loaded =
            ChatFolderAccountState(folders = folders, membership = membership, rules = rules, exclusions = exclusions)
        _state.value = _state.value + (account to loaded)
        return loaded
    }

    private fun seedDefaults(account: String): List<ChatFolder> {
        val seeded = systemFolders()
        persistFolderList(account, seeded)
        val edit = preferences.edit()
        seeded.forEach { folder ->
            edit.putString(ruleKey(account, folder.id), ruleJson(defaultRuleFor(folder.systemKind!!)).toString())
        }
        edit.putInt(versionKey(account), STORE_VERSION).apply()
        return seeded
    }

    /**
     * One-time upgrade for accounts written before defaults carried rules:
     * their behavior lived in hardcoded kind branches, so each seeded folder
     * without a stored rule gets its default rule persisted. Guarded by a
     * version stamp — a user later clearing a seeded folder's rule must not
     * see this resurrect it.
     */
    private fun migrateSeededRules(
        account: String,
        folders: List<ChatFolder>,
    ) {
        if (preferences.getInt(versionKey(account), 1) >= RULE_STORE_VERSION) return
        val edit = preferences.edit()
        folders
            .filter { it.systemKind != null && !preferences.contains(ruleKey(account, it.id)) }
            .forEach { folder ->
                edit.putString(ruleKey(account, folder.id), ruleJson(defaultRuleFor(folder.systemKind!!)).toString())
            }
        edit.putInt(versionKey(account), RULE_STORE_VERSION).apply()
    }

    private fun migrateChatsFolder(
        account: String,
        folders: List<ChatFolder>,
    ): List<ChatFolder> {
        if (preferences.getInt(versionKey(account), 1) >= STORE_VERSION) return folders
        val updated =
            if (folders.any { it.id == SYSTEM_FOLDER_CHATS_ID }) {
                folders
            } else {
                listOf(systemFolders().first()) + folders.mapIndexed { index, folder -> folder.copy(order = index + 1) }
            }
        val edit = preferences.edit().putString(foldersKey(account), folderListJson(updated))
        if (folders.none { it.id == SYSTEM_FOLDER_CHATS_ID }) {
            edit.putString(
                ruleKey(account, SYSTEM_FOLDER_CHATS_ID),
                ruleJson(defaultRuleFor(SystemFolderKind.CHATS)).toString(),
            )
        }
        edit.putInt(versionKey(account), STORE_VERSION).apply()
        return updated
    }

    private fun readRule(
        account: String,
        folderId: String,
    ): ChatFolderRule? {
        val raw = preferences.getString(ruleKey(account, folderId), null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            ChatFolderRule(
                includeMemberPubkeys = json.optJSONArray(RULE_MEMBERS).toStringSet(),
                unreadOnly = json.optBoolean(RULE_UNREAD_ONLY, false),
                includeMuted = json.optBoolean(RULE_INCLUDE_MUTED, false),
                keyword = json.optString(RULE_KEYWORD).takeIf { it.isNotBlank() },
                groupsOnly = json.optBoolean(RULE_GROUPS_ONLY, false),
                archivedOnly = json.optBoolean(RULE_ARCHIVED_ONLY, false),
                unreadMentionsOnly = json.optBoolean(RULE_UNREAD_MENTIONS_ONLY, false),
                directChatsOnly = json.optBoolean(RULE_DIRECT_CHATS_ONLY, false),
                pinnedOnly = json.optBoolean(RULE_PINNED_ONLY, false),
                smartFilter = if (json.has("smartFilter")) json.getString("smartFilter") else null,
                includeAll = json.optBoolean("includeAll", false),
            )
        }.getOrNull()
    }

    private fun ruleJson(rule: ChatFolderRule): JSONObject {
        val json =
            JSONObject()
                .put(RULE_MEMBERS, JSONArray(rule.includeMemberPubkeys.toList()))
                .put(RULE_UNREAD_ONLY, rule.unreadOnly)
                .put(RULE_INCLUDE_MUTED, rule.includeMuted)
                .put(RULE_GROUPS_ONLY, rule.groupsOnly)
                .put(RULE_ARCHIVED_ONLY, rule.archivedOnly)
                .put(RULE_UNREAD_MENTIONS_ONLY, rule.unreadMentionsOnly)
                .put(RULE_DIRECT_CHATS_ONLY, rule.directChatsOnly)
                .put(RULE_PINNED_ONLY, rule.pinnedOnly)
                .put("includeAll", rule.includeAll)
        rule.smartFilter?.let { json.put("smartFilter", it) }
        rule.keyword?.takeIf { it.isNotBlank() }?.let { json.put(RULE_KEYWORD, it.trim()) }
        return json
    }

    private fun persistFolders(
        account: String,
        updated: ChatFolderAccountState,
    ) {
        val normalized = updated.copy(folders = updated.folders.sortedBy { it.order })
        persistFolderList(account, normalized.folders)
        val edit = preferences.edit()
        normalized.membership.forEach { (folderId, chats) ->
            if (chats.isEmpty()) {
                edit.remove(membershipKey(account, folderId))
            } else {
                edit.putStringSet(membershipKey(account, folderId), chats)
            }
        }
        normalized.exclusions.forEach { (folderId, chats) ->
            if (chats.isEmpty()) {
                edit.remove(exclusionKey(account, folderId))
            } else {
                edit.putStringSet(exclusionKey(account, folderId), chats)
            }
        }
        edit.apply()
        _state.value = _state.value + (account to normalized)
    }

    /** Keep existing single-field callers on their original asynchronous persistence policy. */
    private fun persistFolderList(
        account: String,
        folders: List<ChatFolder>,
    ) {
        preferences.edit().putString(foldersKey(account), folderListJson(folders)).apply()
    }

    /** Shared serialization ensures atomic editor saves retain the existing on-disk folder schema. */
    private fun folderListJson(folders: List<ChatFolder>): String =
        JSONArray()
            .apply {
                folders.forEach { folder ->
                    put(
                        JSONObject()
                            .put(FIELD_ID, folder.id)
                            .put(FIELD_NAME, folder.name)
                            .put(FIELD_DESCRIPTION, folder.description)
                            .put(FIELD_SHOW_WHEN_EMPTY, folder.showWhenEmpty)
                            .put(FIELD_ORDER, folder.order)
                            .put(FIELD_SYSTEM_KIND, folder.systemKind?.name)
                            .put("sort", folder.sort.name),
                    )
                }
            }.toString()

    // Null only when the blob is unparseable JSON — the caller then reseeds.
    // A parsed empty list is respected: deleting every folder is a valid
    // state, not corruption to repair.
    private fun parseFolders(raw: String): List<ChatFolder>? =
        runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val json = array.optJSONObject(index) ?: return@mapNotNull null
                val id = json.optString(FIELD_ID).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val kind =
                    json
                        .optString(FIELD_SYSTEM_KIND)
                        .takeIf { it.isNotEmpty() }
                        ?.let { name -> SystemFolderKind.entries.firstOrNull { it.name == name } }
                ChatFolder(
                    id = id,
                    name = json.optString(FIELD_NAME),
                    description = json.optString(FIELD_DESCRIPTION),
                    order = json.optInt(FIELD_ORDER, 0),
                    systemKind = kind,
                    showWhenEmpty = json.optBoolean(FIELD_SHOW_WHEN_EMPTY, false),
                    sort =
                        ChatFolderSort.entries.firstOrNull { it.name == json.optString("sort") }
                            ?: ChatFolderSort.RECENT,
                )
            }
        }.getOrNull()
            ?.sortedBy { it.order }

    private fun normalizedAccount(accountRef: String): String? = accountRef.trim().takeIf { it.isNotEmpty() }

    companion object {
        private const val PREFERENCES_NAME = "whitenoise.chat_folders"
        private const val FIELD_ID = "id"
        private const val FIELD_NAME = "name"
        private const val FIELD_SHOW_WHEN_EMPTY = "showWhenEmpty"
        private const val FIELD_DESCRIPTION = "description"
        private const val FIELD_ORDER = "order"
        private const val FIELD_SYSTEM_KIND = "systemKind"
        private const val RULE_MEMBERS = "includeMemberPubkeys"
        private const val RULE_UNREAD_ONLY = "unreadOnly"
        private const val RULE_INCLUDE_MUTED = "includeMuted"
        private const val RULE_KEYWORD = "keyword"
        private const val RULE_GROUPS_ONLY = "groupsOnly"
        private const val RULE_ARCHIVED_ONLY = "archivedOnly"
        private const val RULE_UNREAD_MENTIONS_ONLY = "unreadMentionsOnly"
        private const val RULE_DIRECT_CHATS_ONLY = "directChatsOnly"
        private const val RULE_PINNED_ONLY = "pinnedOnly"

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

        private fun JSONArray?.toStringSet(): Set<String> {
            if (this == null) return emptySet()
            return (0 until length()).mapNotNull { optString(it).takeIf { s -> s.isNotEmpty() } }.toSet()
        }
    }
}
