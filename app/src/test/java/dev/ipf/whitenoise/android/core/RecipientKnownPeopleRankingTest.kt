package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.core.RecipientSearch.Candidate
import org.junit.Assert.assertEquals
import org.junit.Test

/** Ranks people the user knows against strangers whose profiles an earlier directory search left on the device. */
class RecipientKnownPeopleRankingTest {
    private val stranger = person("a", "Ali")
    private val natalie = person("b", "Natalie")

    /** Someone from a chat or a shared group ranks above a stored stranger with an exact name match. */
    @Test fun peopleFromChatsRankAboveStoredStrangers() {
        for (source in listOf(RecipientSearch.Source.InDm, RecipientSearch.Source.InGroups(1))) {
            assertRanked(listOf("Natalie", "Ali"), known = listOf(natalie.copy(source = source)))
        }
    }

    /** Someone the user follows ranks above a stored stranger, even without a shared chat. */
    @Test fun followedPeopleRankAboveStoredStrangers() {
        assertRanked(listOf("Natalie", "Ali"), stored = listOf(stranger, natalie.copy(isFollowing = true)))
    }

    /** A private nickname marks someone the user knows, also when it equals the published name. */
    @Test fun nicknamedPeopleRankAboveStoredStrangers() {
        for (nickname in listOf("Natalie", "My Alison")) {
            val stored =
                withLocalRecipientDisplayNames(listOf(stranger, natalie)) { id ->
                    nickname.takeIf { id == natalie.accountIdHex }
                }
            assertRanked(listOf(nickname, "Ali"), stored = stored)
        }
    }

    /** Known people and strangers each keep the match-quality order among themselves. */
    @Test fun eachGroupKeepsItsMatchOrder() {
        val alina = person("c", "Alina").copy(source = RecipientSearch.Source.InDm)
        val rosalie = person("d", "Rosalie")
        assertRanked(
            listOf("Alina", "Natalie", "Ali", "Rosalie"),
            known = listOf(natalie.copy(source = RecipientSearch.Source.InDm), alina),
            stored = listOf(rosalie, stranger),
        )
    }

    /** A chance match on a known person's key stays below every name match, and above a stranger's key match. */
    @Test fun keyOnlyMatchesStayLast() {
        val query = "dada"
        val strangerKey = Candidate(query + "1".repeat(60), "Quinn", "npub1quinn")
        val knownKey = Candidate(query + "2".repeat(60), "Zed", "npub1zed", isFollowing = true)
        val named = person("e", "Dada")
        val ranked = RecipientSearch.browse(query, listOf(strangerKey, knownKey, named), activeAccountIdHex = null)
        assertEquals(listOf("Dada", "Zed", "Quinn"), ranked.map { it.displayName })
    }

    /** While a lookup is open its people stay last, so following one of them does not move any row. */
    @Test fun followedDirectoryPersonStaysLastDuringTheLookup() {
        val fromDirectory = person("c", "Alina").copy(isFollowing = true, isDirectoryOnly = true)
        assertRanked(listOf("Ali", "Alina"), stored = listOf(fromDirectory, stranger))
    }

    /** Checks that a picker lists [expected] for `ali`, given people from chats and profiles stored on the device. */
    private fun assertRanked(
        expected: List<String>,
        known: List<Candidate> = emptyList(),
        stored: List<Candidate> = listOf(stranger),
    ) {
        val ranked = RecipientSearch.mergeAndBrowse("ali", known, stored, activeAccountIdHex = null)
        assertEquals(expected, ranked.map { it.displayName })
    }

    /** A person whose account ID repeats [digit]. */
    private fun person(
        digit: String,
        name: String,
    ) = Candidate(digit.repeat(64), name, "npub1$digit")
}
