package dev.ipf.whitenoise.android.core

import java.text.Normalizer
import java.util.Locale

/** Canonical role of a hardcoded official White Noise or Marmot Protocol account. */
enum class OfficialAccountRole {
    WhiteNoiseSupport,
    MarmotProtocol,
}

/**
 * Hardcoded registry of official White Noise / Marmot Protocol public keys and pure impersonation heuristics.
 *
 * Official accounts are matched strictly by canonical 64-character lowercase hex public key (accepting either
 * hex or Bech32 `npub` inputs). Any other account claiming reserved White Noise / Marmot brand or support
 * identities in its display name or NIP-05 identifier is flagged as a suspected impersonator.
 */
object OfficialAccounts {
    /** Official Marmot Protocol public key (`npub`). */
    const val MARMOT_PROTOCOL_NPUB = "npub1marm0t9qkmv8lq7pe7vdx60ed8fl2d876a2ytk3ade208dlyfweqg5r6m9"

    private const val HEX_PUBKEY_LENGTH = 64
    private const val PUBKEY_BYTE_LENGTH = 32
    private const val BECH32_DATA_BITS = 5
    private const val BYTE_BITS = 8
    private const val NIBBLE_BITS = 4
    private const val NIBBLE_MASK = 0x0f
    private const val MIN_COMPOUND_AUTHORITY_LENGTH = 4
    private const val NOSTR_URI_PREFIX = "nostr:"
    private const val HEX_CHARS = "0123456789abcdef"

    private val UPPERCASE_HOMOGLYPH_MAP: Map<Char, Char> =
        mapOf(
            '\u0397' to 'h', // Greek Η
            '\u039d' to 'n', // Greek Ν
            '\u039c' to 'm', // Greek Μ
            '\u03a4' to 't', // Greek Τ
        )

    private val INVISIBLE_AND_CONTROL_REGEX = Regex("[\\p{Cf}\\p{Cc}]")
    private val COMBINING_MARKS_REGEX = Regex("\\p{Mn}+")
    private val NON_ALNUM_SEPARATOR_REGEX = Regex("[^a-z0-9]+")

    private val OFFICIAL_ROLES_BY_HEX: Map<String, OfficialAccountRole> =
        mapOf(
            requireNotNull(canonicalHexKey(SupportContact.NPUB)) {
                "SupportContact.NPUB must decode to a valid 32-byte public key"
            } to OfficialAccountRole.WhiteNoiseSupport,
            requireNotNull(canonicalHexKey(MARMOT_PROTOCOL_NPUB)) {
                "MARMOT_PROTOCOL_NPUB must decode to a valid 32-byte public key"
            } to OfficialAccountRole.MarmotProtocol,
        )

    private val EXACT_BRAND_COMPACT_NAMES =
        setOf(
            "whitenoise",
            "whitenoiseapp",
            "whitenoisechat",
            "marmot",
            "marmotprotocol",
            "marmotapp",
            "marmotchat",
        )

    private val BRAND_COMPACT_ROOTS =
        listOf(
            "marmotprotocol",
            "whitenoise",
            "marmot",
        )

    private val AUTHORITY_TOKENS =
        setOf(
            "support",
            "official",
            "admin",
            "administrator",
            "team",
            "staff",
            "help",
            "helpdesk",
            "security",
            "verified",
            "moderator",
            "recovery",
            "service",
            "services",
            "desk",
        )

    private val BRAND_NIP05_LOCAL_CLAIMS =
        AUTHORITY_TOKENS + setOf("_", "info", "contact", "hello") + EXACT_BRAND_COMPACT_NAMES

    private val HOMOGLYPH_MAP: Map<Char, Char> =
        mapOf(
            // Cyrillic lookalikes
            '\u0430' to 'a', // а
            '\u0432' to 'b', // в
            '\u0441' to 'c', // с
            '\u0501' to 'd', // ԁ
            '\u0435' to 'e', // е
            '\u0451' to 'e', // ё
            '\u0454' to 'e', // є
            '\u0493' to 'f', // ғ
            '\u0261' to 'g', // ɡ
            '\u04bb' to 'h', // һ
            '\u043d' to 'h', // н
            '\u0456' to 'i', // і
            '\u0457' to 'i', // ї
            '\u0458' to 'j', // ј
            '\u043a' to 'k', // к
            '\u04cf' to 'l', // ӏ
            '\u043c' to 'm', // м
            '\u0578' to 'n', // ո
            '\u043e' to 'o', // о
            '\u04e9' to 'o', // ө
            '\u0440' to 'p', // р
            '\u051b' to 'q', // ԛ
            '\u0433' to 'r', // г
            '\u0455' to 's', // ѕ
            '\u0442' to 't', // т
            '\u0443' to 'y', // у
            '\u0475' to 'v', // ѵ
            '\u051d' to 'w', // ԝ
            '\u0445' to 'x', // х
            // Greek lookalikes
            '\u03b1' to 'a', // α
            '\u03b2' to 'b', // β
            '\u03b5' to 'e', // ε
            '\u03b7' to 'n', // η
            '\u03b9' to 'i', // ι
            '\u03ba' to 'k', // κ
            '\u03bc' to 'm', // μ
            '\u03bd' to 'v', // ν
            '\u03bf' to 'o', // ο
            '\u03c1' to 'p', // ρ
            '\u03c2' to 's', // ς
            '\u03c3' to 's', // σ
            '\u03c4' to 't', // τ
            '\u03c5' to 'u', // υ
            '\u03c7' to 'x', // χ
            '\u03c9' to 'w', // ω
            // Latin lookalikes
            '\u0131' to 'i', // dotless ı
        )

    /** Returns true when [accountIdHexOrNpub] resolves to a hardcoded official public key. */
    fun isOfficialAccount(accountIdHexOrNpub: String?): Boolean = officialAccountRole(accountIdHexOrNpub) != null

    /** Returns the [OfficialAccountRole] for [accountIdHexOrNpub], or null if not an official key. */
    fun officialAccountRole(accountIdHexOrNpub: String?): OfficialAccountRole? =
        canonicalHexKey(accountIdHexOrNpub)
            ?.let(OFFICIAL_ROLES_BY_HEX::get)

    /**
     * Returns true when an unverified account appears to impersonate White Noise, Marmot, or official support
     * through its [displayName] or [nip05] address. Hardcoded official accounts always return false.
     */
    fun isSuspectedBrandImpersonator(
        accountIdHexOrNpub: String?,
        displayName: String?,
        nip05: String? = null,
    ): Boolean =
        !isOfficialAccount(accountIdHexOrNpub) &&
            (matchesBrandImpersonationName(displayName) || matchesBrandImpersonationNip05(nip05))

    /** Normalizes either a 64-character hex pubkey or a Bech32 `npub` into canonical lowercase hex. */
    internal fun canonicalHexKey(accountIdHexOrNpub: String?): String? {
        val raw = accountIdHexOrNpub?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val stripped =
            if (raw.startsWith(NOSTR_URI_PREFIX, ignoreCase = true)) {
                raw.substring(NOSTR_URI_PREFIX.length).trim()
            } else {
                raw
            }
        val isCanonicalHex =
            stripped.length == HEX_PUBKEY_LENGTH &&
                stripped.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }
        return if (isCanonicalHex) {
            stripped.lowercase(Locale.ROOT)
        } else {
            NostrBech32Codec
                .decode(stripped)
                ?.takeIf { it.hrp == "npub" }
                ?.let { NostrBech32Codec.convertBits(it.data, BECH32_DATA_BITS, BYTE_BITS, pad = false) }
                ?.takeIf { it.size == PUBKEY_BYTE_LENGTH }
                ?.let { bytes ->
                    buildString(HEX_PUBKEY_LENGTH) {
                        for (byte in bytes) {
                            append(HEX_CHARS[(byte ushr NIBBLE_BITS) and NIBBLE_MASK])
                            append(HEX_CHARS[byte and NIBBLE_MASK])
                        }
                    }
                }
        }
    }

    private fun matchesBrandImpersonationName(rawName: String?): Boolean {
        val normalized = normalizeForMatching(rawName) ?: return false
        val leetFolded = foldCommonLeetDigits(normalized)
        return matchesNormalizedBrandClaim(normalized, allowExactBrand = true) ||
            (leetFolded != normalized && matchesNormalizedBrandClaim(leetFolded, allowExactBrand = true))
    }

    private fun matchesNormalizedBrandClaim(
        spaced: String,
        allowExactBrand: Boolean,
    ): Boolean {
        val tokens = spaced.split(' ').filter { it.isNotEmpty() }
        val compact = tokens.joinToString(separator = "")
        return tokens.isNotEmpty() &&
            ((allowExactBrand && compact in EXACT_BRAND_COMPACT_NAMES) || containsBrandAndAuthority(tokens, compact))
    }

    private fun matchesBrandImpersonationNip05(rawNip05: String?): Boolean {
        val trimmed = rawNip05?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val atIndex = trimmed.indexOf('@')
        return if (atIndex < 0) {
            matchesBrandImpersonationName(trimmed)
        } else {
            val localRaw = trimmed.substring(0, atIndex)
            val domainLabels =
                trimmed
                    .substring(atIndex + 1)
                    .split('.')
                    .mapNotNull(::normalizeForMatching)
                    .filter { it.isNotEmpty() }
            val nonTldLabels = if (domainLabels.size >= 2) domainLabels.dropLast(1) else emptyList()
            val nonTldJoined = nonTldLabels.joinToString(separator = " ")
            val nonTldCompact = nonTldLabels.joinToString(separator = "") { it.replace(" ", "") }
            val domainHasBrandAuthority =
                nonTldLabels.isNotEmpty() &&
                    (
                        matchesNormalizedBrandClaim(nonTldJoined, allowExactBrand = false) ||
                            matchesNormalizedBrandClaim(foldCommonLeetDigits(nonTldJoined), allowExactBrand = false)
                    )
            val exactBrandDomain =
                nonTldLabels.isNotEmpty() &&
                    (
                        nonTldCompact in EXACT_BRAND_COMPACT_NAMES ||
                            foldCommonLeetDigits(nonTldCompact) in EXACT_BRAND_COMPACT_NAMES
                    )
            val localClaim =
                if (localRaw.trim() == "_") "_" else normalizeForMatching(localRaw)?.replace(" ", "")
            val localMatchesBrandClaim =
                localClaim != null &&
                    (
                        localClaim in BRAND_NIP05_LOCAL_CLAIMS ||
                            foldCommonLeetDigits(localClaim) in BRAND_NIP05_LOCAL_CLAIMS
                    )
            matchesBrandImpersonationName(localRaw) ||
                domainHasBrandAuthority ||
                (exactBrandDomain && localMatchesBrandClaim)
        }
    }

    private fun containsBrandAndAuthority(
        tokens: List<String>,
        compact: String,
    ): Boolean {
        val hasBrand =
            tokens.any { it == "whitenoise" || it == "marmot" || it == "marmotprotocol" } ||
                tokens.zipWithNext().any { (first, second) -> first == "white" && second == "noise" } ||
                BRAND_COMPACT_ROOTS.any { brand -> compact.startsWith(brand) || compact.endsWith(brand) }
        val hasAuthority =
            tokens.any { it in AUTHORITY_TOKENS } ||
                BRAND_COMPACT_ROOTS.any { brand ->
                    val idx = compact.indexOf(brand)
                    if (idx < 0) {
                        false
                    } else {
                        val parts = listOf(compact.substring(0, idx), compact.substring(idx + brand.length))
                        parts.any { part ->
                            part in AUTHORITY_TOKENS ||
                                AUTHORITY_TOKENS.any { token ->
                                    token.length >= MIN_COMPOUND_AUTHORITY_LENGTH &&
                                        (part.startsWith(token) || part.endsWith(token))
                                }
                        }
                    }
                }
        return hasBrand && hasAuthority
    }

    private fun normalizeForMatching(input: String?): String? {
        val withoutInvisible =
            input
                ?.let { INVISIBLE_AND_CONTROL_REGEX.replace(it, "") }
                ?.takeIf { it.isNotBlank() }
                ?: return null
        val nfkc = Normalizer.normalize(withoutInvisible, Normalizer.Form.NFKC)
        val withoutMarks = COMBINING_MARKS_REGEX.replace(Normalizer.normalize(nfkc, Normalizer.Form.NFD), "")
        val folded =
            buildString(withoutMarks.length) {
                for (ch in withoutMarks) {
                    val mappedUpper = UPPERCASE_HOMOGLYPH_MAP[ch]
                    if (mappedUpper != null) {
                        append(mappedUpper)
                    } else {
                        val lower = ch.lowercaseChar()
                        append(HOMOGLYPH_MAP[lower] ?: lower)
                    }
                }
            }
        return NON_ALNUM_SEPARATOR_REGEX.replace(folded, " ").trim().takeIf { it.isNotEmpty() }
    }

    private fun foldCommonLeetDigits(value: String): String =
        buildString(value.length) {
            for (ch in value) {
                append(
                    when (ch) {
                        '0' -> 'o'
                        '1' -> 'i'
                        '3' -> 'e'
                        '5' -> 's'
                        else -> ch
                    },
                )
            }
        }
}
