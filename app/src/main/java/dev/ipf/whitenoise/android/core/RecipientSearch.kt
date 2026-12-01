package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MatchQualityFfi
import dev.ipf.marmotkit.MatchedFieldFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import java.util.Locale

/**
 * Pure, Compose-free name matching for the New Chat / Create Group / Add Member
 * recipient picker. Known candidates come from already-loaded chat-list state;
 * live discovery candidates come from Marmot's lifecycle-bound user search.
 * This owns only pure ordering and matching so it stays unit-testable.
 *
 * The picker shows a browsable list up-front (#831): with a blank query the
 * candidates are returned as-is (the caller sorts them by recency), and typing
 * filters that same list in place by display name.
 */
object RecipientSearch {
    /**
     * Where a candidate came from, so the row can show a dim hint. [InDm] wins
     * over [InGroups] when the same person is both a DM partner and a fellow
     * group member — the direct relationship is the stronger signal.
     */
    sealed interface Source {
        data object InDm : Source

        data class InGroups(
            val count: Int,
        ) : Source
    }

    data class Candidate(
        val accountIdHex: String,
        val displayName: String,
        val npub: String,
        val source: Source? = null,
        /** Existing unnamed DM group to open locally when [source] is [InDm]. */
        val existingDmGroupIdHex: String? = null,
        /** Ephemeral profile metadata returned by live discovery. */
        val searchProfile: UserProfileMetadataFfi? = null,
        /** Social distance from the active account; 255 means off-graph discovery. */
        val searchRadius: UByte? = null,
        /** The profile field live discovery matched, so an engine key hit ranks as a key. */
        val searchMatchedField: MatchedFieldFfi? = null,
        val isFollowing: Boolean = false,
    )

    /**
     * Candidates to show in the picker for [query], excluding [activeAccountIdHex]
     * and [excludeAccountIdHexes] (e.g. current group members), de-duped by hex
     * (first wins). The input order is preserved for the browse case, so the
     * caller can pre-sort by recency.
     *
     * - Blank query: every remaining candidate, in input order.
     * - Non-blank query: rows matching a name, NIP-05, a key prefix of at least
     *   four characters, or an engine match, ranked by [PeoplePickerRanking]:
     *   exact name, name or username prefix, name or username substring, other
     *   directory matches, then key-only rows (stable within each tier, #4480).
     */
    fun browse(
        query: String,
        candidates: List<Candidate>,
        activeAccountIdHex: String?,
        excludeAccountIdHexes: Set<String> = emptySet(),
        // Ids the engine already matched against this query. The local filter
        // only sees names and nip05, so it must not re-judge a result matched on
        // a field it can't read (about) or one with no published profile at all.
        preMatchedAccountIdHexes: Set<String> = emptySet(),
    ): List<Candidate> {
        val needle = folded(query)
        val active = activeAccountIdHex?.trim()?.lowercase(Locale.ROOT)
        val excluded = excludeAccountIdHexes.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        val preMatched = preMatchedAccountIdHexes.mapTo(HashSet()) { it.normalized() }
        val seen = HashSet<String>()
        val eligible =
            candidates.filter { candidate ->
                val hex = candidate.accountIdHex.trim().lowercase(Locale.ROOT)
                hex.isNotEmpty() && (active == null || hex != active) && hex !in excluded && seen.add(hex)
            }
        if (needle.isEmpty()) return eligible
        return PeoplePickerRanking.ranked(eligible) { candidate ->
            matchTier(candidate, needle, candidate.accountIdHex.normalized() in preMatched)
        }
    }

    /**
     * The ranking tier [candidate] reaches for the folded [needle], or null when
     * no supported field matches. A key shown as the fallback label matches as a
     * key and a NIP-05 local part counts as a username. An engine match on profile
     * text ranks as another match and one on a key field as a key; any other engine
     * match ranks as another match only when no local key signal applies, so a name
     * field whose value is the person's own key still ranks as a key.
     */
    private fun matchTier(
        candidate: Candidate,
        needle: String,
        preMatched: Boolean,
    ): PeoplePickerRanking.Tier? {
        val keys = listOf(candidate.npub, candidate.accountIdHex)
        // Trust the engine's field only where Android cannot judge the match itself: profile text it
        // cannot read, and interior key substrings. Names and NIP-05 are judged by the checks below.
        val engineField = candidate.searchMatchedField?.takeIf { preMatched }
        val engineTextHit = engineField == MatchedFieldFfi.ABOUT
        val engineKeyHit = engineField in ENGINE_KEY_FIELDS
        val (keyLabels, names) =
            listOfNotNull(
                candidate.displayName,
                candidate.searchProfile?.displayName,
                candidate.searchProfile?.name,
            ).map(::folded)
                .partition { PeoplePickerRanking.isKeyLabel(it, candidate.npub, candidate.accountIdHex) }
        val nip05 = candidate.searchProfile?.nip05?.let(::folded)
        val username = nip05?.substringBefore('@')?.takeIf { nip05.contains('@') }
        // A local key prefix must be long enough to identify someone.
        val keyPrefixMatches =
            needle.length >= MIN_IDENTITY_QUERY_LENGTH &&
                keys.any { it.lowercase(Locale.ROOT).startsWith(needle) }
        return PeoplePickerRanking.nameTier(needle, names, listOfNotNull(username))
            ?: when {
                // A confirmed engine match on profile text outranks a local key hit.
                nip05?.contains(needle) == true || engineTextHit -> PeoplePickerRanking.Tier.OtherMatch
                keyLabels.any { it.contains(needle) } || keyPrefixMatches || engineKeyHit ->
                    PeoplePickerRanking.Tier.KeyOnly
                preMatched -> PeoplePickerRanking.Tier.OtherMatch
                else -> null
            }
    }

    /** Merge streamed discovery with known people without losing local chat provenance. */
    fun merge(
        known: List<Candidate>,
        discovered: List<Candidate>,
        activeAccountIdHex: String?,
        excludeAccountIdHexes: Set<String> = emptySet(),
        followedAccountIds: Set<String> = emptySet(),
    ): List<Candidate> {
        val active = activeAccountIdHex?.normalized()
        val excluded = excludeAccountIdHexes.mapTo(HashSet()) { it.normalized() }
        val followed = followedAccountIds.mapTo(HashSet()) { it.normalized() }
        val discoveredById = discovered.associateBy { it.accountIdHex.normalized() }
        val seen = HashSet<String>()
        val mergedKnown =
            known.map { candidate ->
                discoveredById[candidate.accountIdHex.normalized()]?.let { remote ->
                    candidate.copy(
                        searchProfile = remote.searchProfile,
                        searchRadius = remote.searchRadius,
                        searchMatchedField = remote.searchMatchedField,
                        isFollowing = remote.isFollowing,
                    )
                } ?: candidate
            }
        return (mergedKnown + discovered)
            .filter { candidate ->
                val id = candidate.accountIdHex.normalized()
                id.isNotEmpty() && id != active && id !in excluded && seen.add(id)
            }.map { candidate ->
                // Streamed rows carry the searcher's authoritative relationship.
                // The separately loaded follow list only enriches local-only contacts.
                if (candidate.accountIdHex.normalized() in discoveredById ||
                    candidate.isFollowing ||
                    candidate.accountIdHex.normalized() !in followed
                ) {
                    candidate
                } else {
                    candidate.copy(isFollowing = true)
                }
            }.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<Candidate>> { it.value.isFollowing }
                    .thenBy { it.index },
            ).map { it.value }
    }

    /** Enrich known people before filtering so discovery-only matches retain local chat provenance. */
    fun mergeAndBrowse(
        query: String,
        known: List<Candidate>,
        discovered: List<Candidate>,
        activeAccountIdHex: String?,
        excludeAccountIdHexes: Set<String> = emptySet(),
        followedAccountIds: Set<String> = emptySet(),
    ): List<Candidate> =
        browse(
            query = query,
            candidates = merge(known, discovered, activeAccountIdHex, excludeAccountIdHexes, followedAccountIds),
            activeAccountIdHex = activeAccountIdHex,
            excludeAccountIdHexes = excludeAccountIdHexes,
            preMatchedAccountIdHexes = discovered.mapTo(HashSet()) { it.accountIdHex.normalized() },
        )

    /** Maps directory matches using the selected searcher's explicit direct-follow flag. */
    fun discoveredCandidates(results: List<UserDirectorySearchResultFfi>): List<Candidate> =
        sortedUniqueResults(results).map { result ->
            Candidate(
                accountIdHex = result.accountIdHex.normalized(),
                displayName =
                    ProfileSanitizer.displayName(result.profile?.displayName)
                        ?: ProfileSanitizer.displayName(result.profile?.name)
                        ?: IdentityFormatter.short(result.npub),
                npub = result.npub,
                searchProfile = result.profile,
                searchRadius = result.radius,
                searchMatchedField = result.matchedField,
                isFollowing = result.isFollowedBySearcher,
            )
        }

    /** Orders unique current rows by explicit follow status, distance, and match quality. */
    internal fun sortedUniqueResults(results: List<UserDirectorySearchResultFfi>): List<UserDirectorySearchResultFfi> {
        val seen = HashSet<String>()
        return results
            .sortedWith(
                compareByDescending<UserDirectorySearchResultFfi> { it.isFollowedBySearcher }
                    .thenBy { it.radius }
                    .thenByDescending { it.providerRank ?: Double.NEGATIVE_INFINITY }
                    .thenBy { matchQualityRank(it.matchQuality) }
                    .thenBy { matchedFieldRank(it.matchedField) }
                    .thenBy { it.accountIdHex },
            ).filter { seen.add(it.accountIdHex.normalized()) }
    }

    /**
     * Display-name substring matches for [query], excluding [activeAccountIdHex],
     * de-duped by hex (first wins), prefix matches before contained (stable
     * within each). Blank query returns empty. Kept for callers that only want
     * the type-to-search behavior; the browsable picker uses [browse].
     */
    fun filterByDisplayName(
        query: String,
        candidates: List<Candidate>,
        activeAccountIdHex: String?,
    ): List<Candidate> {
        if (query.trim().isEmpty()) return emptyList()
        return browse(query, candidates, activeAccountIdHex)
    }

    private fun matchQualityRank(quality: MatchQualityFfi): Int =
        when (quality) {
            MatchQualityFfi.EXACT -> 0
            MatchQualityFfi.PREFIX -> 1
            MatchQualityFfi.CONTAINS -> 2
        }

    private fun matchedFieldRank(field: MatchedFieldFfi): Int =
        when (field) {
            MatchedFieldFfi.NAME -> 0
            MatchedFieldFfi.NIP05 -> 1
            MatchedFieldFfi.DISPLAY_NAME -> 2
            MatchedFieldFfi.ABOUT -> MATCHED_FIELD_ABOUT_RANK
            MatchedFieldFfi.NPUB -> MATCHED_FIELD_NPUB_RANK
            MatchedFieldFfi.PUBKEY -> MATCHED_FIELD_PUBKEY_RANK
        }

    private fun String.normalized(): String = trim().lowercase(Locale.ROOT)

    private fun folded(value: String): String =
        java.text.Normalizer
            .normalize(value.trim(), java.text.Normalizer.Form.NFD)
            .replace("\\p{M}+".toRegex(), "")
            .lowercase(Locale.ROOT)

    private const val MIN_IDENTITY_QUERY_LENGTH = 4
    private val ENGINE_KEY_FIELDS = setOf(MatchedFieldFfi.NPUB, MatchedFieldFfi.PUBKEY)
    private const val MATCHED_FIELD_ABOUT_RANK = 3
    private const val MATCHED_FIELD_NPUB_RANK = 4
    private const val MATCHED_FIELD_PUBKEY_RANK = 5
}

/**
 * Overlays private, account-scoped nicknames without discarding the public profile aliases used for matching.
 *
 * Applying this after every streamed directory publication prevents a late public-profile row from replacing
 * a newer local label, while [RecipientSearch.browse] can still match the public profile aliases.
 */
fun withLocalRecipientDisplayNames(
    candidates: List<RecipientSearch.Candidate>,
    localNickname: (String) -> String?,
): List<RecipientSearch.Candidate> =
    candidates.map { candidate ->
        val nickname = ProfileSanitizer.displayName(localNickname(candidate.accountIdHex))
        if (nickname == null || nickname == candidate.displayName) {
            candidate
        } else {
            candidate.copy(displayName = nickname)
        }
    }
