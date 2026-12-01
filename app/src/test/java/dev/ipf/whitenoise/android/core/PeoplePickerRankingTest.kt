package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.core.PeoplePickerRanking.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the shared people-picker tiers that put names before key-only matches (#4480). */
class PeoplePickerRankingTest {
    private val npub = "npub1" + "q".repeat(58)

    /** An equal name is the strongest tier. */
    @Test
    fun exactNameIsTheTopTier() {
        assertEquals(Tier.ExactName, PeoplePickerRanking.nameTier("nora", listOf("nora")))
    }

    /** A name or username that starts with the query ranks as a prefix, and an exact username is only a prefix. */
    @Test
    fun nameAndUsernamePrefixesShareTheSecondTier() {
        assertEquals(Tier.NamePrefix, PeoplePickerRanking.nameTier("no", listOf("nora")))
        assertEquals(Tier.NamePrefix, PeoplePickerRanking.nameTier("no", listOf("zed"), listOf("nora")))
        assertEquals(Tier.NamePrefix, PeoplePickerRanking.nameTier("nora", listOf("zed"), listOf("nora")))
    }

    /** Substrings rank below prefixes, and a picker can opt out of username substrings. */
    @Test
    fun substringsAreTheThirdTierAndUsernameSubstringsCanBeDisabled() {
        assertEquals(Tier.NameSubstring, PeoplePickerRanking.nameTier("n", listOf("anna")))
        assertEquals(Tier.NameSubstring, PeoplePickerRanking.nameTier("nn", listOf("zed"), listOf("anna")))
        assertNull(
            PeoplePickerRanking.nameTier("nn", listOf("zed"), listOf("anna"), matchUsernameSubstrings = false),
        )
    }

    /** Comparison is exact unless the picker already ignored case, so `ipek` never matches a dotless `ıpek`. */
    @Test
    fun comparisonOnlyIgnoresCaseWhenThePickerAlreadyDid() {
        assertNull(PeoplePickerRanking.nameTier("ipek", listOf("\u0131pek")))
        assertNull(PeoplePickerRanking.nameTier("nora", listOf("Nora")))
        assertEquals(Tier.ExactName, PeoplePickerRanking.nameTier("NORA", listOf("Nora"), ignoreCase = true))
    }

    /** The strongest tier across several aliases wins, and blank inputs never match. */
    @Test
    fun strongestAliasWinsAndBlanksNeverMatch() {
        assertEquals(Tier.ExactName, PeoplePickerRanking.nameTier("nora", listOf("annora", "nora")))
        assertNull(PeoplePickerRanking.nameTier("", listOf("nora")))
        assertNull(PeoplePickerRanking.nameTier("n", listOf(""), listOf("")))
    }

    /** A full key or a fallback abbreviation of the row's own key is a key, not a name. */
    @Test
    fun keyFallbackLabelsAreKeys() {
        val hex = "ab".repeat(32)
        assertTrue(PeoplePickerRanking.isKeyLabel(npub, npub, hex))
        assertTrue(PeoplePickerRanking.isKeyLabel(IdentityFormatter.short(npub, prefix = 10, suffix = 8), npub, hex))
        assertTrue(PeoplePickerRanking.isKeyLabel("npub1qqqqq\u2026qqqq", npub, hex))
        assertTrue(PeoplePickerRanking.isKeyLabel(hex.uppercase(), npub, hex))
    }

    /** A name that only looks like a key, a short ellipsized nickname or another key's abbreviation stays a name. */
    @Test
    fun namesThatOnlyLookLikeKeysStayNames() {
        val hex = "ab".repeat(32)
        assertFalse(PeoplePickerRanking.isKeyLabel("npub1 fan club", npub, hex))
        assertFalse(PeoplePickerRanking.isKeyLabel("npub1zzzz...zzzz", npub, hex))
        assertFalse(PeoplePickerRanking.isKeyLabel("n\u2026q", npub, hex))
        assertFalse(PeoplePickerRanking.isKeyLabel("Nora...", npub, hex))
        assertFalse(PeoplePickerRanking.isKeyLabel("", npub, hex))
    }

    /** Rows sort by tier, keep input order within a tier and drop non-matches. */
    @Test
    fun rankedIsAStableBucketSortThatDropsNonMatches() {
        val tiers =
            linkedMapOf(
                "key-1" to Tier.KeyOnly,
                "sub-1" to Tier.NameSubstring,
                "none" to null,
                "other" to Tier.OtherMatch,
                "prefix" to Tier.NamePrefix,
                "sub-2" to Tier.NameSubstring,
                "exact" to Tier.ExactName,
                "key-2" to Tier.KeyOnly,
            )

        assertEquals(
            listOf("exact", "prefix", "sub-1", "sub-2", "other", "key-1", "key-2"),
            PeoplePickerRanking.ranked(tiers.keys.toList()) { tiers[it] },
        )
    }
}
