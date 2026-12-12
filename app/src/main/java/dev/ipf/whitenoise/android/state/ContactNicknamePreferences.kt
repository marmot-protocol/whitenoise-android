package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import dev.ipf.whitenoise.android.core.ProfileSanitizer

/** Account-private contact nicknames stored encrypted at rest via [ContactDetailsSecureStore]. */
internal object ContactNicknamePreferences {
    const val KeyPrefix = "contact_nickname:"
    private val delegate = AccountContactStringPreference(KeyPrefix, ProfileSanitizer::displayName)

    fun preferenceKey(
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = delegate.preferenceKey(accountRef, contactPubkeyHex)

    fun readNickname(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = delegate.read(store, accountRef, contactPubkeyHex)

    fun readNickname(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = readNickname(ContactDetailsSecureStore.forPreferences(preferences), accountRef, contactPubkeyHex)

    fun writeNickname(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
        nickname: String?,
    ): Boolean = delegate.write(store, accountRef, contactPubkeyHex, nickname)

    fun writeNickname(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
        nickname: String?,
    ): Boolean {
        val store = ContactDetailsSecureStore.forPreferences(preferences)
        return writeNickname(store, accountRef, contactPubkeyHex, nickname)
    }

    fun clearAllForAccount(
        store: ContactDetailsSecureStore,
        accountRef: String?,
    ): Boolean = delegate.clearAllForAccount(store, accountRef)

    fun clearAllForAccount(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Boolean = clearAllForAccount(ContactDetailsSecureStore.forPreferences(preferences), accountRef)

    internal fun accountKeyPrefix(accountRef: String): String = delegate.accountKeyPrefix(accountRef)
}
