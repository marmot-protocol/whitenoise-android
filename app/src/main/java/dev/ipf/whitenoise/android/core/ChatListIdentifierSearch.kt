package dev.ipf.whitenoise.android.core

import java.util.Locale

/**
 * Classifies a chat-list search query as a Nostr identifier the user pasted
 * (an `npub` / `nostr:` / `whitenoise://profile/...` link, or a NIP-05
 * address in full or bare-domain form) versus a plain-text filter string.
 *
 * Plain-text queries keep behaving as before (filter the chat list by title /
 * preview); identifier queries drive the resolve-to-profile affordance in the
 * chat-list search results (#344). Keeping the classification here makes it
 * unit-testable without standing up the Compose UI.
 */
object ChatListIdentifierSearch {
    /** A recognised identifier in a chat-list search query. */
    sealed interface Identifier {
        /**
         * An npub / nostr: / White Noise profile link that already carries the
         * key — no network needed, the [npub] is ready to hand to the profile
         * sheet.
         */
        data class Npub(
            val npub: String,
        ) : Identifier

        /**
         * A NIP-05 internet identifier (`<local>@<domain>`) that must be
         * resolved to a pubkey over the network before the profile sheet can
         * open. [identifier] is the full address for the resolver.
         */
        data class Nip05(
            val identifier: String,
        ) : Identifier {
            /** The host a lookup contacts, for naming it before anything is sent. */
            val domain: String get() = identifier.substringAfterLast('@').lowercase(Locale.ROOT)
        }
    }

    /** Attachment searches keep explicit identities but never treat a filename as a host to contact. */
    fun classify(
        rawQuery: String,
        allowBareDomain: Boolean = true,
    ): Identifier? {
        val trimmed = rawQuery.trim()
        ProfileLink.parse(trimmed)?.let { return Identifier.Npub(it.npub) }
        if (!allowBareDomain && '@' !in trimmed) return null
        return Nip05Address.parse(trimmed)?.let { Identifier.Nip05(it) }
    }
}
