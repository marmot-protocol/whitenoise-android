package dev.ipf.whitenoise.android.core

/**
 * Shared presentation ranking for the people pickers (composer mentions,
 * recipient browsing and Transfer admin, issue #4480).
 *
 * Every picker still decides which rows match with its own rules. This only
 * orders the rows MDK and the host already supplied, so a name hit is never
 * buried under rows that matched only on a public key. Typing `n` would
 * otherwise match every `npub1…` row.
 */
internal object PeoplePickerRanking {
    /** Match tiers, strongest first. A row's tier is the strongest signal it matched on. */
    enum class Tier {
        /** A name equals the query. */
        ExactName,

        /** A name or username starts with the query. */
        NamePrefix,

        /** A name or username contains the query. */
        NameSubstring,

        /** A directory field the picker cannot inspect locally, such as a profile's about text. */
        OtherMatch,

        /** Only a public key, or a key shown as a fallback label, matched. */
        KeyOnly,
    }

    /**
     * The strongest name tier for [needle] across [names] and [usernames], or
     * null when none of them match. Callers normalize every argument the way
     * their picker already does (lowercase, accent folding) and compare exactly;
     * only a picker that already ignored case passes [ignoreCase], so ranking
     * never widens a picker's matching rules (`ipek` must not match `ıpek`).
     *
     * Only a name can be an exact match; an exact username counts as a prefix.
     * Pass `matchUsernameSubstrings = false` for pickers that only accept
     * username prefixes.
     */
    fun nameTier(
        needle: String,
        names: Collection<String>,
        usernames: Collection<String> = emptyList(),
        matchUsernameSubstrings: Boolean = true,
        ignoreCase: Boolean = false,
    ): Tier? {
        // A non-empty needle can never match an empty name, so blanks need no filtering.
        if (needle.isEmpty()) return null
        return when {
            names.any { it.equals(needle, ignoreCase) } -> Tier.ExactName
            names.any { it.startsWith(needle, ignoreCase) } || usernames.any { it.startsWith(needle, ignoreCase) } ->
                Tier.NamePrefix
            names.any { it.contains(needle, ignoreCase) } ||
                (matchUsernameSubstrings && usernames.any { it.contains(needle, ignoreCase) }) ->
                Tier.NameSubstring
            else -> null
        }
    }

    /**
     * Whether [label] is the row's own key: its [npub] or an abbreviation cut
     * from it (`npub1abc…wxyz`, see [isPublicKeyLabel]), or its [accountIdHex].
     * Pickers show such a label when a person has no published name, so a match
     * on it ranks as [Tier.KeyOnly]. A name that only looks like a key stays a name.
     */
    fun isKeyLabel(
        label: String,
        npub: String,
        accountIdHex: String,
    ): Boolean =
        isPublicKeyLabel(label, npub) ||
            (accountIdHex.isNotEmpty() && label.trim().equals(accountIdHex, ignoreCase = true))

    /**
     * The rows of [items] that [tierOf] places in a tier, strongest tier first.
     * Rows keep their input order within a tier, so the caller's recency or
     * follow ordering still breaks ties. Rows with a null tier are dropped.
     *
     * [isPreferred] rows come before every other row that matched on more than a
     * key. A [Tier.KeyOnly] match stays below all of those, whoever it is.
     */
    fun <T> ranked(
        items: List<T>,
        isPreferred: (T) -> Boolean = { false },
        tierOf: (T) -> Tier?,
    ): List<T> {
        val matched = items.mapNotNull { item -> tierOf(item)?.let { tier -> tier to item } }
        val order =
            compareBy<Pair<Tier, T>>({ it.first == Tier.KeyOnly }, { !isPreferred(it.second) }, { it.first })
        return matched.sortedWith(order).map { it.second }
    }
}
