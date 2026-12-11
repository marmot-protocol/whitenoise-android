@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import org.json.JSONArray
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.util.concurrent.Executors

/** Read-only snapshot of sealed and unmigrated legacy folder entries, prepared off-lock before fenced commit. */
internal data class FolderDiskSnapshot(
    val entries: Map<String, String>,
    val legacyMissing: Map<String, String>,
    val legacyKeysToRemove: Set<String>,
)

/**
 * Keystore-backed AES-256-GCM storage for [ChatFolderPreferences].
 *
 * Production writes all folder definitions, memberships, exclusions, and keyword/smart-filter rules as a
 * single sealed payload in [SECURE_PREFERENCES_NAME] and performs a one-way legacy migration from plaintext
 * `whitenoise.chat_folders`, removing migrated plaintext keys synchronously with `commit()`.
 */
internal class ChatFolderSecureStore private constructor(
    private val secureStore: KeystoreSecureStore,
    private val legacyPreferences: SharedPreferences,
) {
    @Volatile
    private var legacyMigrated = false

    /**
     * Reads the decrypted folder map and any unmigrated legacy entries purely in memory without writing to disk.
     * Returns null when the Keystore cannot be opened so callers fail closed without overwriting stored folders.
     */
    fun readSnapshotOffLock(): FolderDiskSnapshot? =
        try {
            val existing = secureStore.readAll()
            val legacy = if (legacyMigrated) emptyMap() else readLegacyEntries()
            val missing = legacy.filterKeys { it !in existing }
            FolderDiskSnapshot(
                entries = if (missing.isEmpty()) existing else existing + missing,
                legacyMissing = missing,
                legacyKeysToRemove = legacy.keys,
            )
        } catch (_: GeneralSecurityException) {
            null
        }

    /** Commits fenced snapshot migration writes durably and retires legacy plaintext keys only after commit. */
    @Suppress("ReturnCount")
    fun commitSnapshotMigrationLocked(
        changes: Map<String, String?>,
        legacyKeysToRemove: Set<String>,
    ): Boolean {
        val committed =
            if (changes.isEmpty()) {
                true
            } else {
                val entries = LinkedHashMap<String, String>()
                val removals = HashSet<String>()
                changes.forEach { (key, value) -> if (value == null) removals += key else entries[key] = value }
                try {
                    secureStore.writeAllDurably(entries, removals)
                } catch (failure: GeneralSecurityException) {
                    throw (failure.cause as? IllegalStateException) ?: failure
                }
            }
        if (!committed) return false
        if (legacyKeysToRemove.isNotEmpty()) {
            val edit = legacyPreferences.edit()
            legacyKeysToRemove.forEach(edit::remove)
            if (edit.commit() && readLegacyEntries().isEmpty()) {
                legacyMigrated = true
            }
        } else if (!legacyMigrated && readLegacyEntries().isEmpty()) {
            legacyMigrated = true
        }
        return true
    }

    /**
     * Reads the decrypted folder map after migrating any legacy plaintext entries.
     * Returns null when the Keystore cannot be opened so callers distinguish unreadable storage from an
     * unseeded account and never overwrite stored folders with defaults.
     */
    fun readAllOrNullLocked(): Map<String, String>? =
        try {
            migrateLegacyLocked()
            secureStore.readAll()
        } catch (_: GeneralSecurityException) {
            null
        }

    /** Reads the entire decrypted folder map after migrating any legacy plaintext entries. */
    fun readAllLocked(): Map<String, String> = readAllOrNullLocked().orEmpty()

    fun getStringLocked(key: String): String? = readAllLocked()[key]

    fun containsLocked(key: String): Boolean = key in readAllLocked()

    fun getIntLocked(
        key: String,
        defaultValue: Int,
    ): Int = readAllLocked()[key]?.toIntOrNull() ?: defaultValue

    fun getStringSetLocked(key: String): Set<String> {
        val raw = readAllLocked()[key] ?: return emptySet()
        return decodeStringSet(raw)
    }

    /** Decodes a JSON-encoded string set from an already-read sealed map. */
    fun decodeStringSet(raw: String?): Set<String> {
        if (raw == null) return emptySet()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotEmpty) }.toSet()
        }.getOrDefault(emptySet())
    }

    /** Applies [changes] (null removes a key) into the sealed store, propagating storage failures on write. */
    fun writeAllLocked(changes: Map<String, String?>) {
        if (changes.isEmpty()) return
        migrateLegacyLocked()
        try {
            secureStore.writeAll(changes)
        } catch (failure: GeneralSecurityException) {
            throw (failure.cause as? IllegalStateException) ?: failure
        }
    }

    /** Enqueues an off-Main Keystore write task onto the serialized IO queue so UI clicks never block on Keystore. */
    fun enqueueWrite(task: () -> Unit) {
        ioExecutor.execute {
            runCatching { task() }
        }
    }

    /** Enqueues an off-Main warm/load task onto the serialized IO queue. */
    fun enqueueRead(task: () -> Unit) {
        ioExecutor.execute {
            runCatching { task() }
        }
    }

    /** Waits for all queued off-Main folder reads/writes to finish before wipe or test assertions. */
    fun drainPendingWrites() {
        runCatching { ioExecutor.submit {}.get() }
    }

    /**
     * Removes every stored key matching [predicate] with a synchronous commit on both sealed and legacy stores.
     * Deletes matching legacy plaintext keys first so a Keystore failure during Sign Out & Wipe leaves zero
     * plaintext keys behind. Returns `(changed, committed)`.
     */
    @Suppress("ReturnCount")
    fun removeMatchingDurablyLocked(
        throwOnCommitFailure: Boolean,
        predicate: (String) -> Boolean,
    ): Pair<Boolean, Boolean> {
        val legacyKeys = legacyPreferences.all.keys.filter(predicate)
        var removedLegacy = false
        if (legacyKeys.isNotEmpty()) {
            val edit = legacyPreferences.edit()
            legacyKeys.forEach(edit::remove)
            val saved = edit.commit()
            if (!saved) {
                check(!throwOnCommitFailure) { "chat folder cleanup not saved" }
                return false to false
            }
            removedLegacy = true
        }
        val encrypted =
            try {
                migrateLegacyLocked()
                secureStore.readAll()
            } catch (failure: GeneralSecurityException) {
                if (throwOnCommitFailure) throw IllegalStateException("chat folder cleanup not saved", failure)
                return removedLegacy to false
            }
        val kept = encrypted.filterKeys { !predicate(it) }
        val removedEncrypted = kept.size != encrypted.size
        if (removedEncrypted) {
            val saved =
                try {
                    secureStore.replaceAllDurably(kept)
                } catch (_: GeneralSecurityException) {
                    false
                }
            if (!saved) {
                check(!throwOnCommitFailure) { "chat folder cleanup not saved" }
                return removedLegacy to false
            }
        }
        return (removedEncrypted || removedLegacy) to true
    }

    /** Encodes a string set as a JSON array string for storage inside the sealed string map. */
    fun encodeStringSet(values: Set<String>): String? {
        if (values.isEmpty()) return null
        return JSONArray(values.toList()).toString()
    }

    private fun readLegacyEntries(): Map<String, String> =
        legacyPreferences.all.entries
            .filter { (key, _) -> key.startsWith(LEGACY_KEY_PREFIX) }
            .mapNotNull { (key, value) ->
                when (value) {
                    is String -> key to value
                    is Number -> key to value.toString()
                    is Set<*> -> {
                        val items = value.filterIsInstance<String>()
                        key to JSONArray(items).toString()
                    }
                    else -> null
                }
            }.toMap()

    /** Moves legacy plaintext `cf:*` keys into [secureStore], then commits their deletion from [legacyPreferences]. */
    @Suppress("ReturnCount")
    private fun migrateLegacyLocked() {
        if (legacyMigrated) return
        val legacy = readLegacyEntries()
        if (legacy.isEmpty()) {
            legacyMigrated = true
            return
        }
        val existing = secureStore.readAll()
        val missing = legacy.filterKeys { it !in existing }
        val stored = missing.isEmpty() || secureStore.putAllDurably(missing)
        if (!stored) return
        val edit = legacyPreferences.edit()
        legacy.keys.forEach(edit::remove)
        if (edit.commit()) {
            legacyMigrated = true
        }
    }

    companion object {
        const val LEGACY_PREFERENCES_NAME = "whitenoise.chat_folders"
        const val SECURE_PREFERENCES_NAME = "whitenoise.chat_folders.keystore"
        private const val KEY_ALIAS = "whitenoise.chat_folders.aes_gcm.v1"
        private const val LEGACY_KEY_PREFIX = "cf:"

        private val ioExecutor =
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "wn-chat-folder-io").apply { isDaemon = true }
            }

        @Volatile
        private var keyProvider: SecureStoreKeyProvider = AndroidKeystoreSecretKeyProvider(KEY_ALIAS)

        fun create(
            context: Context,
            legacyPreferences: SharedPreferences,
        ): ChatFolderSecureStore {
            val app = context.applicationContext
            val defaultLegacy = app.getSharedPreferences(LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
            val secure =
                if (legacyPreferences === defaultLegacy) {
                    KeystoreSecureStore(
                        context = app,
                        fileName = SECURE_PREFERENCES_NAME,
                        keyProvider = keyProvider,
                        cacheReads = true,
                        rollbackOnFailedCommit = true,
                    )
                } else {
                    KeystoreSecureStore(
                        context = null,
                        fileName = SECURE_PREFERENCES_NAME,
                        keyProvider = keyProvider,
                        cacheReads = true,
                        backingPreferences = legacyPreferences,
                        rollbackOnFailedCommit = true,
                    )
                }
            return ChatFolderSecureStore(secure, legacyPreferences)
        }

        /** Robolectric cannot load Android Keystore; production always uses its Keystore-backed key. */
        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) {
            keyProvider = provider ?: AndroidKeystoreSecretKeyProvider(KEY_ALIAS)
        }
    }
}

private const val RULE_MEMBERS = "includeMemberPubkeys"
private const val RULE_UNREAD_ONLY = "unreadOnly"
private const val RULE_INCLUDE_MUTED = "includeMuted"
private const val RULE_KEYWORD = "keyword"
private const val RULE_GROUPS_ONLY = "groupsOnly"
private const val RULE_ARCHIVED_ONLY = "archivedOnly"
private const val RULE_UNREAD_MENTIONS_ONLY = "unreadMentionsOnly"
private const val RULE_DIRECT_CHATS_ONLY = "directChatsOnly"
private const val RULE_PINNED_ONLY = "pinnedOnly"

internal fun decodeChatFolderRule(raw: String?): ChatFolderRule? {
    if (raw == null) return null
    return runCatching {
        val json = JSONObject(raw)
        val members =
            json
                .optJSONArray(RULE_MEMBERS)
                ?.let { array ->
                    (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotEmpty) }.toSet()
                }.orEmpty()
        ChatFolderRule(
            includeMemberPubkeys = members,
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

internal fun encodeChatFolderRule(rule: ChatFolderRule): JSONObject {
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

private const val FIELD_ID = "id"
private const val FIELD_NAME = "name"
private const val FIELD_SHOW_WHEN_EMPTY = "showWhenEmpty"
private const val FIELD_DESCRIPTION = "description"
private const val FIELD_ORDER = "order"
private const val FIELD_SYSTEM_KIND = "systemKind"

internal fun encodeChatFolderList(folders: List<ChatFolder>): String =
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

internal fun decodeChatFolderList(raw: String): List<ChatFolder>? =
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
