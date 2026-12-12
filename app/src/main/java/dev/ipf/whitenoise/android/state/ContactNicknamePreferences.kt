package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import java.util.Locale

/**
 * Private, local-only contact labels keyed by the viewing account and contact
 * pubkey. These are user-authored UI preferences, not cached protocol data: the
 * profile directory remains the source of truth when no nickname is set.
 * Stored encrypted at rest via [ContactDetailsSecureStore].
 */
internal object ContactNicknamePreferences {
    const val KeyPrefix = "contact_nickname:"

    /** Rejects incomplete ownership and combines a length-prefixed account scope with a normalized contact key. */
    fun preferenceKey(
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? {
        val account = normalizedAccountRef(accountRef) ?: return null
        val contact = normalizedContactPubkey(contactPubkeyHex) ?: return null
        return accountKeyPrefix(account) + contact
    }

    /** Reads the account-private nickname under the shared picture/details transaction lock. */
    fun readNickname(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? =
        synchronized(ContactPictureStore.lock) {
            val key = preferenceKey(accountRef, contactPubkeyHex) ?: return@synchronized null
            ProfileSanitizer.displayName(store.readAllLocked()[key])
        }

    /** Convenience overload backed by an encrypted [ContactDetailsSecureStore] over [preferences]. */
    fun readNickname(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = readNickname(ContactDetailsSecureStore.forPreferences(preferences), accountRef, contactPubkeyHex)

    /** Stores only normalized changes and removes blank overrides so public defaults remain authoritative. */
    fun writeNickname(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
        nickname: String?,
    ): Boolean =
        synchronized(ContactPictureStore.lock) {
            val key = preferenceKey(accountRef, contactPubkeyHex) ?: return@synchronized false
            val normalized = ProfileSanitizer.displayName(nickname)
            val all = store.readAllLocked()
            val current = ProfileSanitizer.displayName(all[key])
            if (current == normalized && (normalized != null || key !in all)) return@synchronized false
            store.updateDurablyLocked(mapOf(key to normalized))
        }

    /** Convenience overload backed by an encrypted [ContactDetailsSecureStore] over [preferences]. */
    fun writeNickname(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
        nickname: String?,
    ): Boolean {
        val store = ContactDetailsSecureStore.forPreferences(preferences)
        return writeNickname(store, accountRef, contactPubkeyHex, nickname)
    }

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

    // Key by the Marmot account ref/label rather than account hex: writes use
    // WhiteNoiseAppState.activeAccountRef, notification updates carry
    // update.accountRef, and sign-out/wipe cleanup receives the same ref.

    /** Length-prefixes the account label so prefix-based cleanup cannot match another account. */
    internal fun accountKeyPrefix(accountRef: String): String = "$KeyPrefix${accountRef.length}:$accountRef:"
}
