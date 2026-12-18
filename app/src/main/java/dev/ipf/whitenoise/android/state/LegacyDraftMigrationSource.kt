package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting

/**
 * One-way legacy draft migration source backed by `whitenoise.drafts.keystore`.
 * Keys have the format `"<accountIdHex> <groupIdHex>"`.
 */
internal class LegacyDraftMigrationSource(
    context: Context,
) {
    private val app = context.applicationContext
    private val lock = Any()
    private var pendingRemovalPersistence = false
    private val store =
        KeystoreSecureStore(
            context = app,
            fileName = SECURE_FILE,
            keyProvider = keyProviderOverride ?: AndroidKeystoreSecretKeyProvider(KEY_ALIAS),
        )

    fun read(): Map<String, String> =
        synchronized(lock) {
            runCatching { store.readAll() }.getOrElse {
                Log.w(LOG_TAG, "legacy_draft_store_unreadable")
                emptyMap()
            }
        }

    fun confirmMigrated(key: String): Boolean =
        synchronized(lock) {
            runCatching {
                val remaining = store.readAll() - key
                val saved = if (remaining.isEmpty()) store.clearDurably() else store.replaceAllDurably(remaining)
                if (saved) pendingRemovalPersistence = false
                saved
            }.getOrDefault(false)
        }

    /** Durably removes every legacy draft owned by an account [match] selects, clearing the file when empty. */
    fun removeAccounts(match: AccountResidueMatch) {
        synchronized(lock) {
            val existing =
                runCatching { store.readAll() }.getOrElse {
                    Log.w(LOG_TAG, "legacy_draft_store_unreadable")
                    if (match.emptyInventory) store.clearDurably()
                    return
                }
            if (existing.isEmpty() && !pendingRemovalPersistence) return
            val remaining =
                if (match.emptyInventory) {
                    emptyMap()
                } else {
                    existing.filterKeys { key -> !matchesAccount(key, match) }
                }
            if (remaining.size != existing.size || pendingRemovalPersistence) {
                val saved = if (remaining.isEmpty()) store.clearDurably() else store.replaceAllDurably(remaining)
                pendingRemovalPersistence = !saved
                check(saved) { "legacy draft cleanup not saved" }
            }
        }
    }

    private fun matchesAccount(
        key: String,
        match: AccountResidueMatch,
    ): Boolean {
        val separator = key.indexOf(' ')
        if (separator <= 0 || separator >= key.lastIndex) return false
        return match.accountId(key.substring(0, separator))
    }

    internal companion object {
        private const val LOG_TAG = "DMDrafts"
        const val SECURE_FILE = "whitenoise.drafts.keystore"
        private const val KEY_ALIAS = "whitenoise.drafts.aes_gcm.v1"

        @Volatile
        private var keyProviderOverride: SecureStoreKeyProvider? = null

        /** Robolectric has no AndroidKeyStore; production always uses its Keystore-backed key. */
        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) {
            keyProviderOverride = provider
        }
    }
}
