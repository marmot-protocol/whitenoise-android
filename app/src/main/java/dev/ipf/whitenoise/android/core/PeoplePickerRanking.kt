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

    private val ELLIPSES = listOf("...", "…")

    /**
     * The strongest name tier for [needle] across [names] and [usernames], or
     * null when none of them match. Comparison ignores case, and callers apply
     * any other folding (such as accents) to every argument before calling.
     *
     * Only a name can be an exact match; an exact username counts as a prefix.
     * Pass `matchUsernameSubstrings = false` for pickers that only accept
     * username prefixes, so ranking never widens their matching rules.
     */
    fun nameTier(
        needle: String,
        names: Collection<String>,
        usernames: Collection<String> = emptyList(),
        matchUsernameSubstrings: Boolean = true,
    ): Tier? {
        if (needle.isEmpty()) return null
        val realNames = names.filter(String::isNotEmpty)
        val realUsernames = usernames.filter(String::isNotEmpty)
        return when {
            realNames.any { it.equals(needle, ignoreCase = true) } -> Tier.ExactName
            realNames.any { it.startsWith(needle, ignoreCase = true) } -> Tier.NamePrefix
            realUsernames.any { it.startsWith(needle, ignoreCase = true) } -> Tier.NamePrefix
            realNames.any { it.contains(needle, ignoreCase = true) } -> Tier.NameSubstring
            matchUsernameSubstrings && realUsernames.any { it.contains(needle, ignoreCase = true) } ->
                Tier.NameSubstring
            else -> null
        }
    }

    /**
     * Whether [label] is one of [keys] or an abbreviation of one (`npub1abc…wxyz`),
     * as pickers display when a person has no published name. Such a label is a
     * key, not a name, so a match on it ranks as [Tier.KeyOnly]. A name that only
     * starts with `npub1` but is not cut from the row's own key stays a name.
     */
    fun isKeyLabel(
        label: String,
        keys: Collection<String>,
    ): Boolean {
        val trimmed = label.trim()
        if (trimmed.isEmpty()) return false
        return keys.any { key ->
            key.isNotEmpty() && (trimmed.equals(key, ignoreCase = true) || abbreviates(trimmed, key))
        }
    }

    /**
     * The rows of [items] that [tierOf] places in a tier, strongest tier first.
     * Rows keep their input order within a tier, so the caller's recency or
     * follow ordering still breaks ties. Rows with a null tier are dropped.
     */
    fun <T> ranked(
        items: List<T>,
        tierOf: (T) -> Tier?,
    ): List<T> {
        val buckets = Array(Tier.entries.size) { ArrayList<T>() }
        for (item in items) {
            val tier = tierOf(item) ?: continue
            buckets[tier.ordinal].add(item)
        }
        return buckets.flatMap { it }
    }

    private fun abbreviates(
        label: String,
        key: String,
    ): Boolean =
        ELLIPSES.any { ellipsis ->
            val at = label.indexOf(ellipsis)
            if (at <= 0) return@any false
            val head = label.substring(0, at)
            val tail = label.substring(at + ellipsis.length)
            tail.isNotEmpty() &&
                head.length + tail.length < key.length &&
                key.startsWith(head, ignoreCase = true) &&
                key.endsWith(tail, ignoreCase = true)
        }
}
