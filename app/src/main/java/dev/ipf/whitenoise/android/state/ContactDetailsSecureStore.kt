package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import java.security.GeneralSecurityException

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

    fun removeMatchingDurablyLocked(predicate: (String) -> Boolean): Pair<Boolean, Boolean> =
        removeMatchingSecureAndLegacy(
            secureStore = secureStore,
            policy = SecureStoreRemovalPolicy(legacyPreferences, ::isPrivateContactRecordKey),
            migrateLegacy = ::migrateLegacyLocked,
            predicate = predicate,
        )

    @Suppress("ReturnCount")
    private fun migrateLegacyLocked() {
        if (legacyMigrated) return
        val legacy = legacyPreferences ?: return
        val entries =
            legacy.all.entries
                .filter { (key, value) -> value is String && isPrivateContactRecordKey(key) }
                .associate { (key, value) -> key to value as String }
        if (entries.isEmpty()) {
            legacyMigrated = true
            return
        }
        val existing = secureStore.readAll()
        val missing = entries.filterKeys { it !in existing }
        if (missing.isNotEmpty() && !secureStore.putAllDurably(missing)) return
        val edit = legacy.edit()
        entries.keys.forEach(edit::remove)
        if (edit.commit()) legacyMigrated = true
    }

    companion object {
        const val SECURE_PREFERENCES_NAME = "whitenoise.contact_details.keystore"
        private const val KEY_ALIAS = "whitenoise.contact_details.aes_gcm.v1"
        private val PRIVATE_RECORD_PREFIXES =
            listOf(CONTACT_PICTURE_PREFIX, ContactNicknamePreferences.KeyPrefix, ContactNotesPreferences.KeyPrefix)
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)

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
