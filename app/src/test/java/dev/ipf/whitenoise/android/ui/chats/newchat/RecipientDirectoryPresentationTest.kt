package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientDirectoryPresentationTest {
    private val alice = "a".repeat(64)
    private val bob = "b".repeat(64)
    private val carol = "c".repeat(64)
    private val discovered =
        RecipientSearch.Candidate(
            bob,
            "Bob",
            "npub1bob",
            searchProfile =
                UserProfileMetadataFfi(
                    name = null,
                    displayName = "Bob",
                    about = null,
                    picture = null,
                    banner = null,
                    nip05 = "bob@example.com",
                    lud16 = null,
                ),
        )

    /** Lookup failure is address-specific and independent of the directory traversal outcome. */
    @Test fun addressFailureIsIndependentOfDirectoryMatchesAndDoesNotLeakToOtherQueryTypes() {
        assertTrue(recipientAddressLookupFailed("bob@example.com", RecipientPreviewState.Invalid))
        assertFalse(recipientAddressLookupFailed("Bob", RecipientPreviewState.Invalid))
        assertFalse(recipientAddressLookupFailed("npub1synthetic", RecipientPreviewState.Invalid))
        val pendingOrResolved =
            listOf(RecipientPreviewState.Empty, RecipientPreviewState.Resolving, RecipientPreviewState.Loaded)
        for (state in pendingOrResolved) {
            assertFalse(recipientAddressLookupFailed("bob@example.com", state))
        }
    }

    /** Nothing is offered until the device search settles; then only what the query supports. */
    @Test fun offersFollowTheDeviceSearch() {
        val searching = RecipientUserSearchState(isSearching = true)
        assertEquals(RecipientLookupFeedback(), feedback("Bob", device = searching))
        assertEquals(
            RecipientLookupFeedback(offersDirectory = true, finished = RecipientSearchReach.Device),
            feedback("Bob"),
        )
        assertEquals("example.com", feedback("bob@example.com").offeredDomain)
        assertEquals("example.com", feedback("example.com").offeredDomain)
        assertEquals(RecipientLookupFeedback(), feedback(" "))
    }

    /** One lookup runs at a time, and a finished one stays asked without being offered again. */
    @Test fun runningAndFinishedLookupsAreNotOffered() {
        val consent = RecipientLookupConsent().apply { searchDirectory() }
        val running = feedback("bob@example.com", consent, directory = RecipientUserSearchState(isSearching = true))
        assertEquals(RecipientLookupFeedback(progress = RecipientLookupProgress.Directory), running)
        val done = feedback("bob@example.com", consent)
        assertFalse(done.offersDirectory)
        assertEquals("example.com", done.offeredDomain)
        assertEquals(RecipientSearchReach.Everywhere, done.finished)
    }

    /** A failed address stays separate from the directory, which remains the person's choice. */
    @Test fun addressFailureOffersButDoesNotStartTheDirectory() {
        val consent = RecipientLookupConsent().apply { lookUpAddress() }
        val failed = feedback("bob@example.com", consent, RecipientPreviewState.Invalid)
        assertTrue(failed.addressFailed)
        assertTrue(failed.offersDirectory)
        assertEquals(null, failed.finished)
        assertEquals(0, consent.directoryAttempt)
        val asking = feedback("bob@example.com", consent, RecipientPreviewState.Resolving)
        assertEquals(RecipientLookupFeedback(progress = RecipientLookupProgress.Address("example.com")), asking)
    }

    /** Failures of one source are reported as that source and never as an empty result. */
    @Test fun failuresAreNotEmptyResults() {
        val consent = RecipientLookupConsent().apply { searchDirectory() }
        val failed = feedback("Bob", consent, directory = RecipientUserSearchState(failed = true, isIncomplete = true))
        assertTrue(failed.directoryFailed)
        assertFalse(failed.directoryIncomplete)
        assertEquals(null, failed.finished)
        val device = feedback("Bob", device = RecipientUserSearchState(failed = true))
        assertTrue(device.deviceFailed)
        assertTrue(device.offersDirectory)
        assertEquals(null, device.finished)
    }

    /** Discovery remains visible during a root lookup and after a missing underscore record. */
    @Test fun unresolvedBareDomainKeepsLocalMatches() {
        assertFalse(isPlainNameQuery("example.com") { null })
        assertTrue(usesRecipientDirectorySearch("example.com"))
        assertEquals(listOf(discovered), matches("example.com"))
        val local = RecipientSearch.Candidate(bob, "example.com", "npub1bob")
        assertEquals(listOf(local), recipientDirectoryMatches("example.com", null, listOf(local), emptyList(), alice))
        assertTrue(recipientAddressLookupFailed("example.com", RecipientPreviewState.Invalid))
    }

    /** Finishing the domain must not turn a directory match into an empty result. */
    @Test fun completingAddressKeepsDirectoryDiscovery() {
        for (query in listOf("bob@example", "bob@example.co", "bob@example.com", " bob@example.com ")) {
            assertTrue(usesRecipientDirectorySearch(query))
            assertEquals(listOf(discovered), matches(query))
        }
    }

    /** Both pending and failed HTTPS resolution have no key; the row stays ordinary discovery. */
    @Test fun unresolvedAddressDoesNotPromoteMetadataToResolvedIdentity() {
        assertFalse(isPlainNameQuery("bob@example.com") { null })
        val row = matches("bob@example.com").single()
        assertEquals(discovered, row)
        assertEquals("bob@example.com", row.searchProfile?.nip05)
        assertFalse(row.isFollowing)
    }

    /** A successful lookup wins over duplicate or conflicting public-profile claims. */
    @Test fun resolvedAddressSuppressesDirectoryFallbackIncludingSelfAndExcludedMember() {
        for (resolved in listOf(bob, carol, alice)) {
            assertTrue(matches("bob@example.com", resolvedHex = resolved).isEmpty())
        }
    }

    /** Discovery retains known DM provenance, exclusions, follow state and identity deduplication. */
    @Test fun fallbackKeepsExistingChatAndExcludesSelfAndMembers() {
        val known = discovered.copy(source = RecipientSearch.Source.InDm, existingDmGroupIdHex = "existing-dm")
        val rows =
            recipientDirectoryMatches(
                "bob@example.com",
                null,
                listOf(known),
                listOf(discovered, discovered.copy(accountIdHex = alice), discovered.copy(accountIdHex = carol)),
                alice,
                excludeAccountIdHexes = setOf(carol.uppercase()),
            )
        assertEquals(1, rows.size)
        assertEquals("existing-dm", rows.single().existingDmGroupIdHex)
        assertEquals(RecipientSearch.Source.InDm, rows.single().source)
    }

    /** Public keys keep their direct-resolution path; no extra native directory traversal is started. */
    @Test fun decodedReferencesAndEmptyInputDoNotStartDirectorySearch() {
        for (query in listOf("", "   ", bob, "npub1synthetic")) {
            assertFalse(usesRecipientDirectorySearch(query) { if (it.isNotBlank()) bob else null })
        }
        assertTrue(usesRecipientDirectorySearch("Bob"))
        assertTrue(recipientDirectoryMatches(bob, null, emptyList(), listOf(discovered), alice).isEmpty())
        val npub = "npub1" + "a".repeat(58)
        for (query in listOf(npub, "nostr:$npub", "whitenoise://profile/$npub", "whitenoise-dev://profile/$npub")) {
            assertFalse(usesRecipientDirectorySearch(query))
            assertTrue(matches(query).isEmpty())
        }
        assertTrue(
            recipientDirectoryMatches(
                "nprofile1synthetic",
                null,
                emptyList(),
                listOf(discovered),
                alice,
                accountIdHex = { bob },
            ).isEmpty(),
        )
    }

    /** Projects the feedback for [query] with every search idle unless a test says otherwise. */
    private fun feedback(
        query: String,
        consent: RecipientLookupConsent = RecipientLookupConsent(),
        resolution: RecipientPreviewState = RecipientPreviewState.Empty,
        device: RecipientUserSearchState = RecipientUserSearchState(),
        directory: RecipientUserSearchState = RecipientUserSearchState(),
    ) = recipientLookupFeedback(
        query,
        usesRecipientDirectorySearch(query),
        consent,
        RecipientResolution.Empty.copy(state = resolution),
        device,
        directory,
    )

    private fun matches(
        query: String,
        resolvedHex: String? = null,
    ) = recipientDirectoryMatches(query, resolvedHex, emptyList(), listOf(discovered), alice)
}
