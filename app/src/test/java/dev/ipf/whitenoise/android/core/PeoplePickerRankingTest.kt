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

    /** An equal name is the strongest tier, ignoring case. */
    @Test
    fun exactNameIsTheTopTier() {
        assertEquals(Tier.ExactName, PeoplePickerRanking.nameTier("nora", listOf("Nora")))
    }

    /** A name or username that starts with the query ranks as a prefix, and an exact username is only a prefix. */
    @Test
    fun nameAndUsernamePrefixesShareTheSecondTier() {
        assertEquals(Tier.NamePrefix, PeoplePickerRanking.nameTier("no", listOf("Nora")))
        assertEquals(Tier.NamePrefix, PeoplePickerRanking.nameTier("no", listOf("Zed"), listOf("nora")))
        assertEquals(Tier.NamePrefix, PeoplePickerRanking.nameTier("nora", listOf("Zed"), listOf("nora")))
    }

    /** Substrings rank below prefixes, and a picker can opt out of username substrings. */
    @Test
    fun substringsAreTheThirdTierAndUsernameSubstringsCanBeDisabled() {
        assertEquals(Tier.NameSubstring, PeoplePickerRanking.nameTier("n", listOf("Anna")))
        assertEquals(Tier.NameSubstring, PeoplePickerRanking.nameTier("nn", listOf("Zed"), listOf("anna")))
        assertNull(
            PeoplePickerRanking.nameTier("nn", listOf("Zed"), listOf("anna"), matchUsernameSubstrings = false),
        )
    }

    /** The strongest tier across several aliases wins, and blank inputs never match. */
    @Test
    fun strongestAliasWinsAndBlanksNeverMatch() {
        assertEquals(Tier.ExactName, PeoplePickerRanking.nameTier("nora", listOf("Annora", "nora")))
        assertNull(PeoplePickerRanking.nameTier("", listOf("Nora")))
        assertNull(PeoplePickerRanking.nameTier("n", listOf(""), listOf("")))
    }

    /** A full key or a fallback abbreviation of the row's own key is a key, not a name. */
    @Test
    fun keyFallbackLabelsAreKeys() {
        val keys = listOf(npub, "ab".repeat(32))
        assertTrue(PeoplePickerRanking.isKeyLabel(npub.uppercase(), keys))
        assertTrue(PeoplePickerRanking.isKeyLabel(IdentityFormatter.short(npub, prefix = 10, suffix = 8), keys))
        assertTrue(PeoplePickerRanking.isKeyLabel("npub1qqqqq…qqqq", keys))
        assertTrue(PeoplePickerRanking.isKeyLabel("ab".repeat(32), keys))
    }

    /** A name that merely looks like a key, or abbreviates another key, stays a name. */
    @Test
    fun namesThatOnlyLookLikeKeysStayNames() {
        val keys = listOf(npub)
        assertFalse(PeoplePickerRanking.isKeyLabel("npub1 fan club", keys))
        assertFalse(PeoplePickerRanking.isKeyLabel("npub1zzzz...zzzz", keys))
        assertFalse(PeoplePickerRanking.isKeyLabel("Nora...", keys))
        assertFalse(PeoplePickerRanking.isKeyLabel("", keys))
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
