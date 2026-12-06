package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import dev.ipf.whitenoise.android.core.ProfileSanitizer

/**
 * The picture, nickname and notes records last committed to [preferences], read without [ContactPictureStore.lock],
 * which writers hold across `SharedPreferences.commit()`. Every store over the same preferences shares them.
 */
internal class CommittedContactDetails(
    private val preferences: SharedPreferences,
) {
    /** The committed value of one picture, nickname or notes record. */
    operator fun get(key: String): String? = snapshot.read(preferences)[key]

    /** Whether a committed record exists for [key], including a cleared picture choice. */
    operator fun contains(key: String): Boolean = key in snapshot.read(preferences)

    /** The committed private nickname [account] gave [contact]. */
    fun nickname(
        account: String?,
        contact: String,
    ): String? {
        val key = ContactNicknamePreferences.preferenceKey(account, contact)
        return key?.let(::get)?.let(ProfileSanitizer::displayName)
    }

    /** The committed private notes [account] keeps for [contact]. */
    fun notes(
        account: String?,
        contact: String,
    ): String? {
        val key = ContactNotesPreferences.preferenceKey(account, contact)
        return key?.let(::get)?.let(ContactNotesPreferences::normalizedNotes)
    }

    /** Writers call this under [ContactPictureStore.lock] before they commit; see [CommittedPreferenceSnapshot]. */
    fun loadLocked() {
        snapshot.loadLocked(preferences)
    }

    /** Publishes what the preferences' memory now holds; callers hold [ContactPictureStore.lock]. */
    fun publishLocked() {
        snapshot.publishLocked(preferences)
    }

    private companion object {
        /** The records one editor Save commits together, and the only ones readers copy out of the preferences. */
        val PRIVATE_RECORD_PREFIXES =
            listOf(CONTACT_PICTURE_PREFIX, ContactNicknamePreferences.KeyPrefix, ContactNotesPreferences.KeyPrefix)

        val snapshot =
            CommittedPreferenceSnapshot(ContactPictureStore.lock) { PRIVATE_RECORD_PREFIXES.any(it::startsWith) }
    }
}
