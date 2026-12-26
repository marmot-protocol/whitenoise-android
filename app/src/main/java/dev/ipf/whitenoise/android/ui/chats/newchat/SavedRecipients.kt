package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.RecipientSearch

/**
 * The fields a selection keeps of [person] when its screen is recreated: public references, a name to show until the
 * profile is read, and whether the user looked them up, which is a reason to load their picture (#6279). Nothing a
 * search found is kept.
 */
internal fun savedRecipient(person: RecipientSearch.Candidate): List<String> =
    listOf(person.accountIdHex, person.displayName, person.npub, LOOKED_UP.takeIf { person.isLookedUp }.orEmpty())

/** The people [savedRecipient] kept in [saved]. An incomplete last person is dropped. */
internal fun restoredRecipients(saved: List<String>): List<RecipientSearch.Candidate> =
    saved.chunked(SAVED_RECIPIENT_FIELDS).filter { it.size == SAVED_RECIPIENT_FIELDS }.map { fields ->
        val (hex, name, npub, reason) = fields
        RecipientSearch.Candidate(hex, name, npub, isLookedUp = reason == LOOKED_UP)
    }

private const val SAVED_RECIPIENT_FIELDS = 4

/** Says that a saved person was looked up. */
private const val LOOKED_UP = "looked-up"
