package dev.ipf.whitenoise.android.core

import java.util.Locale

/**
 * A locally known contact against whom unknown senders are compared for lookalike names or NIP-05 addresses.
 *
 * [priority] ranks trust closeness: 1 = local nickname/petname, 2 = active DM peer, 3 = 1-hop follow.
 */
internal data class TrustedContactReference(
    val accountIdHex: String,
    val labels: List<String>,
    val nip05Domain: String? = null,
    val priority: Int,
    val nip05: String? = null,
)

/** Severity of a detected lookalike impersonation signal. */
internal enum class LookalikeSeverity {
    High,
    Caution,
}

/** Specific local heuristic that triggered a lookalike warning. */
internal enum class LookalikeReason {
    ExactSkeleton,
    Homoglyph,
    NearMatch,
    Nip05DomainLookalike,
}

/** Result of a positive local impersonation match against a different trusted public key. */
internal data class LookalikeMatch(
    val matchedAccountIdHex: String,
    val matchedDisplayLabel: String,
    val severity: LookalikeSeverity,
    val reason: LookalikeReason,
)

/** Candidate identity metadata evaluated against the viewer's trusted contacts. */
internal data class LookalikeCandidate(
    val accountIdHex: String,
    val labels: List<String>,
    val nip05: String? = null,
)

/**
 * Pure, 100% local, zero-network lookalike and homoglyph impersonation detection engine.
 *
 * Compares unknown senders' display labels and NIP-05 addresses against saved nicknames, active DM peers,
 * and 1-hop follows using confusable-resistant Unicode skeleton normalization, O(n) Damerau-Levenshtein
 * distance <= 1 for distinctive handles, and exact-identifier or Punycode/typosquatting checks for NIP-05.
 */
internal object ImpersonationDetector {
    const val PRIORITY_NICKNAME = 1
    const val PRIORITY_ACTIVE_DM = 2
    const val PRIORITY_FOLLOW = 3

    private const val MIN_EXACT_SKELETON_LENGTH = 3
    private const val MIN_NEAR_MATCH_SKELETON_LENGTH = 6
    private const val MIN_DOMAIN_TYPO_LENGTH = 6
    private const val MIN_DOMAIN_HOST_LABEL_LENGTH = 4

    /**
     * Evaluates [candidate] against [trustedContacts] and returns the highest-priority lookalike match,
     * or null when [candidate] is already trusted, dismissed at caution severity, or has no lookalike match.
     */
    fun detect(
        candidate: LookalikeCandidate,
        trustedContacts: List<TrustedContactReference>,
        trustedAccountIds: Set<String>,
        dismissedPairs: Set<Pair<String, String>> = emptySet(),
    ): LookalikeMatch? {
        val candidateHex = normalizeHex(candidate.accountIdHex)
        val normalizedTrustedIds = trustedAccountIds.mapNotNullTo(hashSetOf(), ::normalizeHex)
        val candidateLabels =
            candidate.labels
                .map(String::trim)
                .filter(String::isNotEmpty)
                .map(ImpersonationSkeleton::normalizeLabel)
        val candidateNip05 = ImpersonationSkeleton.parseNip05(candidate.nip05)
        val candidateDomain = candidateNip05?.second ?: ImpersonationSkeleton.extractNip05Domain(candidate.nip05)
        val ineligible =
            candidateHex == null ||
                candidateHex in normalizedTrustedIds ||
                (candidateLabels.isEmpty() && candidateDomain == null)
        return if (ineligible) {
            null
        } else {
            val normalizedDismissed = normalizeDismissedPairs(dismissedPairs)
            val normalizedCandidate =
                PreparedCandidate(
                    hex = candidateHex,
                    labels = candidateLabels,
                    nip05 = candidateNip05,
                    domain = candidateDomain,
                )
            trustedContacts
                .mapNotNull { contact -> evaluateContact(normalizedCandidate, contact, normalizedDismissed) }
                .minWithOrNull(RankedMatchComparator)
                ?.match
        }
    }

    /** Evaluates one trusted contact against [candidate] and suppresses dismissed caution matches only. */
    private fun evaluateContact(
        candidate: PreparedCandidate,
        contact: TrustedContactReference,
        dismissedPairs: Set<Pair<String, String>>,
    ): RankedMatch? {
        val contactHex = normalizeHex(contact.accountIdHex)
        val nonBlankLabels = contact.labels.map(String::trim).filter(String::isNotEmpty)
        val trustedNip05 = ImpersonationSkeleton.parseNip05(contact.nip05)
        val trustedDomain = trustedNip05?.second ?: ImpersonationSkeleton.extractNip05Domain(contact.nip05Domain)
        val displayLabel = nonBlankLabels.firstOrNull() ?: contact.nip05?.trim() ?: trustedDomain.orEmpty()
        val excluded = contactHex == null || contactHex == candidate.hex || displayLabel.isEmpty()
        return if (excluded) {
            null
        } else {
            val labelMatch =
                bestLabelMatch(
                    candidateLabels = candidate.labels,
                    trustedLabels = nonBlankLabels,
                    contactHex = contactHex,
                    displayLabel = displayLabel,
                    priority = contact.priority,
                )
            val nip05Match =
                Nip05Matcher.evaluate(
                    candidate = candidate,
                    trustedNip05 = trustedNip05,
                    trustedDomain = trustedDomain,
                    contactHex = contactHex,
                    priority = contact.priority,
                )
            val best = listOfNotNull(labelMatch, nip05Match).minWithOrNull(RankedMatchComparator)
            val isDismissedCaution =
                best != null &&
                    best.match.severity == LookalikeSeverity.Caution &&
                    (candidate.hex to contactHex) in dismissedPairs
            if (isDismissedCaution) null else best
        }
    }

    /** Returns the highest-ranked match across all candidate and trusted label combinations. */
    private fun bestLabelMatch(
        candidateLabels: List<NormalizedLabel>,
        trustedLabels: List<String>,
        contactHex: String,
        displayLabel: String,
        priority: Int,
    ): RankedMatch? {
        var best: RankedMatch? = null
        val normalizedTrusted = trustedLabels.map(ImpersonationSkeleton::normalizeLabel)
        val trustedRawVisibles = normalizedTrusted.mapTo(hashSetOf()) { it.rawVisibleLower }
        val trustedRawFoldeds = normalizedTrusted.mapTo(hashSetOf()) { it.rawFolded }
        val target =
            ContactLabelTarget(
                contactHex = contactHex,
                displayLabel = displayLabel,
                priority = priority,
                forms = TrustedLabelForms(trustedRawVisibles, trustedRawFoldeds),
            )
        for (cand in candidateLabels) {
            for (trusted in normalizedTrusted) {
                val match = matchLabelPair(cand, trusted, target)
                if (match != null && (best == null || RankedMatchComparator.compare(match, best) < 0)) {
                    best = match
                }
            }
        }
        return best
    }

    /** Compares one candidate/trusted label pair for homoglyph, exact-skeleton, or distance-1 near-match signals. */
    private fun matchLabelPair(
        cand: NormalizedLabel,
        trusted: NormalizedLabel,
        target: ContactLabelTarget,
    ): RankedMatch? {
        val candSkel = cand.skeleton
        val trustedSkel = trusted.skeleton
        val tooShort = candSkel.length < MIN_EXACT_SKELETON_LENGTH || trustedSkel.length < MIN_EXACT_SKELETON_LENGTH
        val distinctiveLength =
            candSkel.length >= MIN_NEAR_MATCH_SKELETON_LENGTH && trustedSkel.length >= MIN_NEAR_MATCH_SKELETON_LENGTH
        return when {
            tooShort -> null
            candSkel == trustedSkel -> {
                val usedHomoglyph = isHomoglyphMatch(cand, target.forms)
                val reason = if (usedHomoglyph) LookalikeReason.Homoglyph else LookalikeReason.ExactSkeleton
                val severity =
                    if (usedHomoglyph || target.priority <= PRIORITY_ACTIVE_DM) {
                        LookalikeSeverity.High
                    } else {
                        LookalikeSeverity.Caution
                    }
                RankedMatch(LookalikeMatch(target.contactHex, target.displayLabel, severity, reason), target.priority)
            }
            distinctiveLength && ImpersonationSkeleton.isWithinEditDistanceOne(candSkel, trustedSkel) -> {
                val match =
                    LookalikeMatch(
                        matchedAccountIdHex = target.contactHex,
                        matchedDisplayLabel = target.displayLabel,
                        severity = LookalikeSeverity.Caution,
                        reason = LookalikeReason.NearMatch,
                    )
                RankedMatch(match, target.priority)
            }
            else -> null
        }
    }

    /**
     * True when [cand] introduced spoofing format chars, compatibility homoglyphs, or cross-script confusables
     * that do not already appear verbatim on any label of the same trusted contact.
     */
    private fun isHomoglyphMatch(
        cand: NormalizedLabel,
        contactForms: TrustedLabelForms,
    ): Boolean {
        val differsInRawVisible = cand.rawVisibleLower !in contactForms.rawVisibles
        val spoofedHiddenOrCompat =
            differsInRawVisible && (cand.hadHiddenSpoofingChars || cand.hadCompatibilityHomoglyphs)
        val crossScript =
            differsInRawVisible && cand.hadScriptHomoglyphs && cand.rawFolded !in contactForms.rawFoldeds
        return spoofedHiddenOrCompat || crossScript
    }

    /** Encapsulates NIP-05 exact-address and domain typosquatting/Punycode matching. */
    private object Nip05Matcher {
        /**
         * Checks exact full `local@domain` NIP-05 spoofing and domain typosquatting/Punycode lookalikes.
         * Populates [LookalikeMatch.matchedDisplayLabel] with the matched address or domain for natural copy.
         */
        fun evaluate(
            candidate: PreparedCandidate,
            trustedNip05: Pair<String, String>?,
            trustedDomain: String?,
            contactHex: String,
            priority: Int,
        ): RankedMatch? {
            val exactMatch =
                if (candidate.nip05 != null && trustedNip05 != null) {
                    matchExactAddress(candidate.nip05, trustedNip05, contactHex, priority)
                } else {
                    null
                }
            return exactMatch
                ?: matchLookalikeDomain(
                    candDomain = candidate.domain,
                    trustedNip05 = trustedNip05,
                    trustedDomain = trustedDomain,
                    contactHex = contactHex,
                    priority = priority,
                )
        }

        /**
         * Flags an unknown account claiming the same canonical `local@domain` NIP-05 address (including `_@domain`)
         * or a confusable/separator-equivalent address on the same normalized domain.
         */
        private fun matchExactAddress(
            candNip05: Pair<String, String>,
            trustedNip05: Pair<String, String>,
            contactHex: String,
            priority: Int,
        ): RankedMatch? {
            val matchedAddress = "${trustedNip05.first}@${trustedNip05.second}"
            val exactCanonical = candNip05.first == trustedNip05.first && candNip05.second == trustedNip05.second
            return if (exactCanonical) {
                val severity = if (priority <= PRIORITY_ACTIVE_DM) LookalikeSeverity.High else LookalikeSeverity.Caution
                RankedMatch(
                    LookalikeMatch(contactHex, matchedAddress, severity, LookalikeReason.Nip05DomainLookalike),
                    priority,
                )
            } else {
                matchNormalizedAddress(candNip05, trustedNip05, matchedAddress, contactHex, priority)
            }
        }

        /** Evaluates confusable or separator-only `local@domain` variants without elevating separator-only changes. */
        private fun matchNormalizedAddress(
            candNip05: Pair<String, String>,
            trustedNip05: Pair<String, String>,
            matchedAddress: String,
            contactHex: String,
            priority: Int,
        ): RankedMatch? {
            val candLocal = ImpersonationSkeleton.normalizeLabel(candNip05.first)
            val trustedLocal = ImpersonationSkeleton.normalizeLabel(trustedNip05.first)
            val candDomainSkel = ImpersonationSkeleton.normalizeDomainSkeleton(candNip05.second)
            val trustedDomainSkel = ImpersonationSkeleton.normalizeDomainSkeleton(trustedNip05.second)
            val sameAddress =
                candLocal.skeleton.isNotEmpty() &&
                    candLocal.skeleton == trustedLocal.skeleton &&
                    candDomainSkel == trustedDomainSkel
            return if (sameAddress) {
                val trustedForms = TrustedLabelForms(setOf(trustedLocal.rawVisibleLower), setOf(trustedLocal.rawFolded))
                val usedConfusables =
                    isHomoglyphMatch(candLocal, trustedForms) || candNip05.second != trustedNip05.second
                val severity =
                    if (usedConfusables || priority <= PRIORITY_ACTIVE_DM) {
                        LookalikeSeverity.High
                    } else {
                        LookalikeSeverity.Caution
                    }
                RankedMatch(
                    LookalikeMatch(contactHex, matchedAddress, severity, LookalikeReason.Nip05DomainLookalike),
                    priority,
                )
            } else {
                null
            }
        }

        /** Flags NIP-05 domains that match via Punycode/homoglyph decoding or a one-character typo. */
        private fun matchLookalikeDomain(
            candDomain: String?,
            trustedNip05: Pair<String, String>?,
            trustedDomain: String?,
            contactHex: String,
            priority: Int,
        ): RankedMatch? {
            val looksLike =
                candDomain != null && trustedDomain != null && isDomainLookalike(candDomain, trustedDomain)
            return if (looksLike) {
                val matchedTarget = trustedNip05?.let { "${it.first}@${it.second}" } ?: requireNotNull(trustedDomain)
                RankedMatch(
                    LookalikeMatch(
                        matchedAccountIdHex = contactHex,
                        matchedDisplayLabel = matchedTarget,
                        severity = LookalikeSeverity.Caution,
                        reason = LookalikeReason.Nip05DomainLookalike,
                    ),
                    priority,
                )
            } else {
                null
            }
        }

        /** True when two distinct NIP-05 domains share a Punycode/homoglyph skeleton or differ by one typo edit. */
        private fun isDomainLookalike(
            candidateDomain: String,
            trustedDomain: String,
        ): Boolean {
            if (candidateDomain == trustedDomain) return false
            val candSkel = ImpersonationSkeleton.normalizeDomainSkeleton(candidateDomain)
            val trustedSkel = ImpersonationSkeleton.normalizeDomainSkeleton(trustedDomain)
            val sameSkeleton = candSkel.isNotEmpty() && candSkel == trustedSkel
            val longEnough = candSkel.length >= MIN_DOMAIN_TYPO_LENGTH && trustedSkel.length >= MIN_DOMAIN_TYPO_LENGTH
            val distinctHosts =
                hostLabelLength(candSkel) >= MIN_DOMAIN_HOST_LABEL_LENGTH &&
                    hostLabelLength(trustedSkel) >= MIN_DOMAIN_HOST_LABEL_LENGTH
            val nearDomainMatch =
                longEnough && distinctHosts && ImpersonationSkeleton.isWithinEditDistanceOne(candSkel, trustedSkel)
            return sameSkeleton || nearDomainMatch
        }

        /** Returns the character length of the domain portion before the final dot. */
        private fun hostLabelLength(domain: String): Int {
            val host = domain.substringBeforeLast('.', missingDelimiterValue = "")
            return host.length
        }
    }

    /** Canonicalizes a hex public key to trimmed lowercase, or null when blank. */
    private fun normalizeHex(raw: String?): String? = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)

    /** Canonicalizes dismissed `(candidateHex, matchedHex)` pairs to lowercase hex. */
    private fun normalizeDismissedPairs(pairs: Set<Pair<String, String>>): Set<Pair<String, String>> =
        pairs.mapNotNullTo(hashSetOf()) { (candidate, matched) ->
            val candHex = normalizeHex(candidate)
            val matchHex = normalizeHex(matched)
            if (candHex != null && matchHex != null) candHex to matchHex else null
        }

    private data class TrustedLabelForms(
        val rawVisibles: Set<String>,
        val rawFoldeds: Set<String>,
    )

    private data class ContactLabelTarget(
        val contactHex: String,
        val displayLabel: String,
        val priority: Int,
        val forms: TrustedLabelForms,
    )

    private data class PreparedCandidate(
        val hex: String,
        val labels: List<NormalizedLabel>,
        val nip05: Pair<String, String>?,
        val domain: String?,
    )

    private data class RankedMatch(
        val match: LookalikeMatch,
        val priority: Int,
    )

    private val RankedMatchComparator: Comparator<RankedMatch> =
        compareBy<RankedMatch>(
            { it.match.severity.ordinal },
            { it.priority },
            { reasonRank(it.match.reason) },
            { it.match.matchedAccountIdHex },
        )

    /** Orders lookalike reasons from strongest spoofing evidence to weakest. */
    private fun reasonRank(reason: LookalikeReason): Int =
        when (reason) {
            LookalikeReason.Homoglyph -> RANK_HOMOGLYPH
            LookalikeReason.ExactSkeleton -> RANK_EXACT_SKELETON
            LookalikeReason.Nip05DomainLookalike -> RANK_NIP05_DOMAIN
            LookalikeReason.NearMatch -> RANK_NEAR_MATCH
        }

    private const val RANK_HOMOGLYPH = 0
    private const val RANK_EXACT_SKELETON = 1
    private const val RANK_NIP05_DOMAIN = 2
    private const val RANK_NEAR_MATCH = 3
}
