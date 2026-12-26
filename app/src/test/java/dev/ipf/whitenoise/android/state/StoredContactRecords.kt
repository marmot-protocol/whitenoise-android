package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.media.sandbox.CONTACT_DETAILS_TEST_KEY_SEED
import dev.ipf.whitenoise.android.media.sandbox.localStoreTestKey
import java.io.File

/**
 * The contact nickname, notes and picture records that reached the app's encrypted store, decrypted again from
 * storage. It skips the process-wide committed snapshot and the Keystore read cache, which every
 * [ContactDetailsSecureStore] over the same file shares, so a delete that never republished cannot pass for kept data.
 */
internal class StoredContactRecords(
    context: Context,
) {
    private val stored =
        KeystoreSecureStore(
            context.applicationContext,
            ContactDetailsSecureStore.SECURE_PREFERENCES_NAME,
            // The test application's key for ContactDetailsSecureStore — any other key fails the read loudly.
            localStoreTestKey(CONTACT_DETAILS_TEST_KEY_SEED),
        ).readAll(fresh = true)

    /** The nickname [account] stored for [contact], as written. */
    fun nickname(
        account: String,
        contact: String,
    ): String? = ContactNicknamePreferences.preferenceKey(account, contact)?.let(stored::get)

    /** The notes [account] stored for [contact], as written. */
    fun notes(
        account: String,
        contact: String,
    ): String? = ContactNotesPreferences.preferenceKey(account, contact)?.let(stored::get)

    /** Whether storage still selects [picture]'s file and that file is still on disk under [root]. */
    fun keepsPicture(
        picture: ContactPictureReference,
        root: File,
    ): Boolean =
        stored[CONTACT_PICTURE_PREFIX + picture.owner + ":" + picture.contact] == picture.fileName &&
            File(File(root, picture.owner), picture.fileName).isFile
}
