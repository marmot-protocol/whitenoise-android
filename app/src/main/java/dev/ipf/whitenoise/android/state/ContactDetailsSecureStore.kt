package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap

/**
 * Keystore-backed AES-256-GCM store for account-private contact nicknames, notes, and picture records,
 * migrating legacy plaintext keys out of `"whitenoise"` one-way with synchronous `commit()`.
 */
internal class ContactDetailsSecureStore private constructor(
    private val secureStore: KeystoreSecureStore,
    private val legacyPreferences: SharedPreferences?,
    internal val snapshotKey: Any,
) {
    @Volatile
    private var legacyMigrated = legacyPreferences == null

    fun readAllOrNullLocked(): Map<String, String>? =
        try {
            migrateLegacyLocked()
            secureStore.readAll()
        } catch (_: GeneralSecurityException) {
            null
        }

    fun readAllLocked(): Map<String, String> = readAllOrNullLocked().orEmpty()

    fun updateDurablyLocked(changes: Map<String, String?>): Boolean =
        try {
            migrateLegacyLocked()
            val current = secureStore.readAll()
            val updated = applySecureMapChanges(current, changes)
            if (updated == current) true else secureStore.replaceAllDurably(updated)
        } catch (_: GeneralSecurityException) {
            false
        }

    /**
     * Removes the matching records, reporting whether anything went and whether removal reached disk. Matching
     * plaintext records are retired even when the encrypted store cannot be opened. [allowUnreadable] only allows
     * the encrypted read to fail after these plaintext deletions have reached disk.
     */
    fun removeMatchingDurablyLocked(
        allowUnreadable: Boolean = false,
        predicate: (String) -> Boolean,
    ): Pair<Boolean, Boolean> {
        val retired = retireMatchingLegacyLocked(predicate) ?: return false to false
        val (removed, durable) =
            removeMatchingSecureAndLegacy(
                secureStore = secureStore,
                policy = SecureStoreRemovalPolicy(legacyPreferences = null, allowUnreadable = allowUnreadable),
                migrateLegacy = {},
                predicate = predicate,
            )
        return (retired || removed) to durable
    }

    /** Returns null on a failed commit so a later pass retries the same plaintext keys. */
    private fun retireMatchingLegacyLocked(predicate: (String) -> Boolean): Boolean? {
        val legacy = legacyPreferences ?: return false
        val keys =
            (legacy.all.keys + unretiredLegacyKeys[snapshotKey].orEmpty())
                .filter { isPrivateContactRecordKey(it) && predicate(it) }
                .toSet()
        if (keys.isEmpty()) return false
        return if (retireLegacyKeysLocked(legacy, keys)) true else null
    }

    /**
     * Copies legacy records into the encrypted store and deletes them, returning whether that deletion is on disk. A
     * failed commit still drops the keys from memory, so their names are kept here and committed again.
     */
    @Suppress("ReturnCount")
    private fun migrateLegacyLocked(): Boolean {
        if (legacyMigrated) return true
        val legacy = legacyPreferences ?: return true
        val entries =
            legacy.all.entries
                .filter { (key, value) -> value is String && isPrivateContactRecordKey(key) }
                .associate { (key, value) -> key to value as String }
        val unretired = unretiredLegacyKeys[snapshotKey].orEmpty()
        if (entries.isEmpty() && unretired.isEmpty()) {
            legacyMigrated = true
            return true
        }
        if (entries.isNotEmpty()) {
            val existing = secureStore.readAll()
            val missing = entries.filterKeys { it !in existing }
            if (missing.isNotEmpty() && !secureStore.putAllDurably(missing)) return false
        }
        legacyMigrated = retireLegacyKeysLocked(legacy, unretired + entries.keys)
        return legacyMigrated
    }

    private fun retireLegacyKeysLocked(
        legacy: SharedPreferences,
        keys: Set<String>,
    ): Boolean {
        val pending = unretiredLegacyKeys[snapshotKey].orEmpty()
        val edit = legacy.edit()
        keys.forEach(edit::remove)
        val durable = edit.commit()
        val remaining = if (durable) pending - keys else pending + keys
        if (remaining.isEmpty()) {
            unretiredLegacyKeys.remove(snapshotKey)
        } else {
            unretiredLegacyKeys[snapshotKey] = remaining
        }
        return durable
    }

    companion object {
        const val SECURE_PREFERENCES_NAME = "whitenoise.contact_details.keystore"
        private const val KEY_ALIAS = "whitenoise.contact_details.aes_gcm.v1"
        private val PRIVATE_RECORD_PREFIXES =
            listOf(CONTACT_PICTURE_PREFIX, ContactNicknamePreferences.KeyPrefix, ContactNotesPreferences.KeyPrefix)
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)

        /** Legacy keys whose deletion has not reached disk, shared by every instance over the same preferences. */
        private val unretiredLegacyKeys = ConcurrentHashMap<Any, Set<String>>()

        fun isPrivateContactRecordKey(key: String): Boolean = PRIVATE_RECORD_PREFIXES.any(key::startsWith)

        fun create(
            context: Context,
            legacyPreferences: SharedPreferences,
        ): ContactDetailsSecureStore {
            val app = context.applicationContext
            val store =
                KeystoreSecureStore(
                    context = app,
                    fileName = SECURE_PREFERENCES_NAME,
                    keyProvider = keyProviders.current,
                    cacheReads = true,
                    backingPreferences = null,
                    rollbackOnFailedCommit = true,
                )
            return ContactDetailsSecureStore(store, legacyPreferences, app to SECURE_PREFERENCES_NAME)
        }

        fun forPreferences(preferences: SharedPreferences): ContactDetailsSecureStore {
            val store =
                KeystoreSecureStore(
                    context = null,
                    fileName = SECURE_PREFERENCES_NAME,
                    keyProvider = keyProviders.current,
                    cacheReads = true,
                    backingPreferences = preferences,
                    rollbackOnFailedCommit = true,
                )
            return ContactDetailsSecureStore(store, preferences, preferences)
        }

        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keyProviders.install(provider)
    }
}
