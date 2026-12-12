package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import java.util.Locale

internal fun normalizedTrimmed(value: String?): String? = value?.trim()?.takeIf(String::isNotEmpty)

internal fun normalizedLowerHex(value: String?): String? {
    val trimmed = value?.trim() ?: return null
    return trimmed.lowercase(Locale.ROOT).takeIf(String::isNotEmpty)
}

internal inline fun <T> readPrefSafe(
    default: T,
    read: () -> T,
): T =
    try {
        read()
    } catch (_: ClassCastException) {
        default
    }

internal fun SharedPreferences.restoreStringValues(previous: Map<String, String?>) {
    val editor = edit()
    previous.forEach { (key, value) -> if (value == null) editor.remove(key) else editor.putString(key, value) }
    editor.commit()
}

/** Shared encrypted storage delegate for account- and contact-scoped private string fields (nicknames, notes). */
internal class AccountContactStringPreference(
    private val keyPrefix: String,
    private val normalizeValue: (String?) -> String?,
) {
    fun accountKeyPrefix(accountRef: String): String = "$keyPrefix${accountRef.length}:$accountRef:"

    fun preferenceKey(
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? {
        val account = normalizedTrimmed(accountRef)
        val contact = normalizedLowerHex(contactPubkeyHex)
        return if (account != null && contact != null) accountKeyPrefix(account) + contact else null
    }

    fun read(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? =
        synchronized(ContactPictureStore.lock) {
            val key = preferenceKey(accountRef, contactPubkeyHex) ?: return@synchronized null
            normalizeValue(store.readAllLocked()[key])
        }

    fun write(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
        value: String?,
    ): Boolean =
        synchronized(ContactPictureStore.lock) {
            val key = preferenceKey(accountRef, contactPubkeyHex) ?: return@synchronized false
            val normalized = normalizeValue(value)
            val all = store.readAllLocked()
            val current = normalizeValue(all[key])
            if (current == normalized && (normalized != null || key !in all)) return@synchronized false
            store.updateDurablyLocked(mapOf(key to normalized))
        }

    fun clearAllForAccount(
        store: ContactDetailsSecureStore,
        accountRef: String?,
    ): Boolean {
        val account = normalizedTrimmed(accountRef) ?: return false
        val prefix = accountKeyPrefix(account)
        return synchronized(ContactPictureStore.lock) {
            store.removeMatchingDurablyLocked { it.startsWith(prefix) }.first
        }
    }
}
