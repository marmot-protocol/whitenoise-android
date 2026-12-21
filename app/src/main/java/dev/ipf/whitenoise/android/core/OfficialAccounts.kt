package dev.ipf.whitenoise.android.core

import java.text.Normalizer
import java.util.Locale

/** Canonical role of a hardcoded official White Noise or Marmot Protocol account. */
enum class OfficialAccountRole {
    WhiteNoise,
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
    /** Public White Noise profile, separate from the support account and release verification policy. */
    private const val WHITE_NOISE_NPUB = "npub1whtn0s68y3cs98zysa4nxrfzss5g5snhndv35tk5m2sudsr7ltms48r3ec"

    /** Official Marmot Protocol public key (`npub`). */
    const val MARMOT_PROTOCOL_NPUB = "npub1marm0t9qkmv8lq7pe7vdx60ed8fl2d876a2ytk3ade208dlyfweqg5r6m9"

    private const val WHITE_NOISE_HEX = "75d737c3472471029c44876b330d2284288a42779b591a2ed4daa1c6c07efaf7"
    private const val WHITE_NOISE_SUPPORT_HEX = "1136006d965b8ffb0e8d0e842750d68a6cd06093957f14bcefb47bb228f0cc35"
    private const val MARMOT_PROTOCOL_HEX = "df47b7aca0b6d87f83c1cf98d369f969d3f534fed75445da3d6e54f3b7e44bb2"
    private const val HEX_PUBKEY_LENGTH = 64
    private const val COUNTRY_TLD_LENGTH = 2
    private const val NOSTR_URI_PREFIX = "nostr:"
    private const val NPUB_PREFIX = "npub1"
    private const val NPROFILE_PREFIX = "nprofile1"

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
            WHITE_NOISE_HEX to OfficialAccountRole.WhiteNoise,
            WHITE_NOISE_SUPPORT_HEX to OfficialAccountRole.WhiteNoiseSupport,
            MARMOT_PROTOCOL_HEX to OfficialAccountRole.MarmotProtocol,
        )

    private val OFFICIAL_HEX_BY_NPUB: Map<String, String> =
        mapOf(
            WHITE_NOISE_NPUB to WHITE_NOISE_HEX,
            SupportContact.NPUB to WHITE_NOISE_SUPPORT_HEX,
            MARMOT_PROTOCOL_NPUB to MARMOT_PROTOCOL_HEX,
        )

    /** Display names for offline comparisons, including on a fresh install with no cached profiles. */
    internal val referenceNamesByHex =
        OFFICIAL_ROLES_BY_HEX.mapValues { (_, role) ->
            when (role) {
                OfficialAccountRole.WhiteNoise -> "White Noise"
                OfficialAccountRole.WhiteNoiseSupport -> "White Noise Support"
                OfficialAccountRole.MarmotProtocol -> "Marmot Protocol"
            }
        }

    private val EXACT_BRAND_COMPACT_NAMES =
        setOf("whitenoise", "whitenoiseapp", "whitenoisechat", "marmotprotocol", "marmotapp", "marmotchat")
    private val BRAND_COMPACT_ROOTS = listOf("marmotprotocol", "whitenoise", "marmot")
    private val UNAMBIGUOUS_DOMAIN_BRAND_ROOTS = listOf("whitenoise", "marmotprotocol")
    private val SECOND_LEVEL_PUBLIC_SUFFIXES = setOf("co", "com", "org", "net", "gov", "edu", "ac")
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
    fun officialAccountRole(accountIdHexOrNpub: String?): OfficialAccountRole? {
        val raw = accountIdHexOrNpub?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = normalizeOfficialNostrPrefix(raw)
        val bare = normalized.removePrefix(NOSTR_URI_PREFIX)
        val resolvedHex =
            when {
                isHexPublicKey(raw) -> raw.lowercase(Locale.ROOT)
                bare.startsWith(NPUB_PREFIX, ignoreCase = true) -> knownOfficialNpubHex(bare, OFFICIAL_HEX_BY_NPUB)
                bare.startsWith(NPROFILE_PREFIX, ignoreCase = true) ->
                    if (MdkReferenceDecoder.isMainThread()) {
                        MdkReferenceDecoder.cachedIdentityHex(normalized)
                    } else {
                        MdkReferenceDecoder.decodeIdentityHex(normalized)
                    }
                else -> null
            }
        return resolvedHex?.let(OFFICIAL_ROLES_BY_HEX::get)
    }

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

    /**
     * Normalizes a 64-character hex pubkey, `npub`, or `nprofile` (bare or `nostr:`-wrapped) into
     * canonical lowercase hex via MDK's shared identity decoder (`mdk#3911`).
     */
    internal fun canonicalHexKey(accountIdHexOrNpub: String?): String? {
        val raw = accountIdHexOrNpub?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = normalizeOfficialNostrPrefix(raw)
        val bare = normalized.removePrefix(NOSTR_URI_PREFIX)
        return when {
            isHexPublicKey(raw) -> raw.lowercase(Locale.ROOT)
            else ->
                knownOfficialNpubHex(bare, OFFICIAL_HEX_BY_NPUB)
                    ?: MdkReferenceDecoder.decodeIdentityHex(normalized)
        }
    }

    /** Evaluates a display name or NIP-05 local part for exact brand claims or brand-plus-authority pairs. */
    private fun matchesBrandImpersonationName(rawName: String?): Boolean {
        val normalized = normalizeForMatching(rawName) ?: return false
        val candidates = listOf(normalized, foldCommonLeetDigits(normalized)).distinct()
        return candidates.any { spaced ->
            val tokens = spaced.split(' ').filter { it.isNotEmpty() }
            val compact = tokens.joinToString(separator = "")
            tokens.isNotEmpty() && (compact in EXACT_BRAND_COMPACT_NAMES || containsBrandAndAuthority(tokens, compact))
        }
    }

    /** Evaluates a NIP-05 identifier for impersonating local parts, lookalike brand domains, and support claims. */
    private fun matchesBrandImpersonationNip05(rawNip05: String?): Boolean {
        val trimmed = rawNip05?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val atIndex = trimmed.indexOf('@')
        return if (atIndex < 0) {
            matchesBrandImpersonationName(trimmed)
        } else {
            val localRaw = trimmed.substring(0, atIndex)
            matchesBrandImpersonationName(localRaw) ||
                matchesBrandImpersonationDomain(localRaw, trimmed.substring(atIndex + 1))
        }
    }

    /** Evaluates the domain and local-part pair of a NIP-05 identifier for lookalike brand or support claims. */
    private fun matchesBrandImpersonationDomain(
        localRaw: String,
        rawDomain: String,
    ): Boolean {
        val nonTldLabels = extractNonTldDomainLabels(rawDomain)
        if (nonTldLabels.isEmpty()) return false
        val nonTldJoined = nonTldLabels.joinToString(separator = " ")
        val nonTldCompact = nonTldLabels.joinToString(separator = "") { it.replace(" ", "") }
        val nonTldVariants = listOf(nonTldJoined, foldCommonLeetDigits(nonTldJoined)).distinct()
        val domainHasBrandAuthority =
            nonTldVariants.any { spaced ->
                val tokens = spaced.split(' ').filter { it.isNotEmpty() }
                containsBrandAndAuthority(tokens, tokens.joinToString(separator = ""))
            }
        val compactVariants = listOf(nonTldCompact, foldCommonLeetDigits(nonTldCompact)).distinct()
        // Checks compact domain variants for exact brand domains and embedded unambiguous brand roots.
        val exactBrandDomain = compactVariants.any { it in EXACT_BRAND_COMPACT_NAMES || it == "marmot" }
        val domainCarriesUnambiguousBrand =
            compactVariants.any { compact -> UNAMBIGUOUS_DOMAIN_BRAND_ROOTS.any { it in compact } }
        // Normalizes a NIP-05 local part (preserving `_`) into raw and leet-folded compact variants.
        val localClaim = if (localRaw.trim() == "_") "_" else normalizeForMatching(localRaw)?.replace(" ", "")
        val localVariants = localClaim?.let { listOf(it, foldCommonLeetDigits(it)).distinct() }.orEmpty()
        val localMatchesBrandClaim = localVariants.any { it in BRAND_NIP05_LOCAL_CLAIMS }
        val localIsAuthority = localVariants.any { it in AUTHORITY_TOKENS || splitsIntoAuthorityTokens(it) }
        return domainHasBrandAuthority ||
            (exactBrandDomain && localMatchesBrandClaim) ||
            (domainCarriesUnambiguousBrand && localIsAuthority)
    }

    /** Splits [rawDomain] into normalized non-TLD labels, dropping one- or two-part public suffixes. */
    private fun extractNonTldDomainLabels(rawDomain: String): List<String> {
        val domainLabels = rawDomain.split('.').mapNotNull(::normalizeForMatching).filter { it.isNotEmpty() }
        val hasTwoPartSuffix =
            domainLabels.size >= 3 &&
                domainLabels.last().length == COUNTRY_TLD_LENGTH &&
                domainLabels[domainLabels.lastIndex - 1] in SECOND_LEVEL_PUBLIC_SUFFIXES
        return when {
            hasTwoPartSuffix -> domainLabels.dropLast(2)
            domainLabels.size >= 2 -> domainLabels.dropLast(1)
            else -> emptyList()
        }
    }

    /** Matches a brand token paired with an authority token, or a compound token with exact authority affixes. */
    private fun containsBrandAndAuthority(
        tokens: List<String>,
        compact: String,
    ): Boolean {
        val hasBrandToken =
            tokens.any { it == "whitenoise" || it == "marmot" || it == "marmotprotocol" } ||
                tokens.zipWithNext().any { (first, second) -> first == "white" && second == "noise" }
        val hasAuthorityToken = tokens.any { it in AUTHORITY_TOKENS || splitsIntoAuthorityTokens(it) }
        val hasCompoundBrandAuthority =
            BRAND_COMPACT_ROOTS.any { brand ->
                val idx = compact.indexOf(brand)
                if (idx < 0) {
                    false
                } else {
                    val before = compact.substring(0, idx)
                    val after = compact.substring(idx + brand.length)
                    splitsIntoAuthorityTokens(before) || splitsIntoAuthorityTokens(after)
                }
            }
        return (hasBrandToken && hasAuthorityToken) || hasCompoundBrandAuthority
    }

    /** Returns true when a non-empty string segments completely into one or more [AUTHORITY_TOKENS]. */
    private fun splitsIntoAuthorityTokens(value: String): Boolean {
        if (value.isEmpty()) return false
        val reachable = BooleanArray(value.length + 1)
        reachable[0] = true
        for (start in value.indices) {
            if (!reachable[start]) continue
            for (token in AUTHORITY_TOKENS) {
                val end = start + token.length
                if (end <= value.length && !reachable[end] && value.regionMatches(start, token, 0, token.length)) {
                    reachable[end] = true
                }
            }
        }
        return reachable[value.length]
    }

    /** Strips invisibles/diacritics, applies NFKC and Cyrillic/Greek homoglyph folding, and collapses separators. */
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
}

/** Maps common numeric leet substitutions (`0`, `1`, `3`, `5`) to their Latin letter counterparts. */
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

private const val OFFICIAL_HEX_PUBKEY_LENGTH = 64
private const val OFFICIAL_NOSTR_URI_PREFIX = "nostr:"

/** True when [value] is a 64-character ASCII hexadecimal public key. */
private fun isHexPublicKey(value: String): Boolean =
    value.length == OFFICIAL_HEX_PUBKEY_LENGTH &&
        value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }

/** Normalizes any case-insensitive `nostr:` prefix on [raw] to lowercase `nostr:` for MDK decoding. */
private fun normalizeOfficialNostrPrefix(raw: String): String =
    if (raw.startsWith(OFFICIAL_NOSTR_URI_PREFIX, ignoreCase = true)) {
        OFFICIAL_NOSTR_URI_PREFIX + raw.substring(OFFICIAL_NOSTR_URI_PREFIX.length)
    } else {
        raw
    }

/** Resolves a single-case official `npub1` against [knownByNpub] without crossing UniFFI. */
private fun knownOfficialNpubHex(
    bare: String,
    knownByNpub: Map<String, String>,
): String? {
    val lower = bare.lowercase(Locale.ROOT)
    val singleCase = bare == lower || bare == bare.uppercase(Locale.ROOT)
    return if (singleCase) knownByNpub[lower] else null
}
