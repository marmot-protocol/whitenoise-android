package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Transfer admin picker ranks names before key-only matches without widening eligibility (#4480). */
class TransferAdminRankingTest {
    private val names = HashMap<String, String>()
    private val npubs = HashMap<String, String>()
    private val generatedNames = HashSet<String>()
    private val nora = member("aa", "Nora", body = "q")
    private val anna = member("bb", "Anna", body = "p")
    private val bob = member("cc", "Bob", body = "z")

    /** Typing `N` puts Nora, then Anna, then Bob, whose only match is his npub; `no` finds only Nora. */
    @Test fun namesOutrankRowsThatOnlyMatchTheSharedNpubPrefix() {
        assertEquals(listOf(nora, anna, bob), rank("N", listOf(bob, anna, nora)))
        assertEquals(listOf(nora), rank("no", listOf(bob, anna, nora)))
    }

    /** A key-only hit stays below a name that starts the same way, and a hex match still finds its member. */
    @Test fun keyOnlyMatchesStaySelectableBelowNames() {
        val nyx = member("ab", "Nyx", body = "q")
        val keyOnly = member("dd", "Zed", body = "q", npub = "npub1qny" + "q".repeat(55))
        assertEquals(listOf(nyx, keyOnly), rank("ny", listOf(keyOnly, nyx)))
        assertEquals(listOf(keyOnly), rank("DDDD", listOf(keyOnly, nyx)))
    }

    /** A named member is still searchable by the entire npub or hex, including a pasted, padded key. */
    @Test fun fullPublicKeyMatchesEvenWhenTheTitleContainsOnlyAName() {
        val members = listOf(nora, anna, bob)
        val npub = npubs.getValue(bob.memberIdHex)
        assertEquals(listOf(bob), rank("  ${npub.uppercase()}  ", members))
        assertEquals(listOf(bob), rank(bob.memberIdHex.uppercase(), members))
        assertEquals(emptyList<AppGroupMemberRecordFfi>(), rank(npub, listOf(nora, anna)))
    }

    /** An exact name beats a prefix, which beats a substring, ignoring case. */
    @Test fun exactThenPrefixThenSubstring() {
        val noraLee = member("ee", "Nora Lee", body = "r")
        val annora = member("ff", "Annora", body = "s")
        assertEquals(listOf(nora, noraLee, annora), rank("NORA", listOf(annora, noraLee, nora)))
    }

    /** Accents matter neither in the query nor in the name, and the order by match quality stays (#6200). */
    @Test fun accentsDoNotHideOrDemoteAName() {
        val jose = member("ee", "José", body = "r")
        val josefa = member("ff", "Josefa", body = "s")
        assertEquals(listOf(jose, josefa), rank("jose", listOf(josefa, jose, bob)))
        assertEquals(listOf(jose, josefa), rank("JOSÉ", listOf(josefa, jose, bob)))
    }

    /** A short npub shown as the fallback name ranks as a key, below a name substring. */
    @Test fun fallbackKeyLabelRanksAsAKey() {
        val npub = "npub1" + "n".repeat(58)
        val labelled = member("ac", IdentityFormatter.short(npub, prefix = 10, suffix = 8), body = "n")
        val annnie = member("ae", "Annnie", body = "v")
        assertEquals(listOf(annnie, labelled), rank("nnn", listOf(labelled, annnie)))
    }

    /** A generated label remains searchable but cannot outrank an authored-name substring. */
    @Test fun generatedLabelsDoNotReceiveNamePriority() {
        val generated = member("ad", "Nora", body = "t")
        generatedNames += generated.memberIdHex
        val authored = member("ae", "Annora", body = "v")
        assertEquals(listOf(authored, generated), rank("nora", listOf(generated, authored)))
        generatedNames -= generated.memberIdHex
        assertEquals(listOf(generated, authored), rank("nora", listOf(generated, authored)))
    }

    /** Ranking only reorders eligible rows: blank keeps them all in order and misses are dropped. */
    @Test fun rankingNeverAddsRowsAndBlankKeepsOrder() {
        val eligible = listOf(bob, anna, nora)
        assertEquals(eligible, rank("  ", eligible))
        assertEquals(emptyList<AppGroupMemberRecordFfi>(), rank("quinn", eligible))
        assertEquals(listOf(nora, anna), rank("n", listOf(nora, anna)))
    }

    /** Runs the production ranking with this test's display names and npubs. */
    private fun rank(
        query: String,
        members: List<AppGroupMemberRecordFfi>,
    ): List<AppGroupMemberRecordFfi> =
        rankedTransferAdminCandidates(
            query = query,
            candidates = members,
            displayName = { names.getValue(it.memberIdHex) },
            npub = { npubs.getValue(it) },
            hasRealName = { it !in generatedNames },
        )

    /** Builds an eligible member and records its name and npub, by default one repeated Bech32 character. */
    private fun member(
        hexByte: String,
        name: String,
        body: String,
        npub: String = "npub1" + body.repeat(58),
    ): AppGroupMemberRecordFfi {
        val hex = hexByte.repeat(32)
        names[hex] = name
        npubs[hex] = npub
        return AppGroupMemberRecordFfi(memberIdHex = hex, account = hex, local = false)
    }
}
