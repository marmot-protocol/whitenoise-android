package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MatchQualityFfi
import dev.ipf.marmotkit.MatchedFieldFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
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
        /** False for a generated display label; published aliases still receive name tiers. */
        val displayNameIsRealName: Boolean = true,
        /** True for someone a requested directory search added, who lists below everyone already shown. */
        val isDirectoryOnly: Boolean = false,
        /** True when the active account gave this person a private nickname. */
        val hasNickname: Boolean = false,
        /** True when the user looked this person up in the directory or by their key, known before or not. */
        val isLookedUp: Boolean = false,
        /** Local published picture from this visit's chat suggestions. */
        val localChatAvatarUrl: String? = null,
        /** The local profile a directory result was selected against. */
        internal val cachedProfileAtSelection: UserProfileMetadataFfi? = null,
        /** The saved fingerprint of that profile after selection is restored. */
        internal val savedSelectionProfile: String? = null,
        /** This label came from a live notification and should not be saved as a profile name. */
        internal val displayNameIsNotificationHint: Boolean = false,
    ) {
        /** A directory selection has not yet had a local profile to compare with later reads. */
        internal val awaitsSelectionProfile: Boolean
            get() = searchProfile != null && cachedProfileAtSelection == null && savedSelectionProfile == null

        /** A first read with no public claims establishes what to compare before replacing the captured name. */
        internal fun keepsCapturedName(profile: UserProfileMetadataFfi?): Boolean =
            profile == null ||
                profile == cachedProfileAtSelection ||
                (savedSelectionProfile != null && savedSelectionProfile == profile.selectionFingerprint()) ||
                (
                    awaitsSelectionProfile &&
                        profile.name.isNullOrBlank() &&
                        profile.displayName.isNullOrBlank() &&
                        profile.nip05.isNullOrBlank()
                )

        /**
         * Someone the user has a chat or group with, follows or nicknamed. MDK keeps the profiles a directory
         * search finds, so being on this device does not by itself mean the user knows the person.
         */
        internal val isKnownPerson: Boolean get() = source != null || isFollowing || hasNickname

        @Volatile
        @Transient
        private var cachedSearchIndex: CandidateSearchIndex? = null

        /** Lazily computes and caches folded search tokens for this immutable recipient candidate. */
        internal fun searchIndex(): CandidateSearchIndex {
            cachedSearchIndex?.let { return it }
            val normalizedHex = accountIdHex.normalized()
            val lowerNpub = npub.lowercase(Locale.ROOT)
            val keyLabels = ArrayList<String>(1)
            val names = ArrayList<String>(3)

            fun addLabel(raw: String?) {
                if (raw == null) return
                val f = folded(raw)
                if (PeoplePickerRanking.isKeyLabel(f, npub, accountIdHex)) {
                    keyLabels.add(f)
                } else {
                    names.add(f)
                }
            }
            if (displayNameIsRealName || PeoplePickerRanking.isKeyLabel(displayName, npub, accountIdHex)) {
                addLabel(displayName)
            }
            addLabel(searchProfile?.displayName)
            addLabel(searchProfile?.name)
            val nip05 = searchProfile?.nip05?.let(::folded)
            val username = nip05?.substringBefore('@')?.takeIf { '@' in nip05 }
            val usernames = if (username != null) listOf(username) else emptyList()
            return CandidateSearchIndex(
                normalizedAccountIdHex = normalizedHex,
                lowerNpub = lowerNpub,
                keyLabels = keyLabels,
                names = names,
                nip05 = nip05,
                usernames = usernames,
            ).also { cachedSearchIndex = it }
        }
    }

    internal class CandidateSearchIndex(
        val normalizedAccountIdHex: String,
        val lowerNpub: String,
        val keyLabels: List<String>,
        val names: List<String>,
        val nip05: String?,
        val usernames: List<String>,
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
     *   People the user knows come before everyone else, except that a key-only
     *   match never passes a name match.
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
        val active = activeAccountIdHex?.normalized()
        val excluded = excludeAccountIdHexes.normalizedSet()
        val preMatched = preMatchedAccountIdHexes.normalizedSet()
        val seen = HashSet<String>(candidates.size * 2)
        val eligible = ArrayList<Candidate>(candidates.size)
        for (candidate in candidates) {
            val hex = candidate.searchIndex().normalizedAccountIdHex
            val eligibleAccount = hex.isNotEmpty() && hex != active && hex !in excluded
            if (eligibleAccount && seen.add(hex)) {
                eligible.add(candidate)
            }
        }
        if (needle.isEmpty()) return eligible
        return PeoplePickerRanking.ranked(eligible, isPreferred = { it.isKnownPerson }) { candidate ->
            val index = candidate.searchIndex()
            matchTier(candidate, index, needle, preMatched.isNotEmpty() && index.normalizedAccountIdHex in preMatched)
        }
    }

    /**
     * The ranking tier [candidate] reaches for the folded [needle], or null when
     * no supported field matches. A key shown as the fallback label matches as a
     * key and a NIP-05 local part counts as a username. An engine match on profile
     * text ranks as another match and one on a key field as a key; any other engine
     * match ranks as another match only when no local key signal applies, so a name
     * field whose value is the person's own key still ranks as a key. Generated labels rank below names.
     */
    private fun matchTier(
        candidate: Candidate,
        index: CandidateSearchIndex,
        needle: String,
        preMatched: Boolean,
    ): PeoplePickerRanking.Tier? {
        // Trust the engine's field only where Android cannot judge the match itself: profile text it
        // cannot read, and interior key substrings. Names and NIP-05 are judged by the checks below.
        val engineField = candidate.searchMatchedField?.takeIf { preMatched }
        val engineTextHit = engineField == MatchedFieldFfi.ABOUT
        val engineKeyHit = engineField in ENGINE_KEY_FIELDS
        val nameTier = PeoplePickerRanking.nameTier(needle, index.names, index.usernames)
        return when {
            nameTier != null -> nameTier
            index.nip05?.contains(needle) == true || engineTextHit -> PeoplePickerRanking.Tier.OtherMatch
            !candidate.displayNameIsRealName &&
                folded(candidate.displayName).contains(needle) &&
                !PeoplePickerRanking.isKeyLabel(candidate.displayName, candidate.npub, candidate.accountIdHex) ->
                PeoplePickerRanking.Tier.OtherMatch
            matchesKeySignal(index, needle, engineKeyHit) -> PeoplePickerRanking.Tier.KeyOnly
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
                    val adoptRemoteName =
                        !candidate.displayNameIsRealName &&
                            remote.displayNameIsRealName &&
                            remote.displayName.isNotBlank()
                    candidate.copy(
                        displayName = if (adoptRemoteName) remote.displayName else candidate.displayName,
                        displayNameIsRealName = candidate.displayNameIsRealName || adoptRemoteName,
                        displayNameIsNotificationHint =
                            if (adoptRemoteName) {
                                remote.displayNameIsNotificationHint
                            } else {
                                candidate.displayNameIsNotificationHint
                            },
                        searchProfile = remote.searchProfile,
                        searchRadius = remote.searchRadius,
                        searchMatchedField = remote.searchMatchedField,
                        isFollowing = remote.isFollowing,
                        isLookedUp = remote.isLookedUp,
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

    /**
     * Enrich known people before filtering so discovery-only matches retain local chat provenance. People only
     * the public directory returned follow everyone else, so a requested lookup never pushes a known row down.
     */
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
        ).sortedBy { it.isDirectoryOnly }

    /** Maps directory matches using the selected searcher's explicit direct-follow flag. */
    fun discoveredCandidates(results: List<UserDirectorySearchResultFfi>): List<Candidate> =
        sortedUniqueResults(results).map { result ->
            val publishedName =
                ProfileSanitizer.displayName(result.profile?.displayName)
                    ?: ProfileSanitizer.displayName(result.profile?.name)
            Candidate(
                accountIdHex = result.accountIdHex.normalized(),
                displayName = publishedName ?: IdentityFormatter.short(result.npub),
                npub = result.npub,
                searchProfile = result.profile,
                searchRadius = result.radius,
                searchMatchedField = result.matchedField,
                isFollowing = result.isFollowedBySearcher,
                displayNameIsRealName =
                    publishedName != null &&
                        !PeoplePickerRanking.isKeyLabel(publishedName, result.npub, result.accountIdHex),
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

    private fun folded(value: String): String {
        val trimmed = value.trim()
        if (isAsciiText(trimmed)) return trimmed.lowercase(Locale.ROOT)
        return COMBINING_MARKS
            .replace(java.text.Normalizer.normalize(trimmed, java.text.Normalizer.Form.NFD), "")
            .lowercase(Locale.ROOT)
    }

    private val COMBINING_MARKS = Regex("\\p{M}+")
    internal const val MIN_IDENTITY_QUERY_LENGTH = 4
    private val ENGINE_KEY_FIELDS = setOf(MatchedFieldFfi.NPUB, MatchedFieldFfi.PUBKEY)
    private const val MATCHED_FIELD_ABOUT_RANK = 3
    private const val MATCHED_FIELD_NPUB_RANK = 4
    private const val MATCHED_FIELD_PUBKEY_RANK = 5
}

private const val ASCII_UPPER_BOUND = 0x80

/** The set trimmed and lowercased with the root locale. */
private fun Set<String>.normalizedSet(): Set<String> =
    if (isEmpty()) {
        emptySet()
    } else {
        mapTo(HashSet(size * 2)) { it.trim().lowercase(Locale.ROOT) }
    }

/** Whether every character in [value] is ASCII. */
private fun isAsciiText(value: String): Boolean = value.all { it.code < ASCII_UPPER_BOUND }

private fun matchesKeySignal(
    index: RecipientSearch.CandidateSearchIndex,
    needle: String,
    engineKeyHit: Boolean,
): Boolean {
    val keyPrefixMatches =
        needle.length >= RecipientSearch.MIN_IDENTITY_QUERY_LENGTH &&
            (index.lowerNpub.startsWith(needle) || index.normalizedAccountIdHex.startsWith(needle))
    return index.keyLabels.any { it.contains(needle) } || keyPrefixMatches || engineKeyHit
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
        if (nickname == null) {
            candidate
        } else {
            candidate.copy(
                displayName = nickname,
                displayNameIsRealName = true,
                hasNickname = true,
                displayNameIsNotificationHint = false,
            )
        }
    }

/** Identifies the local profile observed at selection without saving its contents. */
internal fun UserProfileMetadataFfi.selectionFingerprint(): String {
    val fields = listOf(name, displayName, about, picture, banner, nip05, lud16)
    val encoded =
        buildString {
            for (field in fields) {
                append(field?.length ?: -1)
                append(':')
                if (field != null) append(field)
            }
        }
    return sha256(encoded.encodeToByteArray()).toHex()
}
