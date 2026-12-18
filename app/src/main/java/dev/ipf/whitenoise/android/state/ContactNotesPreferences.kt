package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/** Account-private contact notes stored encrypted at rest via [ContactDetailsSecureStore]. */
internal object ContactNotesPreferences {
    const val KeyPrefix = "contact_notes:"
    private val delegate = AccountContactStringPreference(KeyPrefix, ::normalizedNotes)

    fun preferenceKey(
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = delegate.preferenceKey(accountRef, contactPubkeyHex)

    fun readNotes(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = delegate.read(store, accountRef, contactPubkeyHex)

    fun readNotes(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
    ): String? = readNotes(ContactDetailsSecureStore.forPreferences(preferences), accountRef, contactPubkeyHex)

    fun writeNotes(
        store: ContactDetailsSecureStore,
        accountRef: String?,
        contactPubkeyHex: String,
        notes: String?,
    ): Boolean = delegate.write(store, accountRef, contactPubkeyHex, notes)

    fun writeNotes(
        preferences: SharedPreferences,
        accountRef: String?,
        contactPubkeyHex: String,
        notes: String?,
    ): Boolean = writeNotes(ContactDetailsSecureStore.forPreferences(preferences), accountRef, contactPubkeyHex, notes)

    fun clearAllForAccount(
        store: ContactDetailsSecureStore,
        accountRef: String?,
    ): Boolean = delegate.clearAllForAccount(store, accountRef)

    fun clearAllForAccount(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Boolean = clearAllForAccount(ContactDetailsSecureStore.forPreferences(preferences), accountRef)

    /** Removes outer whitespace while preserving internal lines; empty notes remove the local override. */
    fun normalizedNotes(notes: String?): String? = normalizedTrimmed(notes)
}
