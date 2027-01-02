@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import java.security.GeneralSecurityException

/** Keystore-backed AES-256-GCM storage for per-account, per-group hidden message ids ("Delete for me"). */
internal class MessageHideSecureStore private constructor(
    private val secureStore: KeystoreSecureStore,
    private val legacyPreferences: SharedPreferences,
) {
    @Volatile
    private var legacyMigrated = false

    @Synchronized
    fun readHiddenIdsOrNull(key: String): Set<String>? =
        try {
            migrateLegacyLocked()
            decodeIds(secureStore.readAll()[key])
        } catch (_: GeneralSecurityException) {
            null
        }

    @Synchronized
    fun readHiddenIds(key: String): Set<String> = readHiddenIdsOrNull(key).orEmpty()

    /** The hide lists for [keys] from one open, throwing [GeneralSecurityException] when the store stays shut. */
    @Synchronized
    fun openHiddenIds(keys: Set<String>): Map<String, Set<String>> {
        migrateLegacyLocked()
        val stored = secureStore.readAll()
        return keys.associateWith { decodeIds(stored[it]) }
    }

    /**
     * Discards a store that cannot be opened and returns whether it is usable afterwards. A store that opens after all
     * is kept, so one that recovered while the person was deciding loses nothing. Hides still waiting in the legacy
     * preferences go too, as the next read would import them and hide again what the person asked to see.
     */
    @Synchronized
    fun discardUnreadable(): Boolean =
        try {
            openHiddenIds(emptySet())
            true
        } catch (_: GeneralSecurityException) {
            discardLegacyLocked() && secureStore.clearDurably()
        }

    /** Drops every hide the encrypted store has not imported yet, returning whether the removal is durable. */
    private fun discardLegacyLocked(): Boolean {
        val edit = legacyPreferences.edit()
        legacyPreferences.all.keys
            .filter { it.startsWith(MessageHidePreferences.KEY_PREFIX) }
            .forEach(edit::remove)
        return edit.commit()
    }

    @Synchronized
    fun writeHiddenIds(
        key: String,
        ids: Set<String>,
    ): Boolean =
        try {
            migrateLegacyLocked()
            val current = secureStore.readAll()
            val encoded = encodeJsonStringSet(ids, sorted = true)
            val updated = if (encoded == null) current - key else current + (key to encoded)
            val committed =
                if (updated.isEmpty()) secureStore.clearDurably() else secureStore.replaceAllDurably(updated)
            if (committed && legacyPreferences.contains(key)) legacyPreferences.edit().remove(key).commit()
            committed
        } catch (_: GeneralSecurityException) {
            false
        }

    @Synchronized
    fun warm() {
        runCatching {
            migrateLegacyLocked()
            secureStore.readAll()
        }
    }

    /** Moves hidden message IDs from [oldKey] to [newKey] as a union, throwing if Keystore is unavailable. */
    @Synchronized
    fun moveGroup(
        oldKey: String,
        newKey: String,
        stillCurrent: () -> Boolean = { true },
    ): Set<String>? {
        if (oldKey == newKey || !stillCurrent()) return null
        migrateLegacyLocked()
        check(legacyMigrated) { "legacy hidden message migration incomplete" }
        val current = secureStore.readAll(fresh = true)
        val oldRaw = current[oldKey]
        return if (oldRaw == null) {
            null
        } else {
            val merged = decodeIds(current[newKey]) + decodeIds(oldRaw)
            val encoded = encodeJsonStringSet(merged, sorted = true)
            val updated =
                if (encoded == null) {
                    current - oldKey
                } else {
                    (current - oldKey) + (newKey to encoded)
                }
            if (!stillCurrent()) return null
            val committed =
                if (updated.isEmpty()) secureStore.clearDurably() else secureStore.replaceAllDurably(updated)
            check(committed) { "hidden message move not saved" }
            if (legacyPreferences.contains(oldKey)) legacyPreferences.edit().remove(oldKey).commit()
            merged
        }
    }

    /** Returns normalized group IDs with stored hidden messages for [accountPrefix], throwing if Keystore fails. */
    @Synchronized
    fun groupIdsForAccount(accountPrefix: String): Set<String> {
        migrateLegacyLocked()
        check(legacyMigrated) { "legacy hidden message migration incomplete" }
        return secureStore
            .readAll(fresh = true)
            .keys
            .filter { it.startsWith(accountPrefix) }
            .mapNotNullTo(mutableSetOf()) { key ->
                MessageHidePreferences.normalizedGroupId(key.removePrefix(accountPrefix))
            }
    }

    @Synchronized
    fun removeMatchingDurably(
        throwOnCommitFailure: Boolean,
        predicate: (String) -> Boolean,
    ): Boolean =
        removeMatchingSecureAndLegacy(
            secureStore = secureStore,
            policy =
                SecureStoreRemovalPolicy(
                    legacyPreferences = legacyPreferences,
                    legacyKeyFilter = { it.startsWith(MessageHidePreferences.KEY_PREFIX) },
                    clearWhenEmpty = true,
                    failureMessage = if (throwOnCommitFailure) "hidden message cleanup not saved" else null,
                    legacyFailureMessage =
                        if (throwOnCommitFailure) "legacy hidden message cleanup not saved" else null,
                ),
            migrateLegacy = ::migrateLegacyLocked,
            predicate = predicate,
        ).second

    @Suppress("ReturnCount")
    private fun migrateLegacyLocked() {
        if (legacyMigrated) return
        val legacyEntries =
            legacyPreferences.all.entries
                .filter { (key, _) -> key.startsWith(MessageHidePreferences.KEY_PREFIX) }
                .mapNotNull { (key, value) ->
                    val raw = (value as? Set<*>)?.filterIsInstance<String>() ?: return@mapNotNull null
                    key to raw.mapNotNull(MessageHidePreferences::normalizedMessageId).toSet()
                }.toMap()
        if (legacyEntries.isEmpty()) {
            legacyMigrated = true
            return
        }
        val existing = secureStore.readAll()
        val merged = existing.toMutableMap()
        legacyEntries.forEach { (key, legacyIds) ->
            encodeJsonStringSet(decodeIds(merged[key]) + legacyIds, sorted = true)?.let { merged[key] = it }
        }
        if (merged != existing && !secureStore.replaceAllDurably(merged)) return
        val edit = legacyPreferences.edit()
        legacyEntries.keys.forEach(edit::remove)
        if (edit.commit()) legacyMigrated = true
    }

    companion object {
        private const val LEGACY_PREFERENCES_NAME = "whitenoise"
        const val SECURE_PREFERENCES_NAME = "whitenoise.hidden_messages.keystore"
        private const val KEY_ALIAS = "whitenoise.hidden_messages.aes_gcm.v1"
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)
        private val dynamicKeyProvider =
            object : SecureStoreKeyProvider {
                override fun secretKey() = keyProviders.current.secretKey()
            }

        fun create(
            context: Context,
            legacyPreferences: SharedPreferences,
        ): MessageHideSecureStore {
            val app = context.applicationContext
            val defaultLegacy = app.getSharedPreferences(LEGACY_PREFERENCES_NAME, Context.MODE_PRIVATE)
            val isDefault = legacyPreferences === defaultLegacy
            val secure =
                KeystoreSecureStore(
                    context = if (isDefault) app else null,
                    fileName = SECURE_PREFERENCES_NAME,
                    keyProvider = dynamicKeyProvider,
                    cacheReads = true,
                    backingPreferences = if (isDefault) null else legacyPreferences,
                    rollbackOnFailedCommit = true,
                )
            return MessageHideSecureStore(secure, legacyPreferences)
        }

        fun forPreferences(preferences: SharedPreferences): MessageHideSecureStore {
            val secure =
                KeystoreSecureStore(
                    context = null,
                    fileName = SECURE_PREFERENCES_NAME,
                    keyProvider = dynamicKeyProvider,
                    cacheReads = true,
                    backingPreferences = preferences,
                    rollbackOnFailedCommit = true,
                )
            return MessageHideSecureStore(secure, preferences)
        }

        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keyProviders.install(provider)

        private fun decodeIds(raw: String?): Set<String> {
            val normalize = MessageHidePreferences::normalizedMessageId
            return decodeJsonStringSet(raw, normalize)
        }
    }
}

/** Local UI preference for per-account, per-group message hides ("Delete for me"). */
internal object MessageHidePreferences {
    internal const val KEY_PREFIX = "hidden_messages:"

    fun normalizedAccountRef(accountRef: String?): String? = normalizedTrimmed(accountRef)

    fun normalizedGroupId(groupIdHex: String): String? = normalizedLowerHex(groupIdHex)

    fun normalizedMessageId(messageIdHex: String): String? = normalizedLowerHex(messageIdHex)

    fun preferenceKey(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val prefix = accountKeyPrefix(accountRef) ?: return null
        val group = normalizedGroupId(groupIdHex) ?: return null
        return prefix + group
    }

    fun accountKeyPrefix(accountRef: String?): String? {
        val account = normalizedAccountRef(accountRef) ?: return null
        return "$KEY_PREFIX${account.length}:$account:"
    }

    fun readHiddenMessageIds(
        store: MessageHideSecureStore,
        accountRef: String?,
        groupIdHex: String,
    ): Set<String> = preferenceKey(accountRef, groupIdHex)?.let(store::readHiddenIds).orEmpty()

    fun readHiddenMessageIds(
        preferences: SharedPreferences,
        accountRef: String?,
        groupIdHex: String,
    ): Set<String> = readHiddenMessageIds(MessageHideSecureStore.forPreferences(preferences), accountRef, groupIdHex)

    fun readHiddenMessageIdsByKey(
        store: MessageHideSecureStore,
        key: String,
    ): Set<String> = store.readHiddenIds(key)

    fun readHiddenMessageIdsByKey(
        preferences: SharedPreferences,
        key: String,
    ): Set<String> = MessageHideSecureStore.forPreferences(preferences).readHiddenIds(key)

    @Synchronized
    fun hideMessage(
        store: MessageHideSecureStore,
        accountRef: String?,
        groupIdHex: String,
        messageIdHex: String,
    ): Set<String>? {
        val key = preferenceKey(accountRef, groupIdHex)
        val messageId = normalizedMessageId(messageIdHex)
        val current = if (key == null || messageId == null) null else store.readHiddenIdsOrNull(key)
        return when {
            key == null || messageId == null || current == null -> null
            messageId in current -> current
            else -> (current + messageId).takeIf { store.writeHiddenIds(key, it) }
        }
    }

    @Synchronized
    fun hideMessage(
        preferences: SharedPreferences,
        accountRef: String?,
        groupIdHex: String,
        messageIdHex: String,
    ): Set<String>? {
        val store = MessageHideSecureStore.forPreferences(preferences)
        return hideMessage(store, accountRef, groupIdHex, messageIdHex)
    }

    fun writeHiddenMessageIdsByKey(
        preferences: SharedPreferences,
        key: String,
        ids: Set<String>,
    ): Boolean = MessageHideSecureStore.forPreferences(preferences).writeHiddenIds(key, ids)

    @Synchronized
    fun clearAccount(
        store: MessageHideSecureStore,
        accountRef: String?,
    ): Boolean =
        accountKeyPrefix(accountRef)?.let { prefix ->
            store.removeMatchingDurably(throwOnCommitFailure = false) { it.startsWith(prefix) }
        } == true

    @Synchronized
    fun clearAccount(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Boolean = clearAccount(MessageHideSecureStore.forPreferences(preferences), accountRef)
}

internal fun isTimelineMessageVisible(
    messageIdHex: String,
    hiddenIds: Set<String>,
): Boolean {
    if (hiddenIds.isEmpty()) return true
    val normalized = MessageHidePreferences.normalizedMessageId(messageIdHex)
    return normalized == null || normalized !in hiddenIds
}

internal fun filterHiddenTimelineMessageIds(
    messageIds: Collection<String>,
    hiddenIds: Set<String>,
): List<String> = messageIds.filter { id -> isTimelineMessageVisible(id, hiddenIds) }
