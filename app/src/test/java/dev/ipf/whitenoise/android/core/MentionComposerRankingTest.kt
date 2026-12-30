package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Ranking for the composer `@`-mention picker (#4480). Kept beside
 * [MentionComposerTest], which already passes the 600-line topic-file budget.
 */
class MentionComposerRankingTest {
    private val nora = person("aa", "Nora", body = "q")
    private val anna = person("bb", "Anna", body = "p")
    private val bob = person("cc", "Bob", body = "z")

    /** Typing `n` puts the name prefix first, then the substring, then the npub-only row. */
    @Test
    fun namesOutrankRowsThatOnlyMatchTheSharedNpubPrefix() {
        val input = listOf(bob, anna, nora)

        assertEquals(listOf(nora, anna, bob), MentionComposer.filter("N", input))
        assertEquals(listOf(nora, anna, bob), MentionComposer.filter("n", input))
    }

    /** Typing `no` finds only Nora, and a key-only row whose key body starts like a name stays below it. */
    @Test
    fun keyOnlyMatchIsNotPromotedAboveANamePrefix() {
        val nyx = person("ad", "Nyx", body = "q")
        val keyOnly = person("dd", "Zed", body = "q").copy(npub = "npub1ny" + "q".repeat(56))

        assertEquals(listOf(nora), MentionComposer.filter("no", listOf(bob, anna, nora)))
        assertEquals(listOf(nyx, keyOnly), MentionComposer.filter("ny", listOf(keyOnly, nyx)))
        assertEquals(listOf(keyOnly), MentionComposer.filter("nyq", listOf(keyOnly, nyx)))
    }

    /** An exact name beats prefixes, name and username prefixes tie in input order, then substrings follow. */
    @Test
    fun exactNameThenPrefixOrUsernameThenSubstring() {
        val noraLee = person("ee", "Nora Lee", body = "r")
        val viaUsername = person("ff", "Zed", body = "s").copy(nip05 = "nora_z@example.com")
        val substring = person("ab", "Annora", body = "t")

        assertEquals(
            listOf(nora, viaUsername, noraLee, substring),
            MentionComposer.filter("NORA", listOf(substring, viaUsername, noraLee, nora)),
        )
    }

    /** A short npub shown as the fallback label matches as a key, after every name. */
    @Test
    fun fallbackKeyLabelRanksAsAKey() {
        val npub = "npub1" + "n".repeat(58)
        val labelled = person("ac", IdentityFormatter.short(npub, prefix = 10, suffix = 8), body = "n")
        val annnie = person("ae", "Annnie", body = "v")

        assertEquals(listOf(annnie, labelled), MentionComposer.filter("nnn", listOf(labelled, annnie)))
        // A hit on the label's ellipsis still keeps the row, as a key.
        val dotted = annnie.copy(displayName = "A...nnie")
        assertEquals(listOf(dotted, labelled), MentionComposer.filter("...n", listOf(labelled, dotted)))
    }

    /** Generated labels stay selectable below real names, even when their displayed text is identical. */
    @Test
    fun generatedLabelsDoNotReceiveNamePriority() {
        val generated = person("ad", "Nora", body = "t").copy(displayNameIsRealName = false)
        val authored = person("ae", "Annora", body = "v")
        assertEquals(listOf(authored, generated), MentionComposer.filter("nora", listOf(generated, authored)))
        val renamed = generated.copy(displayNameIsRealName = true)
        assertEquals(listOf(renamed, authored), MentionComposer.filter("nora", listOf(renamed, authored)))
    }

    /** Ranking keeps the existing lowercase comparison, so `ipek` finds Ipek but not a dotless `ıpek`. */
    @Test
    fun rankingDoesNotWidenCaseMatching() {
        val ipek = person("a1", "Ipek", body = "w")
        val dotless = person("a2", "\u0131pek", body = "x")

        assertEquals(listOf(ipek), MentionComposer.filter("ipek", listOf(dotless, ipek)))
    }

    /** Accents matter neither in the query nor in the name, and the order by match quality stays (#6200). */
    @Test
    fun accentsDoNotHideOrDemoteAName() {
        val jose = person("a3", "José", body = "w")
        val josefa = person("a4", "Josefa", body = "x")

        assertEquals(listOf(jose, josefa), MentionComposer.filter("jose", listOf(josefa, jose, bob)))
        assertEquals(listOf(jose, josefa), MentionComposer.filter("JOSÉ", listOf(josefa, jose, bob)))
    }

    /** Ties keep the caller's recency order, and a blank query keeps every row in order. */
    @Test
    fun tiesAndBlankQueriesKeepInputOrder() {
        val nina = person("ad", "Nina", body = "u")

        assertEquals(listOf(nina, nora), MentionComposer.filter("n", listOf(nina, nora)))
        assertEquals(listOf(nora, nina), MentionComposer.filter("n", listOf(nora, nina)))
        assertEquals(listOf(bob, anna, nora), MentionComposer.filter("  ", listOf(bob, anna, nora)))
    }

    /** Builds a member whose canonical-length npub body is one repeated character. */
    private fun person(
        hexByte: String,
        name: String,
        body: String,
    ) = MentionComposer.Candidate(
        accountIdHex = hexByte.repeat(32),
        npub = "npub1" + body.repeat(58),
        displayName = name,
    )
}
