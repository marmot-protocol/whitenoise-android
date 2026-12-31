package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.RecipientSearch

/**
 * The fields a selection keeps of [person] when its screen is recreated: public references, a name to show until the
 * profile is read, its source, and whether the user looked them up to load their picture (#6279).
 * Nothing a search found is kept.
 */
internal fun savedRecipient(person: RecipientSearch.Candidate): List<String> {
    val identity =
        when {
            person.displayNameIsRealName -> LOOKED_UP.takeIf { person.isLookedUp }.orEmpty()
            person.isLookedUp -> LOOKED_UP_FALLBACK
            else -> FALLBACK
        }
    val flags = if (person.hasNickname) NICKNAME_PREFIX + identity else identity
    return listOf(person.accountIdHex, person.displayName, person.npub, flags)
}

/** The people [savedRecipient] kept in [saved]. An incomplete last person is dropped. */
internal fun restoredRecipients(saved: List<String>): List<RecipientSearch.Candidate> =
    saved.chunked(SAVED_RECIPIENT_FIELDS).filter { it.size == SAVED_RECIPIENT_FIELDS }.map { fields ->
        val (hex, name, npub) = fields
        val flags = fields.last()
        val identity = flags.removePrefix(NICKNAME_PREFIX)
        RecipientSearch.Candidate(
            hex,
            name,
            npub,
            isLookedUp = identity == LOOKED_UP || identity == LOOKED_UP_FALLBACK,
            displayNameIsRealName = identity != FALLBACK && identity != LOOKED_UP_FALLBACK,
            hasNickname = flags.startsWith(NICKNAME_PREFIX),
        )
    }

private const val SAVED_RECIPIENT_FIELDS = 4

/** Flags in the last field of a saved recipient. */
private const val LOOKED_UP = "looked-up"
private const val LOOKED_UP_FALLBACK = "looked-up-fallback"
private const val FALLBACK = "fallback"
private const val NICKNAME_PREFIX = "nickname:"
