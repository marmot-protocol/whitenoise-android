package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MatchQualityFfi
import dev.ipf.marmotkit.MatchedFieldFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientSearchTest {
    private fun candidate(
        hex: String,
        name: String,
        npub: String = "npub1$hex",
    ) = Candidate(accountIdHex = hex, displayName = name, npub = npub)

    @Test
    fun matchesDisplayNameCaseInsensitivelyAndTrimmed() {
        val candidates =
            listOf(
                candidate("a".repeat(64), "Alice"),
                candidate("b".repeat(64), "Bob"),
            )
        val matches =
            RecipientSearch.filterByDisplayName(
                query = "  ALI  ",
                candidates = candidates,
                activeAccountIdHex = null,
            )
        assertEquals(listOf("a".repeat(64)), matches.map { it.accountIdHex })
    }

    @Test
    fun matchesSubstringNotJustPrefix() {
        val candidates = listOf(candidate("a".repeat(64), "The Alice Account"))
        val matches =
            RecipientSearch.filterByDisplayName(
                query = "alice",
                candidates = candidates,
                activeAccountIdHex = null,
            )
        assertEquals(listOf("a".repeat(64)), matches.map { it.accountIdHex })
    }

    @Test
    fun ordersPrefixMatchesBeforeContainedMatches() {
        val containedHex = "c".repeat(64)
        val prefixHex = "a".repeat(64)
        // Contained match is listed FIRST in the input; the result must still
        // float the prefix match to the top.
        val candidates =
            listOf(
                candidate(containedHex, "My Alice Friend"),
                candidate(prefixHex, "Alice Smith"),
            )
        val matches =
            RecipientSearch.filterByDisplayName(
                query = "alice",
                candidates = candidates,
                activeAccountIdHex = null,
            )
        assertEquals(listOf(prefixHex, containedHex), matches.map { it.accountIdHex })
    }

    @Test
    fun deDupesByAccountHexKeepingFirst() {
        val hex = "a".repeat(64)
        val candidates =
            listOf(
                candidate(hex, "Alice"),
                candidate(hex.uppercase(), "Alice Duplicate"),
            )
        val matches =
            RecipientSearch.filterByDisplayName(
                query = "alice",
                candidates = candidates,
                activeAccountIdHex = null,
            )
        assertEquals(1, matches.size)
        assertEquals("Alice", matches.single().displayName)
    }

    @Test
    fun excludesActiveAccount() {
        val activeHex = "a".repeat(64)
        val candidates =
            listOf(
                candidate(activeHex, "Alice"),
                candidate("b".repeat(64), "Alicia"),
            )
        val matches =
            RecipientSearch.filterByDisplayName(
                query = "ali",
                candidates = candidates,
                // Active account passed in upper-case to prove the exclusion is
                // case-insensitive.
                activeAccountIdHex = activeHex.uppercase(),
            )
        assertEquals(listOf("b".repeat(64)), matches.map { it.accountIdHex })
    }

    @Test
    fun blankQueryReturnsEmpty() {
        val candidates = listOf(candidate("a".repeat(64), "Alice"))
        assertTrue(
            RecipientSearch
                .filterByDisplayName("   ", candidates, activeAccountIdHex = null)
                .isEmpty(),
        )
    }

    @Test
    fun browseWithBlankQueryReturnsAllCandidatesInInputOrder() {
        // The caller pre-sorts by recency, so browse must preserve input order
        // rather than re-sorting alphabetically.
        val candidates =
            listOf(
                candidate("b".repeat(64), "Zoe"),
                candidate("a".repeat(64), "Alice"),
                candidate("c".repeat(64), "Mallory"),
            )
        val browsed = RecipientSearch.browse("  ", candidates, activeAccountIdHex = null)
        assertEquals(
            listOf("b".repeat(64), "a".repeat(64), "c".repeat(64)),
            browsed.map { it.accountIdHex },
        )
    }

    @Test
    fun browseWithBlankQueryDeDupesAndExcludesActiveAccount() {
        val activeHex = "a".repeat(64)
        val dupHex = "b".repeat(64)
        val candidates =
            listOf(
                candidate(activeHex, "Me"),
                candidate(dupHex, "Bob"),
                candidate(dupHex.uppercase(), "Bob Again"),
            )
        val browsed =
            RecipientSearch.browse("", candidates, activeAccountIdHex = activeHex.uppercase())
        assertEquals(1, browsed.size)
        assertEquals("Bob", browsed.single().displayName)
    }

    @Test
    fun browseExcludesListedAccounts() {
        val excludedHex = "b".repeat(64)
        val candidates =
            listOf(
                candidate("a".repeat(64), "Alice"),
                candidate(excludedHex, "Bob"),
            )
        val browsed =
            RecipientSearch.browse(
                query = "",
                candidates = candidates,
                activeAccountIdHex = null,
                // Excluded set passed upper-case to prove the match is
                // case-insensitive, mirroring the active-account exclusion.
                excludeAccountIdHexes = setOf(excludedHex.uppercase()),
            )
        assertEquals(listOf("a".repeat(64)), browsed.map { it.accountIdHex })
    }

    @Test
    fun browseWithQueryFiltersInPlacePrefixFirst() {
        val containedHex = "c".repeat(64)
        val prefixHex = "a".repeat(64)
        val candidates =
            listOf(
                candidate(containedHex, "My Alice Friend"),
                candidate(prefixHex, "Alice Smith"),
                candidate("b".repeat(64), "Bob"),
            )
        val browsed = RecipientSearch.browse("alice", candidates, activeAccountIdHex = null)
        assertEquals(listOf(prefixHex, containedHex), browsed.map { it.accountIdHex })
    }

    @Test
    fun browseMatchesDiscoveryProfileNip05AndDiacritics() {
        val hex = "d".repeat(64)
        val discovered =
            candidate(hex, "Fallback").copy(
                searchProfile = profile(displayName = "Jäck", nip05 = "jack@example.com"),
            )

        assertEquals(
            listOf(hex),
            RecipientSearch.browse("jack", listOf(discovered), null).map { it.accountIdHex },
        )
        assertEquals(
            listOf(hex),
            RecipientSearch.browse("example.com", listOf(discovered), null).map { it.accountIdHex },
        )
    }

    @Test
    fun mergePreservesKnownChatProvenanceAndRanksFollowedFirst() {
        val alice = "a".repeat(64)
        val bob = "b".repeat(64)
        val knownAlice =
            candidate(alice, "Alice").copy(
                source = RecipientSearch.Source.InDm,
                existingDmGroupIdHex = "dm-alice",
            )
        val discoveredAlice = candidate(alice.uppercase(), "Alice Remote").copy(searchRadius = 1u)
        val followedBob = candidate(bob, "Bob").copy(searchRadius = 2u, isFollowing = true)

        val merged = RecipientSearch.merge(listOf(knownAlice), listOf(discoveredAlice, followedBob), null)

        assertEquals(listOf(bob, alice), merged.map { it.accountIdHex.lowercase() })
        assertEquals("dm-alice", merged.last().existingDmGroupIdHex)
        assertEquals(1u.toUByte(), merged.last().searchRadius)
    }

    @Test
    fun discoveryOnlyNameMatchKeepsKnownDmProvenance() {
        val hex = "a".repeat(64)
        val known =
            candidate(hex, "Alice").copy(
                source = RecipientSearch.Source.InDm,
                existingDmGroupIdHex = "dm-alice",
            )
        val discovered =
            candidate(hex, "Jack").copy(
                searchProfile = profile(displayName = "Jack"),
            )

        val match =
            RecipientSearch
                .mergeAndBrowse("jack", listOf(known), listOf(discovered), activeAccountIdHex = null)
                .single()

        assertEquals(RecipientSearch.Source.InDm, match.source)
        assertEquals("dm-alice", match.existingDmGroupIdHex)
        assertEquals("Jack", match.searchProfile?.displayName)
    }

    /** Streamed real names replace generated titles while preserving nicknames and chat provenance. */
    @Test
    fun mergeAdoptsStreamedRealNameForGeneratedContactWhilePreservingNicknamesAndProvenance() {
        val unnamedHex = "a".repeat(64)
        val nicknamedHex = "b".repeat(64)
        val fallbackHex = "c".repeat(64)
        val known =
            listOf(
                candidate(unnamedHex, "Quiet Otter").copy(
                    source = RecipientSearch.Source.InDm,
                    existingDmGroupIdHex = "dm-unnamed",
                    displayNameIsRealName = false,
                ),
                candidate(nicknamedHex, "Local Nickname").copy(
                    source = RecipientSearch.Source.InGroups(2),
                    displayNameIsRealName = true,
                ),
                candidate(fallbackHex, "Calm Finch").copy(
                    source = RecipientSearch.Source.InDm,
                    existingDmGroupIdHex = "dm-fallback",
                    displayNameIsRealName = false,
                ),
            )
        val discovered =
            RecipientSearch.discoveredCandidates(
                listOf(
                    searchResult(
                        unnamedHex,
                        radius = 1u,
                        quality = MatchQualityFfi.EXACT,
                        profile = profile(displayName = "Alice"),
                    ),
                    searchResult(
                        nicknamedHex,
                        radius = 1u,
                        quality = MatchQualityFfi.EXACT,
                        profile = profile(displayName = "Bob Public"),
                    ),
                    searchResult(
                        fallbackHex,
                        radius = 1u,
                        quality = MatchQualityFfi.EXACT,
                        profile = null,
                    ),
                ),
            )

        val merged = RecipientSearch.merge(known, discovered, activeAccountIdHex = null).associateBy { it.accountIdHex }

        val unnamedMerged = merged.getValue(unnamedHex)
        assertEquals("Alice", unnamedMerged.displayName)
        assertTrue(unnamedMerged.displayNameIsRealName)
        assertEquals(RecipientSearch.Source.InDm, unnamedMerged.source)
        assertEquals("dm-unnamed", unnamedMerged.existingDmGroupIdHex)

        val nicknamedMerged = merged.getValue(nicknamedHex)
        assertEquals("Local Nickname", nicknamedMerged.displayName)
        assertTrue(nicknamedMerged.displayNameIsRealName)
        assertEquals(RecipientSearch.Source.InGroups(2), nicknamedMerged.source)

        val fallbackMerged = merged.getValue(fallbackHex)
        assertEquals("Calm Finch", fallbackMerged.displayName)
        assertFalse(fallbackMerged.displayNameIsRealName)
        assertEquals(RecipientSearch.Source.InDm, fallbackMerged.source)
        assertEquals("dm-fallback", fallbackMerged.existingDmGroupIdHex)
    }

    /** A private nickname owns presentation while both public names remain searchable aliases. */
    @Test
    fun localNicknameOverridesDirectoryLabelWithoutHidingPublicAliases() {
        val hex = "a".repeat(64)
        val directory =
            candidate(hex, "Public Display").copy(
                searchProfile = profile(displayName = "Public Display", name = "Public Name"),
            )
        val local = withLocalRecipientDisplayNames(listOf(directory)) { "My Friend" }.single()

        assertEquals("My Friend", local.displayName)
        assertEquals("My Friend", RecipientSearch.browse("friend", listOf(local), null).single().displayName)
        assertEquals("My Friend", RecipientSearch.browse("public display", listOf(local), null).single().displayName)
        assertEquals("My Friend", RecipientSearch.browse("public name", listOf(local), null).single().displayName)
    }

    /** Removing a nickname restores the directory label, and another account's nickname is never inferred. */
    @Test
    fun missingAccountScopedNicknamePreservesDirectoryLabel() {
        val directory = candidate("b".repeat(64), "Public Bob")

        assertEquals(
            "Public Bob",
            withLocalRecipientDisplayNames(listOf(directory)) { null }.single().displayName,
        )
    }

    @Test
    fun engineMatchOnAFieldTheLocalFilterCannotSeeIsKept() {
        // The engine matched this person on their `about` text. Nothing in the
        // name/nip05 the client can read contains the needle.
        val hex = "d".repeat(64)
        val discovered =
            candidate(hex, "Zed").copy(
                searchProfile = profile(displayName = "Zed"),
            )

        val matches =
            RecipientSearch.mergeAndBrowse(
                query = "photographer",
                known = emptyList(),
                discovered = listOf(discovered),
                activeAccountIdHex = null,
            )

        assertEquals(listOf(hex), matches.map { it.accountIdHex })
    }

    @Test
    fun engineMatchWithNoPublishedProfileIsKept() {
        val hex = "e".repeat(64)
        // discoveredCandidates falls back to the short npub when there is no
        // kind:0, and a short npub can never contain a name needle.
        val discovered =
            RecipientSearch.discoveredCandidates(
                results = listOf(searchResult(hex, radius = 1u, quality = MatchQualityFfi.EXACT, profile = null)),
            )

        val matches =
            RecipientSearch.mergeAndBrowse(
                query = "alice",
                known = emptyList(),
                discovered = discovered,
                activeAccountIdHex = null,
            )

        assertEquals(listOf(hex), matches.map { it.accountIdHex })
    }

    @Test
    fun nameMatchesStillOutrankEngineOnlyMatches() {
        val named = "a".repeat(64)
        val engineOnly = "b".repeat(64)
        val matches =
            RecipientSearch.mergeAndBrowse(
                query = "alice",
                known = listOf(candidate(named, "Alice Smith")),
                discovered = listOf(candidate(engineOnly, "Zed").copy(searchProfile = profile("Zed"))),
                activeAccountIdHex = null,
            )

        assertEquals(listOf(named, engineOnly), matches.map { it.accountIdHex })
    }

    @Test
    fun followedLocalContactIsFlaggedAndRanksAboveFollowedRemotes() {
        val localFollowed = "a".repeat(64)
        val remoteFollowed = "b".repeat(64)
        val known =
            listOf(
                candidate("c".repeat(64), "Alan"),
                candidate(localFollowed, "Alice").copy(source = RecipientSearch.Source.InDm),
            )
        val discovered = candidate(remoteFollowed, "Alicia").copy(isFollowing = true)

        val matches =
            RecipientSearch.mergeAndBrowse(
                query = "al",
                known = known,
                discovered = listOf(discovered),
                activeAccountIdHex = null,
                // Upper-case to prove the comparison normalizes both sides.
                followedAccountIds = setOf(localFollowed.uppercase(), remoteFollowed.uppercase()),
            )

        assertEquals(
            listOf(localFollowed, remoteFollowed, "c".repeat(64)),
            matches.map { it.accountIdHex },
        )
        assertTrue(matches.first().isFollowing)
        assertEquals(RecipientSearch.Source.InDm, matches.first().source)
    }

    /** The stream identifies follows even when a separate accountFollows read was unavailable. */
    @Test
    fun explicitDiscoveryFollowFlagWorksWithoutSeparateFollowList() {
        val bob = "b".repeat(64)
        val candidates =
            RecipientSearch.discoveredCandidates(
                results = listOf(searchResult(bob, radius = 255u, quality = MatchQualityFfi.EXACT, followed = true)),
            )

        assertTrue(candidates.single().isFollowing)
    }

    /** Explicit follows outrank closer non-follows while duplicate input retains its best match. */
    @Test
    fun discoveryResultsDeduplicateBestRadiusAndPrioritizeFollows() {
        val alice = "a".repeat(64)
        val bob = "b".repeat(64)
        val candidates =
            RecipientSearch.discoveredCandidates(
                results =
                    listOf(
                        searchResult(alice, radius = 2u, quality = MatchQualityFfi.PREFIX),
                        searchResult(alice.uppercase(), radius = 1u, quality = MatchQualityFfi.EXACT),
                        searchResult(bob, radius = 2u, quality = MatchQualityFfi.CONTAINS, followed = true),
                    ),
            )

        assertEquals(listOf(bob, alice), candidates.map { it.accountIdHex })
        assertEquals(1u.toUByte(), candidates.last().searchRadius)
        assertTrue(candidates.first().isFollowing)
    }

    /** Shared-group radius one is not proof of a direct follow. */
    @Test
    fun radiusOneDoesNotImplyFollowed() {
        val result = searchResult("a".repeat(64), radius = 1u, quality = MatchQualityFfi.EXACT)
        assertFalse(RecipientSearch.discoveredCandidates(listOf(result)).single().isFollowing)
    }

    /** A streamed relationship correction wins over the earlier local follow-list snapshot. */
    @Test
    fun streamedUnfollowOverridesStaleLocalFollowList() {
        val alice = "a".repeat(64)
        val discovered =
            RecipientSearch.discoveredCandidates(
                listOf(searchResult(alice.uppercase(), radius = 1u, quality = MatchQualityFfi.EXACT)),
            )
        val merged =
            RecipientSearch.merge(
                known = listOf(candidate(alice, "Alice").copy(isFollowing = true)),
                discovered = discovered,
                activeAccountIdHex = null,
                followedAccountIds = setOf(alice),
            )
        assertFalse(merged.single().isFollowing)
    }

    /** Typing `N` ranks Nora before Anna and leaves out Bob, whose key is too short a match locally. */
    @Test
    fun browseRanksNamesAndKeepsShortKeyQueriesOut() {
        val bob = candidate("c".repeat(64), "Bob")
        val anna = candidate("b".repeat(64), "Anna")
        val nora = candidate("a".repeat(64), "Nora")

        assertEquals(listOf(nora, anna), RecipientSearch.browse("N", listOf(bob, anna, nora), null))
    }

    /** An exact accent-folded name leads, prefixes tie in input order, then substrings and other matches. */
    @Test
    fun browseRanksExactThenPrefixOrUsernameThenSubstringThenOther() {
        val noraLee = candidate("a".repeat(64), "Nora Lee")
        val exact = candidate("b".repeat(64), "Nóra")
        val substring = candidate("c".repeat(64), "Annora")
        val viaUsername =
            candidate("d".repeat(64), "Zed").copy(searchProfile = profile("Zed", nip05 = "nora_z@example.com"))
        val viaDomain =
            candidate("e".repeat(64), "Yan").copy(searchProfile = profile("Yan", nip05 = "yan@nora.example"))

        assertEquals(
            listOf(exact, viaUsername, noraLee, substring, viaDomain),
            RecipientSearch.browse("NORA", listOf(viaDomain, substring, viaUsername, noraLee, exact), null),
        )
    }

    /** A public profile alias counts as a name, so its exact match beats a shown-name prefix. */
    @Test
    fun browseRanksPublicAliasesAsNames() {
        val aliasExact = candidate("a".repeat(64), "My Friend").copy(searchProfile = profile("Zed", name = "Nora"))
        val noraLee = candidate("b".repeat(64), "Nora Lee")

        assertEquals(listOf(aliasExact, noraLee), RecipientSearch.browse("nora", listOf(noraLee, aliasExact), null))
    }

    /** Keys and generated fallback labels remain below authored-name substrings; nicknames restore name priority. */
    @Test
    fun browseRanksKeyPrefixAndFallbackLabelsBelowNames() {
        val hex = "dada" + "1".repeat(60)
        val unnamed = searchResult(hex, radius = 1u, quality = MatchQualityFfi.EXACT, profile = null)
        val labelled = RecipientSearch.discoveredCandidates(listOf(unnamed)).single()
        val substring = candidate("b".repeat(64), "Yadada")

        assertEquals(listOf(substring, labelled), RecipientSearch.browse("dada", listOf(labelled, substring), null))
        assertEquals(listOf(labelled), RecipientSearch.browse("npub1dada", listOf(labelled, substring), null))
        val generated = labelled.copy(displayName = "Dada", displayNameIsRealName = false)
        assertEquals(listOf(substring, generated), RecipientSearch.browse("dada", listOf(generated, substring), null))
        val renamed = withLocalRecipientDisplayNames(listOf(generated)) { "Dada" }.single()
        assertTrue(renamed.displayNameIsRealName)
        assertEquals(listOf(renamed, substring), RecipientSearch.browse("dada", listOf(renamed, substring), null))
    }

    /** A refreshed, followed key-only discovery hit cannot jump ahead of a known name match or duplicate it. */
    @Test
    fun refreshedKeyOnlyDiscoveryStaysBelowNameMatches() {
        val named = candidate("b".repeat(64), "Yadada").copy(source = RecipientSearch.Source.InDm)
        val keyOnlyHex = "dada" + "2".repeat(60)
        val keyOnly = candidate(keyOnlyHex, "Zed").copy(searchProfile = profile("Zed"), isFollowing = true)
        val engineOnly = candidate("e".repeat(64), "Quinn").copy(searchProfile = profile("Quinn"))
        val firstPublication = RecipientSearch.mergeAndBrowse("dada", listOf(named), emptyList(), null)
        val refreshed =
            RecipientSearch.mergeAndBrowse(
                query = "dada",
                known = listOf(named),
                discovered = listOf(keyOnly, engineOnly, named.copy(accountIdHex = named.accountIdHex.uppercase())),
                activeAccountIdHex = null,
            )

        assertEquals(listOf(named.accountIdHex), firstPublication.map { it.accountIdHex })
        assertEquals(
            listOf(named.accountIdHex, engineOnly.accountIdHex, keyOnlyHex),
            refreshed.map { it.accountIdHex.lowercase() },
        )
        assertEquals(RecipientSearch.Source.InDm, refreshed.first().source)
    }

    /** An engine hit on profile text outranks a followed engine key hit, even when its fallback label matches. */
    @Test
    fun engineKeyFieldMatchRanksBelowOtherEngineMatches() {
        val aboutHex = "dada" + "e".repeat(60)
        val keyHex = "1" + "dada" + "1".repeat(59)
        val discovered =
            RecipientSearch.discoveredCandidates(
                listOf(
                    searchResult(
                        aboutHex,
                        radius = 2u,
                        quality = MatchQualityFfi.CONTAINS,
                        profile = null,
                        field = MatchedFieldFfi.ABOUT,
                    ),
                    searchResult(
                        keyHex,
                        radius = 1u,
                        quality = MatchQualityFfi.CONTAINS,
                        followed = true,
                        field = MatchedFieldFfi.PUBKEY,
                    ),
                ),
            )

        assertEquals(listOf(keyHex, aboutHex), discovered.map { it.accountIdHex })
        for (query in listOf("dada", "npub1dad")) {
            val matches = RecipientSearch.mergeAndBrowse(query, emptyList(), discovered, activeAccountIdHex = null)
            assertEquals(query, listOf(aboutHex, keyHex), matches.map { it.accountIdHex })
        }
    }

    /** A display name that is the person's own npub ranks as a key even when the engine reports a name hit. */
    @Test
    fun engineNameFieldHitOnAKeyValuedNameRanksAsAKey() {
        val bobHex = "b".repeat(64)
        val keyHex = "c".repeat(64)
        val aboutHex = "e".repeat(64)
        val discovered =
            RecipientSearch.discoveredCandidates(
                listOf(
                    searchResult(
                        bobHex,
                        radius = 1u,
                        quality = MatchQualityFfi.PREFIX,
                        profile = profile(displayName = "npub1$bobHex"),
                        followed = true,
                        field = MatchedFieldFfi.DISPLAY_NAME,
                    ),
                    searchResult(
                        keyHex,
                        radius = 2u,
                        quality = MatchQualityFfi.PREFIX,
                        profile = profile(displayName = "Zed"),
                        field = MatchedFieldFfi.NPUB,
                    ),
                    searchResult(
                        aboutHex,
                        radius = 3u,
                        quality = MatchQualityFfi.CONTAINS,
                        profile = profile(displayName = "Zed"),
                        field = MatchedFieldFfi.ABOUT,
                    ),
                ),
            )

        val matches = RecipientSearch.mergeAndBrowse("n", emptyList(), discovered, activeAccountIdHex = null)

        assertEquals(listOf(aboutHex, bobHex, keyHex), matches.map { it.accountIdHex })
    }

    /** Builds directory matches whose social distance and direct-follow state vary independently. */
    private fun searchResult(
        hex: String,
        radius: UByte,
        quality: MatchQualityFfi,
        profile: UserProfileMetadataFfi? = profile(displayName = "Person"),
        followed: Boolean = false,
        field: MatchedFieldFfi = MatchedFieldFfi.DISPLAY_NAME,
    ) = UserDirectorySearchResultFfi(
        accountIdHex = hex,
        npub = "npub1${hex.lowercase()}",
        radius = radius,
        isFollowedBySearcher = followed,
        matchedField = field,
        matchQuality = quality,
        providerRank = null,
        profile = profile,
    )

    private fun profile(
        displayName: String,
        name: String? = null,
        nip05: String? = null,
    ) = UserProfileMetadataFfi(
        name = name,
        displayName = displayName,
        about = null,
        picture = null,
        banner = null,
        nip05 = nip05,
        lud16 = null,
    )
}
