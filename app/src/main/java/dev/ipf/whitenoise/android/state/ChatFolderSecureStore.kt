@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import org.json.JSONArray
import org.json.JSONObject
import java.security.GeneralSecurityException

internal data class FolderDiskSnapshot(
    val entries: Map<String, String>,
    val legacyMissing: Map<String, String>,
    val legacyKeysToRemove: Set<String>,
)

/** Keystore-backed AES-256-GCM storage for [ChatFolderPreferences], migrating legacy `cf:*` keys one-way. */
internal class ChatFolderSecureStore private constructor(
    private val secureStore: KeystoreSecureStore,
    private val legacyPreferences: SharedPreferences,
) {
    @Volatile
    private var legacyMigrated = false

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

    @Suppress("ReturnCount")
    fun commitSnapshotMigrationLocked(
        changes: Map<String, String?>,
        legacyKeysToRemove: Set<String>,
    ): Boolean {
        if (changes.isNotEmpty()) {
            val entries = LinkedHashMap<String, String>()
            val removals = HashSet<String>()
            changes.forEach { (key, value) -> if (value == null) removals += key else entries[key] = value }
            val committed =
                try {
                    secureStore.writeAllDurably(entries, removals)
                } catch (failure: GeneralSecurityException) {
                    throw (failure.cause as? IllegalStateException) ?: failure
                }
            if (!committed) return false
        }
        if (legacyKeysToRemove.isNotEmpty()) {
            val edit = legacyPreferences.edit()
            legacyKeysToRemove.forEach(edit::remove)
            if (edit.commit() && readLegacyEntries().isEmpty()) legacyMigrated = true
        } else if (!legacyMigrated && readLegacyEntries().isEmpty()) {
            legacyMigrated = true
        }
        return true
    }

    fun readAllOrNullLocked(): Map<String, String>? =
        try {
            migrateLegacyLocked()
            secureStore.readAll()
        } catch (_: GeneralSecurityException) {
            null
        }

    fun readAllLocked(): Map<String, String> = readAllOrNullLocked().orEmpty()

    fun decodeStringSet(raw: String?): Set<String> = decodeJsonStringSet(raw)

    fun encodeStringSet(values: Set<String>): String? = encodeJsonStringSet(values)

    fun writeAllLocked(changes: Map<String, String?>) {
        if (changes.isEmpty()) return
        migrateLegacyLocked()
        try {
            secureStore.writeAll(changes)
        } catch (failure: GeneralSecurityException) {
            throw (failure.cause as? IllegalStateException) ?: failure
        }
    }

    /** Acknowledges a folder snapshot even if a queued `apply()` already updated memory. */
    fun writeAllDurablyLocked(changes: Map<String, String?>): Boolean {
        val entries = LinkedHashMap<String, String>()
        val removals = HashSet<String>()
        changes.forEach { (key, value) -> if (value == null) removals += key else entries[key] = value }
        return secureStore.writeAllDurably(entries, removals, forceCommit = true)
    }

    fun enqueueWrite(task: () -> Unit) = ioExecutor.execute { runCatching(task) }

    fun enqueueRead(task: () -> Unit) = ioExecutor.execute { runCatching(task) }

    fun drainPendingWrites() = drainExecutor(ioExecutor)

    fun removeMatchingDurablyLocked(
        throwOnCommitFailure: Boolean,
        predicate: (String) -> Boolean,
    ): Pair<Boolean, Boolean> =
        removeMatchingSecureAndLegacy(
            secureStore = secureStore,
            policy =
                SecureStoreRemovalPolicy(
                    legacyPreferences = legacyPreferences,
                    failureMessage = if (throwOnCommitFailure) "chat folder cleanup not saved" else null,
                ),
            migrateLegacy = ::migrateLegacyLocked,
            predicate = predicate,
        )

    private fun readLegacyEntries(): Map<String, String> =
        legacyPreferences.all.entries
            .filter { (key, _) -> key.startsWith(LEGACY_KEY_PREFIX) }
            .mapNotNull { (key, value) ->
                when (value) {
                    is String -> key to value
                    is Number -> key to value.toString()
                    is Set<*> -> key to JSONArray(value.filterIsInstance<String>()).toString()
                    else -> null
                }
            }.toMap()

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
        if (missing.isNotEmpty() && !secureStore.putAllDurably(missing)) return
        val edit = legacyPreferences.edit()
        legacy.keys.forEach(edit::remove)
        if (edit.commit()) legacyMigrated = true
    }

    companion object {
        const val LEGACY_PREFERENCES_NAME = "whitenoise.chat_folders"
        const val SECURE_PREFERENCES_NAME = "whitenoise.chat_folders.keystore"
        private const val KEY_ALIAS = "whitenoise.chat_folders.aes_gcm.v1"
        private const val LEGACY_KEY_PREFIX = "cf:"
        private val ioExecutor = newSingleThreadDaemonExecutor("wn-chat-folder-io")
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)

        fun create(
            context: Context,
            legacyPreferences: SharedPreferences,
        ): ChatFolderSecureStore {
            val app = context.applicationContext
            val defaultLegacy = app.getSharedPreferences(LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
            val isDefault = legacyPreferences === defaultLegacy
            val secure =
                KeystoreSecureStore(
                    context = if (isDefault) app else null,
                    fileName = SECURE_PREFERENCES_NAME,
                    keyProvider = keyProviders.current,
                    cacheReads = true,
                    backingPreferences = if (isDefault) null else legacyPreferences,
                    rollbackOnFailedCommit = true,
                )
            return ChatFolderSecureStore(secure, legacyPreferences)
        }

        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keyProviders.install(provider)
    }
}

internal fun decodeChatFolderRule(raw: String?): ChatFolderRule? =
    raw?.let {
        runCatching {
            val json = JSONObject(it)
            ChatFolderRule(
                includeMemberPubkeys = decodeJsonStringSet(json.optJSONArray("includeMemberPubkeys")?.toString()),
                unreadOnly = json.optBoolean("unreadOnly", false),
                includeMuted = json.optBoolean("includeMuted", false),
                keyword = json.optString("keyword").takeIf(String::isNotBlank),
                groupsOnly = json.optBoolean("groupsOnly", false),
                archivedOnly = json.optBoolean("archivedOnly", false),
                unreadMentionsOnly = json.optBoolean("unreadMentionsOnly", false),
                directChatsOnly = json.optBoolean("directChatsOnly", false),
                pinnedOnly = json.optBoolean("pinnedOnly", false),
                smartFilter = if (json.has("smartFilter")) json.getString("smartFilter") else null,
                includeAll = json.optBoolean("includeAll", false),
            )
        }.getOrNull()
    }

internal fun encodeChatFolderRule(rule: ChatFolderRule): JSONObject =
    JSONObject()
        .put("includeMemberPubkeys", JSONArray(rule.includeMemberPubkeys.toList()))
        .put("unreadOnly", rule.unreadOnly)
        .put("includeMuted", rule.includeMuted)
        .put("groupsOnly", rule.groupsOnly)
        .put("archivedOnly", rule.archivedOnly)
        .put("unreadMentionsOnly", rule.unreadMentionsOnly)
        .put("directChatsOnly", rule.directChatsOnly)
        .put("pinnedOnly", rule.pinnedOnly)
        .put("includeAll", rule.includeAll)
        .apply {
            rule.smartFilter?.let { put("smartFilter", it) }
            rule.keyword?.takeIf(String::isNotBlank)?.let { put("keyword", it.trim()) }
        }

internal fun encodeChatFolderList(folders: List<ChatFolder>): String =
    JSONArray()
        .apply {
            folders.forEach { folder ->
                put(
                    JSONObject()
                        .put("id", folder.id)
                        .put("name", folder.name)
                        .put("description", folder.description)
                        .put("showWhenEmpty", folder.showWhenEmpty)
                        .put("order", folder.order)
                        .put("systemKind", folder.systemKind?.name)
                        .put("sort", folder.sort.name),
                )
            }
        }.toString()

internal fun decodeChatFolderList(raw: String): List<ChatFolder>? =
    runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            val json = array.optJSONObject(index) ?: return@mapNotNull null
            val id = json.optString("id").takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val kind =
                json
                    .optString("systemKind")
                    .takeIf(String::isNotEmpty)
                    ?.let { name -> SystemFolderKind.entries.firstOrNull { it.name == name } }
            ChatFolder(
                id = id,
                name = json.optString("name"),
                description = json.optString("description"),
                order = json.optInt("order", 0),
                systemKind = kind,
                showWhenEmpty = json.optBoolean("showWhenEmpty", false),
                sort =
                    ChatFolderSort.entries.firstOrNull { it.name == json.optString("sort") }
                        ?: ChatFolderSort.RECENT,
            )
        }
    }.getOrNull()
        ?.sortedBy { it.order }
