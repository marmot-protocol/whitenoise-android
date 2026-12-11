@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import org.json.JSONArray
import java.security.GeneralSecurityException
import java.util.Locale

/**
 * Keystore-backed AES-256-GCM storage for per-account, per-group hidden message ids ("Delete for me").
 * Migrates legacy plaintext `hidden_messages:*` keys out of `"whitenoise"` one-way and deletes them with `commit()`.
 */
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

    @Synchronized
    fun writeHiddenIds(
        key: String,
        ids: Set<String>,
    ): Boolean =
        try {
            migrateLegacyLocked()
            val current = secureStore.readAll()
            val updated = if (ids.isEmpty()) current - key else current + (key to encodeIds(ids))
            val committed =
                if (updated.isEmpty()) {
                    secureStore.clearDurably()
                } else {
                    secureStore.replaceAllDurably(updated)
                }
            if (committed && legacyPreferences.contains(key)) {
                legacyPreferences.edit().remove(key).commit()
            }
            committed
        } catch (_: GeneralSecurityException) {
            false
        }

    /** Pre-opens the encrypted store and migrates any legacy plaintext hidden-message keys off Main. */
    @Synchronized
    fun warm() {
        runCatching {
            migrateLegacyLocked()
            secureStore.readAll()
        }
    }

    @Synchronized
    @Suppress("ReturnCount")
    fun removeMatchingDurably(
        throwOnCommitFailure: Boolean,
        predicate: (String) -> Boolean,
    ): Boolean {
        val legacyKeys =
            legacyPreferences.all.keys.filter { it.startsWith(MessageHidePreferences.KEY_PREFIX) && predicate(it) }
        if (legacyKeys.isNotEmpty()) {
            val edit = legacyPreferences.edit()
            legacyKeys.forEach(edit::remove)
            val committed = edit.commit()
            if (!committed) {
                check(!throwOnCommitFailure) { "legacy hidden message cleanup not saved" }
                return false
            }
        }
        val current =
            try {
                migrateLegacyLocked()
                secureStore.readAll()
            } catch (_: GeneralSecurityException) {
                check(!throwOnCommitFailure) { "hidden message cleanup not saved" }
                return false
            }
        val kept = current.filterKeys { !predicate(it) }
        val removedEncrypted = kept.size != current.size
        if (removedEncrypted) {
            val committed =
                try {
                    if (kept.isEmpty()) secureStore.clearDurably() else secureStore.replaceAllDurably(kept)
                } catch (_: GeneralSecurityException) {
                    false
                }
            if (!committed) {
                check(!throwOnCommitFailure) { "hidden message cleanup not saved" }
                return false
            }
        }
        return true
    }

    @Suppress("ReturnCount")
    private fun migrateLegacyLocked() {
        if (legacyMigrated) return
        val legacyEntries =
            legacyPreferences.all.entries
                .filter { (key, _) -> key.startsWith(MessageHidePreferences.KEY_PREFIX) }
                .mapNotNull { (key, value) ->
                    val rawSet = (value as? Set<*>)?.filterIsInstance<String>() ?: return@mapNotNull null
                    val ids = rawSet.mapNotNull(MessageHidePreferences::normalizedMessageId).toSet()
                    key to ids
                }.toMap()
        if (legacyEntries.isEmpty()) {
            legacyMigrated = true
            return
        }
        val existing = secureStore.readAll()
        val merged = existing.toMutableMap()
        legacyEntries.forEach { (key, legacyIds) ->
            val combined = decodeIds(merged[key]) + legacyIds
            if (combined.isNotEmpty()) merged[key] = encodeIds(combined)
        }
        val saved = merged == existing || secureStore.replaceAllDurably(merged)
        if (!saved) return
        val edit = legacyPreferences.edit()
        legacyEntries.keys.forEach(edit::remove)
        if (edit.commit()) {
            legacyMigrated = true
        }
    }

    companion object {
        private const val LEGACY_PREFERENCES_NAME = "whitenoise"
        const val SECURE_PREFERENCES_NAME = "whitenoise.hidden_messages.keystore"
        private const val KEY_ALIAS = "whitenoise.hidden_messages.aes_gcm.v1"

        @Volatile
        private var keyProvider: SecureStoreKeyProvider = AndroidKeystoreSecretKeyProvider(KEY_ALIAS)

        fun create(
            context: Context,
            legacyPreferences: SharedPreferences,
        ): MessageHideSecureStore {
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
            return MessageHideSecureStore(secure, legacyPreferences)
        }

        fun forPreferences(preferences: SharedPreferences): MessageHideSecureStore =
            MessageHideSecureStore(
                secureStore =
                    KeystoreSecureStore(
                        context = null,
                        fileName = SECURE_PREFERENCES_NAME,
                        keyProvider = keyProvider,
                        cacheReads = true,
                        backingPreferences = preferences,
                        rollbackOnFailedCommit = true,
                    ),
                legacyPreferences = preferences,
            )

        /** Robolectric cannot load Android Keystore; production always uses its Keystore-backed key. */
        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) {
            keyProvider = provider ?: AndroidKeystoreSecretKeyProvider(KEY_ALIAS)
        }

        private fun encodeIds(ids: Set<String>): String = JSONArray(ids.sorted()).toString()

        private fun decodeIds(raw: String?): Set<String> {
            if (raw.isNullOrEmpty()) return emptySet()
            return runCatching {
                val array = JSONArray(raw)
                (0 until array.length())
                    .mapNotNull { MessageHidePreferences.normalizedMessageId(array.optString(it)) }
                    .toSet()
            }.getOrDefault(emptySet())
        }
    }
}

/**
 * Local UI preference for per-account, per-group message hides ("Delete for me").
 * Stores only user-hidden message ids — not protocol data (AGENTS.md), encrypted at rest via [MessageHideSecureStore].
 */
internal object MessageHidePreferences {
    internal const val KEY_PREFIX = "hidden_messages:"
    private const val KEY_SEPARATOR = ":"

    fun normalizedAccountRef(accountRef: String?): String? =
        accountRef
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun normalizedGroupId(groupIdHex: String): String? =
        groupIdHex
            .trim()
            .lowercase(Locale.ROOT)
            .takeIf { it.isNotEmpty() }

    fun normalizedMessageId(messageIdHex: String): String? =
        messageIdHex
            .trim()
            .lowercase(Locale.ROOT)
            .takeIf { it.isNotEmpty() }

    private fun accountKeySegment(account: String): String = "${account.length}$KEY_SEPARATOR$account"

    fun preferenceKey(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val account = normalizedAccountRef(accountRef) ?: return null
        val group = normalizedGroupId(groupIdHex) ?: return null
        return "$KEY_PREFIX${accountKeySegment(account)}$KEY_SEPARATOR$group"
    }

    fun accountKeyPrefix(accountRef: String?): String? {
        val account = normalizedAccountRef(accountRef) ?: return null
        return "$KEY_PREFIX${accountKeySegment(account)}$KEY_SEPARATOR"
    }

    fun readHiddenMessageIds(
        store: MessageHideSecureStore,
        accountRef: String?,
        groupIdHex: String,
    ): Set<String> {
        val key = preferenceKey(accountRef, groupIdHex) ?: return emptySet()
        return store.readHiddenIds(key)
    }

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
            else -> {
                val updated = current + messageId
                if (store.writeHiddenIds(key, updated)) updated else null
            }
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
    ): Boolean {
        val prefix = accountKeyPrefix(accountRef) ?: return false
        return store.removeMatchingDurably(throwOnCommitFailure = false) { it.startsWith(prefix) }
    }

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
