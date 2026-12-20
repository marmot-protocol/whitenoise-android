package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ProfileSanitizer
import java.util.Collections

/**
 * The picture, nickname and notes records last committed to [store], read without [ContactPictureStore.lock],
 * which writers hold across durable commits. Every store over the same backing store shares them.
 */
internal class CommittedContactDetails(
    private val store: ContactDetailsSecureStore,
) {
    /** The committed value of one picture, nickname or notes record. */
    operator fun get(key: String): String? = readSnapshot()[key]

    /** Whether a committed record exists for [key], including a cleared picture choice. */
    operator fun contains(key: String): Boolean = key in readSnapshot()

    /** The committed private nickname [account] gave [contact]. */
    fun nickname(
        account: String?,
        contact: String,
    ): String? {
        val key = ContactNicknamePreferences.preferenceKey(account, contact)
        return key?.let(::get)?.let(ProfileSanitizer::displayName)
    }

    /** Returns the private nickname only when the snapshot is already warm in memory (never locks or reads disk). */
    fun nicknameIfWarm(
        account: String?,
        contact: String,
    ): String? {
        val snapshot = slot?.takeIf { it.first == store.snapshotKey }?.second
        val key = if (snapshot != null) ContactNicknamePreferences.preferenceKey(account, contact) else null
        return key?.let { snapshot?.get(it) }?.let(ProfileSanitizer::displayName)
    }

    /** All committed private nicknames [account] has saved, keyed by lowercase contact hex. */
    fun allNicknames(account: String?): Map<String, String> {
        val normalizedAccount = account?.trim()?.takeIf(String::isNotEmpty) ?: return emptyMap()
        val prefix = ContactNicknamePreferences.accountKeyPrefix(normalizedAccount)
        val result = LinkedHashMap<String, String>()
        readSnapshot().forEach { (key, value) ->
            if (key.startsWith(prefix)) {
                val contactHex = key.substring(prefix.length)
                val sanitized = ProfileSanitizer.displayName(value)
                if (contactHex.isNotEmpty() && sanitized != null) {
                    result[contactHex] = sanitized
                }
            }
        }
        return result
    }

    /** The committed private notes [account] keeps for [contact]. */
    fun notes(
        account: String?,
        contact: String,
    ): String? {
        val key = ContactNotesPreferences.preferenceKey(account, contact)
        return key?.let(::get)?.let(ContactNotesPreferences::normalizedNotes)
    }

    /** Writers call this under [ContactPictureStore.lock] before they commit so readers never block on I/O. */
    fun loadLocked(): Map<String, String> {
        val current = slot?.takeIf { it.first == store.snapshotKey }
        return current?.second ?: publishLocked()
    }

    /** Publishes what the encrypted store now holds; callers hold [ContactPictureStore.lock]. */
    fun publishLocked(): Map<String, String> {
        val filtered =
            Collections.unmodifiableMap(
                store.readAllLocked().filterKeys(ContactDetailsSecureStore::isPrivateContactRecordKey),
            )
        slot = store.snapshotKey to filtered
        return filtered
    }

    private fun readSnapshot(): Map<String, String> =
        slot?.takeIf { it.first == store.snapshotKey }?.second
            ?: synchronized(ContactPictureStore.lock) { loadLocked() }

    private companion object {
        @Volatile
        private var slot: Pair<Any, Map<String, String>>? = null
    }
}
