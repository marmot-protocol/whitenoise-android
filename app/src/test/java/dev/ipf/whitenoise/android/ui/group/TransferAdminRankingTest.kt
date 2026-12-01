package dev.ipf.whitenoise.android.ui.group

import dev.ipf.whitenoise.android.core.IdentityFormatter
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Transfer admin picker ranks names before key-only matches without widening eligibility (#4480). */
class TransferAdminRankingTest {
    private data class Member(
        val hex: String,
        val name: String,
        val npub: String,
    )

    private val nora = member("aa", "Nora", body = "q")
    private val anna = member("bb", "Anna", body = "p")
    private val bob = member("cc", "Bob", body = "z")

    /** Typing `N` puts Nora, then Anna, then Bob, whose only match is his npub. */
    @Test
    fun namesOutrankRowsThatOnlyMatchTheSharedNpubPrefix() {
        assertEquals(listOf(nora, anna, bob), rank("N", listOf(bob, anna, nora)))
    }

    /** A key-only hit for `no` stays below Nora, and a hex match still finds its member. */
    @Test
    fun keyOnlyMatchesStaySelectableBelowNames() {
        val keyOnly = Member(hex = "d".repeat(64), name = "Zed", npub = "npub1xno" + "z".repeat(55))

        assertEquals(listOf(nora, keyOnly), rank("no", listOf(keyOnly, nora)))
        assertEquals(listOf(keyOnly), rank("DDDD", listOf(keyOnly, nora)))
    }

    /** An exact name beats a prefix, which beats a substring, ignoring case. */
    @Test
    fun exactThenPrefixThenSubstring() {
        val noraLee = member("ee", "Nora Lee", body = "r")
        val annora = member("ff", "Annora", body = "s")

        assertEquals(listOf(nora, noraLee, annora), rank("NORA", listOf(annora, noraLee, nora)))
    }

    /** A short npub shown as the fallback name ranks as a key, below a name substring. */
    @Test
    fun fallbackKeyLabelRanksAsAKey() {
        val unnamed = member("ab", "", body = "n")
        val labelled = unnamed.copy(name = IdentityFormatter.short(unnamed.npub, prefix = 10, suffix = 8))
        val annnie = member("ac", "Annnie", body = "v")

        assertEquals(listOf(annnie, labelled), rank("nnn", listOf(labelled, annnie)))
    }

    /** Ranking only reorders eligible rows: blank keeps them all in order and misses are dropped. */
    @Test
    fun rankingNeverAddsRowsAndBlankKeepsOrder() {
        val eligible = listOf(bob, anna, nora)

        assertEquals(eligible, rank("  ", eligible))
        assertEquals(emptyList<Member>(), rank("quinn", eligible))
        assertEquals(listOf(nora, anna), rank("n", listOf(nora, anna)))
    }

    /** Runs the production ranking over the test members. */
    private fun rank(
        query: String,
        members: List<Member>,
    ): List<Member> =
        rankedTransferAdminCandidates(
            query = query,
            candidates = members,
            displayName = Member::name,
            npub = Member::npub,
            accountIdHex = Member::hex,
        )

    /** Builds an eligible member whose npub body is one repeated character. */
    private fun member(
        hexByte: String,
        name: String,
        body: String,
    ) = Member(hex = hexByte.repeat(32), name = name, npub = "npub1" + body.repeat(58))
}
