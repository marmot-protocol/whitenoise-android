package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import java.util.Locale

/**
 * Private, local-only contact notes keyed by the viewing account and contact
 * pubkey. These are user-authored UI preferences, not cached protocol data.
 * Stored encrypted at rest via [ContactDetailsSecureStore].
 */
internal object ContactNotesPreferences {
    const val KeyPrefix = "contact_notes:"

    /** Rejects incomplete ownership and combines a length-prefixed account scope with a normalized contact key. */
    fun preferenceKey(
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? {
        val account = normalizedAccountRef(accountRef) ?: return null
        val contact = normalizedContactPubkey(contactPubkeyHex) ?: return null
        return accountKeyPrefix(account) + contact
    }

    /** Reads the account-private notes under the shared picture/details transaction lock. */
    fun readNotes(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? =
        synchronized(ContactPictureStore.lock) {
            val key = preferenceKey(accountRef, contactPubkeyHex) ?: return@synchronized null
            normalizedNotes(store.readAllLocked()[key])
        }

    /** Convenience overload backed by an encrypted [ContactDetailsSecureStore] over [preferences]. */
    fun readNotes(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = readNotes(ContactDetailsSecureStore.forPreferences(preferences), accountRef, contactPubkeyHex)

    /** Stores only normalized changes and removes blank overrides so public defaults remain authoritative. */
    fun writeNotes(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
        notes: String?,
    ): Boolean =
        synchronized(ContactPictureStore.lock) {
            val key = preferenceKey(accountRef, contactPubkeyHex) ?: return@synchronized false
            val normalized = normalizedNotes(notes)
            val all = store.readAllLocked()
            val current = normalizedNotes(all[key])
            if (current == normalized && (normalized != null || key !in all)) return@synchronized false
            store.updateDurablyLocked(mapOf(key to normalized))
        }

    /** Convenience overload backed by an encrypted [ContactDetailsSecureStore] over [preferences]. */
    fun writeNotes(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
        notes: String?,
    ): Boolean = writeNotes(ContactDetailsSecureStore.forPreferences(preferences), accountRef, contactPubkeyHex, notes)

    /** Commits deletion of the exact account prefix on disk; similar account labels retain their private records. */
    fun clearAllForAccount(
        store: ContactDetailsSecureStore,
        accountRef: String?,
    ): Boolean {
        val account = normalizedAccountRef(accountRef) ?: return false
        val prefix = accountKeyPrefix(account)
        return synchronized(ContactPictureStore.lock) {
            store.removeMatchingDurablyLocked { it.startsWith(prefix) }.first
        }
    }

    /** Convenience overload backed by an encrypted [ContactDetailsSecureStore] over [preferences]. */
    fun clearAllForAccount(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Boolean = clearAllForAccount(ContactDetailsSecureStore.forPreferences(preferences), accountRef)

    /** Removes outer whitespace while preserving internal lines; empty notes remove the local override. */
    fun normalizedNotes(notes: String?): String? =
        notes
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** Trims local account labels without changing their case-sensitive storage identity. */
    private fun normalizedAccountRef(accountRef: String?): String? =
        accountRef
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** Canonicalizes hex contact identity independently of the viewing account label. */
    private fun normalizedContactPubkey(contactPubkeyHex: String): String? =
        contactPubkeyHex
            .trim()
            .lowercase(Locale.ROOT)
            .takeIf { it.isNotEmpty() }

    /** Length-prefixes the account label so prefix-based cleanup cannot match another account. */
    private fun accountKeyPrefix(accountRef: String): String = "$KeyPrefix${accountRef.length}:$accountRef:"
}
