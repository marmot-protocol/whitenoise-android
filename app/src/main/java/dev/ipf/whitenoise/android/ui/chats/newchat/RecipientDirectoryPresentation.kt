package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.core.RecipientSearch
import java.util.Locale

private const val MIN_BECH32_PROFILE_PAYLOAD_LENGTH = 58
private const val BECH32_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"

/**
 * True when [trimmed] has the structural shape of a Nostr profile bech32 entity (`npub1...` or
 * `nprofile1...`, optionally prefixed with `nostr:` or a profile link scheme) so cold-cache inputs
 * route to off-main identifier resolution instead of falling back to plain-name directory search.
 */
internal fun looksLikeNostrProfileEntity(trimmed: String): Boolean {
    val lower = trimmed.lowercase(Locale.ROOT)
    val body =
        lower
            .removePrefix("nostr:")
            .removePrefix("marmot://profile/")
            .removePrefix("whitenoise://profile/")
            .removePrefix("whitenoise-dev://profile/")
    val payload =
        when {
            body.startsWith("npub1") -> body.removePrefix("npub1")
            body.startsWith("nprofile1") -> body.removePrefix("nprofile1")
            else -> return false
        }
    return payload.length >= MIN_BECH32_PROFILE_PAYLOAD_LENGTH && payload.all { it in BECH32_CHARSET }
}

/** A complete NIP-05 address remains a directory query while its separate HTTPS lookup runs. */
internal fun usesRecipientDirectorySearch(
    query: String,
    accountIdHex: (String) -> String? = { null },
): Boolean =
    isPlainNameQuery(query, accountIdHex) ||
        ChatListIdentifierSearch.classify(query) is ChatListIdentifierSearch.Identifier.Nip05

/**
 * Directory matches are discovery, not proof of a NIP-05 claim. A resolved
 * identity takes precedence, including a self/member result that the caller
 * cannot select. Never fall back to a different key after successful lookup.
 */
@Suppress("LongParameterList") // Mirrors the existing directory projection with its exclusions and follow state.
internal fun recipientDirectoryMatches(
    query: String,
    resolvedHex: String?,
    known: List<RecipientSearch.Candidate>,
    discovered: List<RecipientSearch.Candidate>,
    activeAccountIdHex: String?,
    excludeAccountIdHexes: Set<String> = emptySet(),
    followedAccountIds: Set<String> = emptySet(),
    accountIdHex: (String) -> String? = { null },
): List<RecipientSearch.Candidate> =
    if (resolvedHex != null || (query.isNotBlank() && !usesRecipientDirectorySearch(query, accountIdHex))) {
        emptyList()
    } else {
        RecipientSearch.mergeAndBrowse(
            query,
            known,
            discovered,
            activeAccountIdHex,
            excludeAccountIdHexes,
            followedAccountIds,
        )
    }
