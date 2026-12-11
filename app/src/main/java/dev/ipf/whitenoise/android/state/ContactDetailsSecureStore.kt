package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import java.security.GeneralSecurityException

/**
 * Keystore-backed AES-256-GCM store for account-private contact nicknames, notes, and picture records.
 *
 * Production persists all three private fields in one sealed payload inside [SECURE_PREFERENCES_NAME] and
 * performs a crash-safe one-way migration from legacy plaintext keys in `"whitenoise"`, removing legacy keys
 * with synchronous `commit()` only after the encrypted payload has durably landed.
 */
internal class ContactDetailsSecureStore private constructor(
    private val secureStore: KeystoreSecureStore,
    private val legacyPreferences: SharedPreferences?,
    internal val snapshotKey: Any,
) {
    @Volatile
    private var legacyMigrated = legacyPreferences == null

    /**
     * Reads committed contact records, migrating legacy plaintext keys first under [ContactPictureStore.lock].
     * Returns null when the Keystore cannot be opened so maintenance callers fail closed rather than treating the
     * store as empty.
     */
    fun readAllOrNullLocked(): Map<String, String>? =
        try {
            migrateLegacyLocked()
            secureStore.readAll()
        } catch (_: GeneralSecurityException) {
            null
        }

    /** Reads committed contact records for display snapshots, falling back to empty when unavailable. */
    fun readAllLocked(): Map<String, String> = readAllOrNullLocked().orEmpty()

    /** Applies [changes] (null removes a key) and commits synchronously under [ContactPictureStore.lock]. */
    fun updateDurablyLocked(changes: Map<String, String?>): Boolean =
        try {
            migrateLegacyLocked()
            val current = secureStore.readAll()
            val updated =
                changes.entries.fold(current) { merged, (key, value) ->
                    if (value == null) merged - key else merged + (key to value)
                }
            if (updated == current) true else secureStore.replaceAllDurably(updated)
        } catch (_: GeneralSecurityException) {
            false
        }

    /**
     * Removes every record matching [predicate] in one synchronous commit. Deletes matching legacy plaintext keys
     * first so a Keystore fault during Sign Out & Wipe never leaves plaintext keys behind. Returns `(changed,
     * committed)`. Hold [ContactPictureStore.lock].
     */
    @Suppress("ReturnCount")
    fun removeMatchingDurablyLocked(predicate: (String) -> Boolean): Pair<Boolean, Boolean> {
        val legacy = legacyPreferences
        val legacyKeys =
            legacy
                ?.all
                ?.keys
                ?.filter { isPrivateContactRecordKey(it) && predicate(it) }
                .orEmpty()
        var legacyRemoved = false
        if (legacy != null && legacyKeys.isNotEmpty()) {
            val edit = legacy.edit()
            legacyKeys.forEach(edit::remove)
            if (!edit.commit()) return false to false
            legacyRemoved = true
        }
        return try {
            migrateLegacyLocked()
            val current = secureStore.readAll()
            val kept = current.filterKeys { !predicate(it) }
            if (kept.size == current.size) {
                legacyRemoved to true
            } else {
                val committed = secureStore.replaceAllDurably(kept)
                (committed || legacyRemoved) to committed
            }
        } catch (_: GeneralSecurityException) {
            legacyRemoved to false
        }
    }

    /** Moves legacy plaintext contact nickname, notes, and picture keys into the sealed store. */
    @Suppress("ReturnCount")
    private fun migrateLegacyLocked() {
        if (legacyMigrated) return
        val legacy = legacyPreferences ?: return
        val legacyEntries =
            legacy.all.entries
                .filter { (key, value) -> value is String && isPrivateContactRecordKey(key) }
                .associate { (key, value) -> key to value as String }
        if (legacyEntries.isEmpty()) {
            legacyMigrated = true
            return
        }
        val existing = secureStore.readAll()
        val missing = legacyEntries.filterKeys { it !in existing }
        val stored = missing.isEmpty() || secureStore.putAllDurably(missing)
        if (!stored) return
        val edit = legacy.edit()
        legacyEntries.keys.forEach(edit::remove)
        if (edit.commit()) {
            legacyMigrated = true
        }
    }

    companion object {
        const val SECURE_PREFERENCES_NAME = "whitenoise.contact_details.keystore"
        private const val KEY_ALIAS = "whitenoise.contact_details.aes_gcm.v1"

        private val PRIVATE_RECORD_PREFIXES =
            listOf(CONTACT_PICTURE_PREFIX, ContactNicknamePreferences.KeyPrefix, ContactNotesPreferences.KeyPrefix)

        @Volatile
        private var keyProvider: SecureStoreKeyProvider = AndroidKeystoreSecretKeyProvider(KEY_ALIAS)

        fun isPrivateContactRecordKey(key: String): Boolean = PRIVATE_RECORD_PREFIXES.any(key::startsWith)

        /** Production store backed by [SECURE_PREFERENCES_NAME], migrating legacy keys from [legacyPreferences]. */
        fun create(
            context: Context,
            legacyPreferences: SharedPreferences,
        ): ContactDetailsSecureStore {
            val appContext = context.applicationContext
            return ContactDetailsSecureStore(
                secureStore =
                    KeystoreSecureStore(
                        context = appContext,
                        fileName = SECURE_PREFERENCES_NAME,
                        keyProvider = keyProvider,
                        cacheReads = true,
                        rollbackOnFailedCommit = true,
                    ),
                legacyPreferences = legacyPreferences,
                snapshotKey = appContext to SECURE_PREFERENCES_NAME,
            )
        }

        /** Test/caller adapter wrapping an injected [SharedPreferences] with real AES-256-GCM encryption. */
        fun forPreferences(preferences: SharedPreferences): ContactDetailsSecureStore =
            ContactDetailsSecureStore(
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
                snapshotKey = preferences,
            )

        /** Robolectric cannot load Android Keystore; production always uses its Keystore-backed key. */
        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) {
            keyProvider = provider ?: AndroidKeystoreSecretKeyProvider(KEY_ALIAS)
        }
    }
}
