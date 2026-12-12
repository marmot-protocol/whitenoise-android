package dev.ipf.whitenoise.android.core

import java.util.Locale

/** Sensitive QR or URI payloads that contact/profile surfaces must block with an anti-phishing warning. */
enum class SensitiveQrKind {
    /** Private key material (`nsec1...`, `nostr:nsec1...`, `ncryptsec1...`, `nostr:ncryptsec1...`). */
    PrivateKey,

    /** Remote-signer pairing or grant URIs (`bunker://...`, `nostrconnect://...`, `nostrsigner:...`). */
    RemoteSignerGrant,

    /**
     * Reserved privileged `marmot://` or flavor-scheme authorities
     * (`link-device`, `account-restore`, `signer`, `pair`, `login`, `export`).
     */
    PrivilegedAccountAction,
}

/**
 * Pure classifier separating private keys, remote-signer grants and reserved privileged app URIs from ordinary contact
 * and profile payloads so scanners and public deep-link entry points can fail closed with targeted anti-phishing copy.
 */
object SensitiveQrUriGuard {
    private const val NOSTR_PREFIX = "nostr:"
    private const val NSEC_PREFIX = "nsec1"
    private const val NCRYPTSEC_PREFIX = "ncryptsec1"
    private const val BUNKER_PREFIX = "bunker://"
    private const val NOSTR_CONNECT_PREFIX = "nostrconnect://"
    private const val NOSTR_SIGNER_PREFIX = "nostrsigner:"
    private const val HIERARCHICAL_PREFIX = "//"

    private val RESERVED_PRIVILEGED_AUTHORITIES =
        setOf(
            "link-device",
            "account-restore",
            "signer",
            "pair",
            "login",
            "export",
        )

    /** Returns the [SensitiveQrKind] when [raw] carries a sensitive credential or reserved privileged URI, or null. */
    fun classify(raw: String): SensitiveQrKind? {
        val trimmed = raw.trim()
        val lowered = trimmed.lowercase(Locale.ROOT)
        val nostrPayload = lowered.removePrefix(NOSTR_PREFIX)
        return when {
            trimmed.isEmpty() -> null
            nostrPayload.startsWith(NSEC_PREFIX) || nostrPayload.startsWith(NCRYPTSEC_PREFIX) ->
                SensitiveQrKind.PrivateKey
            lowered.startsWith(BUNKER_PREFIX) ||
                lowered.startsWith(NOSTR_CONNECT_PREFIX) ||
                lowered.startsWith(NOSTR_SIGNER_PREFIX) ->
                SensitiveQrKind.RemoteSignerGrant
            isReservedPrivilegedUri(trimmed) -> SensitiveQrKind.PrivilegedAccountAction
            else -> null
        }
    }

    /**
     * Returns true when [raw] targets a reserved privileged authority under `marmot://` or any White Noise flavor
     * scheme, in either hierarchical (`scheme://authority/...`) or opaque (`scheme:authority/...`) form.
     */
    fun isReservedPrivilegedUri(raw: String): Boolean {
        val trimmed = raw.trim()
        val colon = trimmed.indexOf(':')
        val scheme = if (colon > 0) trimmed.substring(0, colon).lowercase(Locale.ROOT) else ""
        if (scheme !in ProfileLink.PROFILE_SCHEMES) return false
        val afterColon = trimmed.substring(colon + 1)
        val authorityStart =
            if (afterColon.startsWith(HIERARCHICAL_PREFIX)) {
                afterColon.removePrefix(HIERARCHICAL_PREFIX)
            } else {
                afterColon.trimStart('/')
            }
        val authorityToken =
            authorityStart
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('@')
                .substringBefore(':')
                .lowercase(Locale.ROOT)
        return authorityToken in RESERVED_PRIVILEGED_AUTHORITIES
    }
}
