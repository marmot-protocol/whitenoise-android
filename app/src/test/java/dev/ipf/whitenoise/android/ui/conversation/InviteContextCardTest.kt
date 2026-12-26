package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.core.DirectoryLookupCache
import dev.ipf.whitenoise.android.core.DirectoryLookupOutcome
import dev.ipf.whitenoise.android.ui.profile.PersonSharedGroups
import dev.ipf.whitenoise.android.ui.profile.personTestGroup
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure trust-context aggregation, NIP-05 root-domain emphasis, and cache-only peek invariants. */
class InviteContextCardTest {
    private val selfHex = "a".repeat(64)
    private val aliceHex = "b".repeat(64)
    private val bobHex = "c".repeat(64)
    private val carolHex = "d".repeat(64)
    private val daveHex = "e".repeat(64)

    /** Followed inviter with verified NIP-05 and mixed follow/shared-chat group members projects all trust signals. */
    @Test fun knownGroupInviteCountsFollowedAndSharedChatPeersWithoutDoubleCounting() {
        val activeChats =
            listOf(
                personTestGroup("active-1", "Crew", members = listOf(selfHex, aliceHex, bobHex)),
                personTestGroup("active-dm", "", members = listOf(selfHex, carolHex)),
                personTestGroup("pending-other", "Pending", members = listOf(selfHex, daveHex), pending = true),
                personTestGroup("invited-group", "New Group", members = listOf(selfHex, aliceHex, daveHex)),
                personTestGroup("left-group", "Old Group", members = listOf(daveHex, bobHex)),
                personTestGroup("unresolved", "Unknown Roster", members = null),
            )
        val context =
            buildInviteTrustContext(
                InviteTrustInputs(
                    inviterAccountIdHex = aliceHex,
                    inviterName = "Alice",
                    inviterShortNpub = "npub1alice...12345678",
                    inviterNip05 = "alice@nostr.example",
                    inviterNip05ResolvedHex = aliceHex.uppercase(),
                    isInviterFollowed = true,
                    sharedGroupCount = 2,
                    isGroupInvite = true,
                    selfAccountIdHex = selfHex,
                    currentGroupIdHex = "invited-group",
                    memberAccountIdsHex = listOf(selfHex, aliceHex, aliceHex.uppercase(), bobHex, carolHex, daveHex),
                    totalMemberCount = 5,
                    activeChats = activeChats,
                    activeChatsSettled = true,
                    isAccountFollowed = { it == aliceHex },
                ),
            )
        assertEquals("Alice", context.inviterName)
        assertEquals("alice@nostr.example", context.inviterNip05)
        assertTrue(context.inviterNip05Verified)
        assertEquals(true, context.isInviterFollowed)
        assertEquals(2, context.sharedGroupCount)
        assertTrue(context.showsGroupRosterSignal)
        assertEquals(5, context.totalMemberCount)
        assertEquals(4, context.otherMemberCount)
        // Alice (followed + chat), Bob (active group), Carol (active DM); Dave is excluded (pending/left/current).
        assertEquals(3, context.knownMemberCount)
    }

    /** Self-asserted or mismatched NIP-05 must never render as verified. */
    @Test fun unverifiedOrMalformedNip05IsNotMarkedVerified() {
        val mismatched =
            buildInviteTrustContext(
                InviteTrustInputs(
                    inviterAccountIdHex = aliceHex,
                    inviterName = "Stranger",
                    inviterShortNpub = "npub1stran...87654321",
                    inviterNip05 = "ceo@trusted.example",
                    inviterNip05ResolvedHex = bobHex,
                    isInviterFollowed = false,
                    sharedGroupCount = 0,
                    isGroupInvite = false,
                    selfAccountIdHex = selfHex,
                    currentGroupIdHex = "dm-1",
                    memberAccountIdsHex = listOf(selfHex, aliceHex),
                    totalMemberCount = 2,
                    activeChats = emptyList(),
                    activeChatsSettled = true,
                    isAccountFollowed = { false },
                ),
            )
        assertEquals("ceo@trusted.example", mismatched.inviterNip05)
        assertFalse(mismatched.inviterNip05Verified)
        assertFalse(mismatched.showsGroupRosterSignal)

        val uncached =
            buildInviteTrustContext(
                InviteTrustInputs(
                    inviterAccountIdHex = aliceHex,
                    inviterName = null,
                    inviterShortNpub = null,
                    inviterNip05 = "not an address",
                    inviterNip05ResolvedHex = null,
                    isInviterFollowed = false,
                    sharedGroupCount = -1,
                    isGroupInvite = true,
                    selfAccountIdHex = selfHex,
                    currentGroupIdHex = "grp-2",
                    memberAccountIdsHex = listOf(selfHex, aliceHex),
                    totalMemberCount = 2,
                    activeChats = emptyList(),
                    activeChatsSettled = true,
                    isAccountFollowed = { false },
                ),
            )
        assertNull(uncached.inviterNip05)
        assertFalse(uncached.inviterNip05Verified)
        assertEquals(0, uncached.sharedGroupCount)
        assertFalse(uncached.showsGroupRosterSignal)
    }

    /** Missing inviter key or unread follow/shared-group state stays unknown rather than claiming negatives. */
    @Test fun unknownInviterOrUnreadRelationshipStaysNullInsteadOfFalseNegative() {
        val noInviterKey =
            buildInviteTrustContext(
                InviteTrustInputs(
                    inviterAccountIdHex = null,
                    inviterName = null,
                    inviterShortNpub = null,
                    inviterNip05 = null,
                    inviterNip05ResolvedHex = null,
                    isInviterFollowed = false,
                    sharedGroupCount = 0,
                    isGroupInvite = true,
                    selfAccountIdHex = selfHex,
                    currentGroupIdHex = "grp-missing",
                    memberAccountIdsHex = listOf(selfHex),
                    totalMemberCount = 1,
                    activeChats = emptyList(),
                    activeChatsSettled = true,
                    isAccountFollowed = { false },
                ),
            )
        assertNull(noInviterKey.isInviterFollowed)
        assertNull(noInviterKey.sharedGroupCount)

        val unreadLists =
            buildInviteTrustContext(
                InviteTrustInputs(
                    inviterAccountIdHex = aliceHex,
                    inviterName = "Alice",
                    inviterShortNpub = "npub1alice...12345678",
                    inviterNip05 = null,
                    inviterNip05ResolvedHex = null,
                    isInviterFollowed = null,
                    sharedGroupCount = null,
                    isGroupInvite = false,
                    selfAccountIdHex = selfHex,
                    currentGroupIdHex = "dm-unread",
                    memberAccountIdsHex = listOf(selfHex, aliceHex),
                    totalMemberCount = 2,
                    activeChats = emptyList(),
                    activeChatsSettled = true,
                    isAccountFollowed = { false },
                ),
            )
        assertNull(unreadLists.isInviterFollowed)
        assertNull(unreadLists.sharedGroupCount)

        val sharedRow = personTestGroup("shared", "Crew", members = listOf(selfHex, aliceHex, bobHex))
        assertNull(resolvedSharedGroupCount(null))
        assertNull(resolvedSharedGroupCount(PersonSharedGroups(emptyList(), setOf("unresolved"))))
        assertNull(resolvedSharedGroupCount(PersonSharedGroups(emptyList(), emptySet(), readFailed = true)))
        assertEquals(0, resolvedSharedGroupCount(PersonSharedGroups(emptyList(), emptySet())))
        assertEquals(1, resolvedSharedGroupCount(PersonSharedGroups(listOf(sharedRow), setOf("unresolved"))))
    }

    /** Until every chat is read, the group row stays off instead of claiming that nobody is known. */
    @Test fun unsettledChatsHideTheKnownMemberSignal() {
        val inputs =
            InviteTrustInputs(
                inviterAccountIdHex = aliceHex,
                inviterName = "Alice",
                inviterShortNpub = null,
                inviterNip05 = null,
                inviterNip05ResolvedHex = null,
                isInviterFollowed = false,
                sharedGroupCount = null,
                isGroupInvite = true,
                selfAccountIdHex = selfHex,
                currentGroupIdHex = "grp-new",
                memberAccountIdsHex = listOf(selfHex, aliceHex, bobHex),
                totalMemberCount = 3,
                activeChats = emptyList(),
                activeChatsSettled = true,
                isAccountFollowed = { false },
            )
        val pending = buildInviteTrustContext(inputs.copy(activeChatsSettled = false))
        assertNull(pending.knownMemberCount)
        assertFalse(pending.showsGroupRosterSignal)
        val settled = buildInviteTrustContext(inputs)
        assertEquals(0, settled.knownMemberCount)
        assertTrue(settled.showsGroupRosterSignal)
    }

    /** NIP-05 emphasis isolates only the registrable root domain and never bolds leading subdomains. */
    @Test fun splitNip05ForEmphasisIsolatesRegistrableRootDomain() {
        assertEquals("alice@" to "nostr.example", splitNip05ForEmphasis("alice@nostr.example"))
        assertEquals("user@sub." to "nostr.example", splitNip05ForEmphasis("user@sub.nostr.example"))
        assertEquals("user@a.b." to "nostr.example", splitNip05ForEmphasis("user@a.b.nostr.example"))
        assertEquals("user@mail." to "example.co.uk", splitNip05ForEmphasis("user@mail.example.co.uk"))
        assertEquals("user@" to "example.co.uk", splitNip05ForEmphasis("user@example.co.uk"))
        assertEquals("" to "example.org", splitNip05ForEmphasis("  _@example.org  "))
        assertEquals("sub." to "example.org", splitNip05ForEmphasis("_@sub.example.org"))
        assertEquals("_x@" to "example.org", splitNip05ForEmphasis("_x@example.org"))
        assertNull(sanitizedInviteNip05("example.org"))
        assertNull(splitNip05ForEmphasis("nodomain"))
        assertNull(splitNip05ForEmphasis("@example.org"))
        assertNull(splitNip05ForEmphasis("alice@"))
    }

    /** Pending-invite NIP-05 checks stay strictly cache-only for both strangers and followed inviters. */
    @Test fun inviteNip05ResolutionUsesOnlyInMemoryCacheForAllInviters() {
        val peeked = mutableListOf<String>()
        val cacheHit =
            resolveInviteNip05FromCacheOnly("alice@nostr.example") { address ->
                peeked.add(address)
                aliceHex
            }
        assertEquals(aliceHex, cacheHit)

        val cacheMiss =
            resolveInviteNip05FromCacheOnly("stranger@untrusted.example") { address ->
                peeked.add(address)
                null
            }
        assertNull(cacheMiss)
        assertNull(resolveInviteNip05FromCacheOnly(null) { error("null identifier must not peek") })
        assertEquals(listOf("alice@nostr.example", "stranger@untrusted.example"), peeked)
    }

    /** Cache peek returns fresh entries without triggering I/O and returns null once expired. */
    @Test fun directoryCachePeekRespectsTtlWithoutTriggeringFetch() =
        runBlocking {
            var now = 1_000L
            val cache =
                DirectoryLookupCache<String>(
                    positiveTtlMillis = 500L,
                    negativeTtlMillis = 100L,
                    nowMillis = { now },
                )
            assertNull(cache.peek("alice@nostr.example"))
            cache.getOrResolve("alice@nostr.example") { DirectoryLookupOutcome.Found(aliceHex) }
            assertEquals(DirectoryLookupOutcome.Found(aliceHex), cache.peek("alice@nostr.example"))
            now += 500L
            assertNull(cache.peek("alice@nostr.example"))
        }
}
