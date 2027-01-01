package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.ImpersonationDetector
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.core.LookalikeReason
import dev.ipf.whitenoise.android.core.LookalikeSeverity
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.ProfilePictureFingerprint
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateImpersonationTest {
    private val ownHex = "00".repeat(32)
    private val aliceHex = "11".repeat(32)
    private val bobHex = "22".repeat(32)
    private val carolHex = "33".repeat(32)
    private val pendingPeerHex = "44".repeat(32)
    private val removedPeerHex = "55".repeat(32)
    private val groupPeerHex = "66".repeat(32)

    @Test
    fun buildTrustedContactIndexRanksNicknameOverActiveDmOverFollowAndExcludesOwnAccount() {
        val chats =
            listOf(
                chatItem(ChatRowSpec("dm-alice", peer = aliceHex, dm = true)),
                chatItem(ChatRowSpec("dm-bob", peer = bobHex, dm = true, archived = true)),
                chatItem(ChatRowSpec("dm-pending", peer = pendingPeerHex, dm = true, pendingConfirmation = true)),
                chatItem(ChatRowSpec("dm-removed", peer = removedPeerHex, dm = true, removed = true)),
                chatItem(ChatRowSpec("group-chat", peer = groupPeerHex, dm = false)),
            )
        val profiles =
            mapOf(
                aliceHex to CachedPeerProfile(displayName = "Alice Public", nip05 = "alice@bitcoin.org"),
                bobHex to CachedPeerProfile(displayName = "Bob DM", nip05 = "bob@primal.net"),
                carolHex to CachedPeerProfile(name = "Carol Follow"),
            )

        val index =
            buildTrustedContactIndex(
                ownAccountIds = setOf(ownHex.uppercase()),
                nicknames = mapOf(aliceHex to "Alice Nick", ownHex to "Myself"),
                activeDmPeers = activeDirectMessagePeers(chats, setOf(ownHex)),
                followedAccountIds = setOf(aliceHex, bobHex, carolHex, ownHex),
                profileLookup = profiles::get,
            )

        assertTrue(ownHex in index.accountIds)
        assertTrue(aliceHex in index.accountIds)
        assertTrue(bobHex in index.accountIds)
        assertTrue(carolHex in index.accountIds)
        assertFalse(pendingPeerHex in index.accountIds)
        assertFalse(removedPeerHex in index.accountIds)
        assertFalse(groupPeerHex in index.accountIds)

        val byId = index.references.associateBy { it.accountIdHex }
        assertNull(byId[ownHex])
        assertNull(byId[pendingPeerHex])
        assertNull(byId[removedPeerHex])
        assertNull(byId[groupPeerHex])

        val alice = requireNotNull(byId[aliceHex])
        assertEquals(ImpersonationDetector.PRIORITY_NICKNAME, alice.priority)
        assertEquals(listOf("Alice Nick", "Alice Public"), alice.labels)
        assertEquals("alice@bitcoin.org", alice.nip05)
        assertEquals("bitcoin.org", alice.nip05Domain)

        val bob = requireNotNull(byId[bobHex])
        assertEquals(ImpersonationDetector.PRIORITY_ACTIVE_DM, bob.priority)
        assertEquals(listOf("Bob DM"), bob.labels)
        assertEquals("bob@primal.net", bob.nip05)

        val carol = requireNotNull(byId[carolHex])
        assertEquals(ImpersonationDetector.PRIORITY_FOLLOW, carol.priority)
        assertEquals(listOf("Carol Follow"), carol.labels)
    }

    /** Official keys and canonical names are available before the first profile fetch. */
    @Test
    fun officialIdentitiesAreTrustedAndComparedEvenWithoutCachedProfiles() {
        val index = buildTrustedContactIndex(emptySet(), emptyMap(), emptySet(), emptySet()) { null }
        val names = index.references.map { it.labels.single() }.toSet()
        assertEquals(setOf("White Noise", "White Noise Support", "Marmot Protocol"), names)
        assertEquals(3, index.accountIds.size)
        index.accountIds.forEach { id ->
            assertTrue(OfficialAccounts.isOfficialAccount(id))
            val candidate = LookalikeCandidate(id.uppercase(), listOf("White Noize"))
            assertNull(ImpersonationDetector.detect(candidate, index.references, index.accountIds))
        }
        val near = LookalikeCandidate(aliceHex, listOf("White Noize"))
        val match = ImpersonationDetector.detect(near, index.references, index.accountIds)
        assertEquals("White Noise", match?.matchedDisplayLabel)
        assertEquals(LookalikeReason.NearMatch, match?.reason)
    }

    /** A marked agent is compared like a follow, so another key with its name or picture gets the usual warning. */
    @Test
    fun anotherAccountCopyingAMarkedAgentIsALookalike() {
        val picture = ProfilePictureFingerprint(0xBDBDBD, 0xAEAEAE, 0x1B1B1B, 0x2E2E2E)
        val profiles = mapOf(bobHex to CachedPeerProfile(displayName = "Codex", pictureFingerprint = picture))
        val sameName = LookalikeCandidate(carolHex, listOf("Codex"))
        val samePicture = LookalikeCandidate(carolHex, emptyList(), pictureFingerprint = picture)
        val marked =
            buildTrustedContactIndex(
                ownAccountIds = setOf(ownHex),
                nicknames = emptyMap(),
                activeDmPeers = emptySet(),
                followedAccountIds = emptySet(),
                markedAgentIds = setOf(bobHex, ownHex),
                profileLookup = profiles::get,
            )
        val unmarked =
            buildTrustedContactIndex(setOf(ownHex), emptyMap(), emptySet(), emptySet(), profileLookup = profiles::get)

        listOf(sameName, samePicture).forEach {
            val match = ImpersonationDetector.detect(it, marked.references, marked.accountIds)
            assertEquals(bobHex, match?.matchedAccountIdHex)
            assertNull(ImpersonationDetector.detect(it, unmarked.references, unmarked.accountIds))
        }
        val itself = LookalikeCandidate(bobHex, listOf("Codex"), pictureFingerprint = picture)
        assertNull(ImpersonationDetector.detect(itself, marked.references, marked.accountIds))
        assertNull(marked.references.find { it.accountIdHex == ownHex })
    }

    /** A trusted contact without a name still affects whether a picture match is unique. */
    @Test
    fun unnamedFollowSuppressesAttributionOfASharedPicture() {
        val picture = ProfilePictureFingerprint(0xBDBDBD, 0xAEAEAE, 0x1B1B1B, 0x2E2E2E)
        val profiles =
            mapOf(
                aliceHex to CachedPeerProfile(displayName = "Alice", pictureFingerprint = picture),
                bobHex to CachedPeerProfile(pictureFingerprint = picture),
            )
        val candidate = LookalikeCandidate(carolHex, emptyList(), pictureFingerprint = picture)

        fun match(follows: Set<String>): LookalikeReason? {
            val index =
                buildTrustedContactIndex(setOf(ownHex), emptyMap(), emptySet(), follows, profileLookup = profiles::get)
            return ImpersonationDetector.detect(candidate, index.references, index.accountIds)?.reason
        }

        assertEquals(LookalikeReason.ProfilePictureLookalike, match(setOf(aliceHex)))
        assertNull(match(setOf(bobHex)))
        assertNull(match(setOf(aliceHex, bobHex)))
    }

    /** A local alias adds a comparison label while preserving one reference per official key. */
    @Test
    fun officialIdentityKeepsItsCanonicalNameAndAnySavedAliasesWithoutDuplicateReferences() {
        val id = requireNotNull(OfficialAccounts.canonicalHexKey(OfficialAccounts.MARMOT_PROTOCOL_NPUB))
        val index =
            buildTrustedContactIndex(setOf(ownHex), mapOf(id to "Private"), emptySet(), setOf(id)) {
                if (it == id) CachedPeerProfile(name = "Public") else null
            }
        val reference = index.references.single { it.accountIdHex == id }
        assertEquals(listOf("Marmot Protocol", "Private", "Public"), reference.labels)
        assertEquals(ImpersonationDetector.PRIORITY_OFFICIAL, reference.priority)
        val alias = LookalikeCandidate(bobHex, listOf("Private"))
        val match = ImpersonationDetector.detect(alias, index.references, index.accountIds)
        assertEquals(LookalikeSeverity.Caution, match?.severity)
    }

    /** A dismissed first-name match must not hide a later copy of a distinct published username. */
    @Test
    fun dismissedFirstNameDoesNotHideCopiedUsernameOfAcceptedDmPeer() {
        assertCopiedUsernameSurvivesDismissal(CachedPeerProfile(displayName = "Alice", name = "LightningAlice"))
    }

    /** A private first name also provides context when the profile publishes only its username. */
    @Test
    fun dismissedPrivateNicknameDoesNotHideCopiedUsernameWithoutDisplayName() {
        assertCopiedUsernameSurvivesDismissal(CachedPeerProfile(name = "LightningAlice"), mapOf(aliceHex to "Alice"))
    }

    /** Exercise both the dismissed first-name match and the later high-severity username match. */
    private fun assertCopiedUsernameSurvivesDismissal(
        profile: CachedPeerProfile,
        nicknames: Map<String, String> = emptyMap(),
    ) {
        val index =
            buildTrustedContactIndex(setOf(ownHex), nicknames, setOf(aliceHex), emptySet()) {
                if (it == aliceHex) profile else null
            }
        val firstName = LookalikeCandidate(bobHex, listOf("Alice"))
        val copiedUsername = firstName.copy(labels = listOf("lightningalice"))
        val dismissedPairs = setOf(bobHex to aliceHex)

        assertEquals(
            LookalikeSeverity.Caution,
            ImpersonationDetector.detect(firstName, index.references, index.accountIds)?.severity,
        )
        assertNull(ImpersonationDetector.detect(firstName, index.references, index.accountIds, dismissedPairs))
        val match = ImpersonationDetector.detect(copiedUsername, index.references, index.accountIds, dismissedPairs)
        assertEquals(aliceHex, match?.matchedAccountIdHex)
        assertEquals(LookalikeSeverity.High, match?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, match?.reason)
    }

    /** A differently styled display name and username can still represent the same first name. */
    @Test
    fun equivalentDisplayNameAndUsernameKeepAPlainFirstNameAtCaution() {
        val index =
            buildTrustedContactIndex(setOf(ownHex), emptyMap(), setOf(aliceHex), emptySet()) {
                if (it == aliceHex) CachedPeerProfile(displayName = "\uFF21lice", name = "Alice") else null
            }
        val candidate = LookalikeCandidate(bobHex, listOf("Alice"))
        val match = ImpersonationDetector.detect(candidate, index.references, index.accountIds)

        assertEquals(LookalikeSeverity.Caution, match?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, match?.reason)
    }

    @Test
    fun isAcceptedDirectMessageRejectsInvitesGroupsDeparturesAndTerminalStates() {
        assertTrue(chatItem(ChatRowSpec("dm-active", bobHex, dm = true)).isAcceptedDirectMessage())
        assertTrue(chatItem(ChatRowSpec("dm-archived", bobHex, dm = true, archived = true)).isAcceptedDirectMessage())

        assertFalse(chatItem(ChatRowSpec("group", bobHex, dm = false)).isAcceptedDirectMessage())
        assertFalse(
            chatItem(ChatRowSpec("dm-pending", bobHex, dm = true, pendingConfirmation = true))
                .isAcceptedDirectMessage(),
        )
        assertFalse(
            chatItem(ChatRowSpec("dm-unresolved", bobHex, dm = true, unresolvedInvite = true))
                .isAcceptedDirectMessage(),
        )
        assertFalse(chatItem(ChatRowSpec("dm-removed", bobHex, dm = true, removed = true)).isAcceptedDirectMessage())
        assertFalse(
            chatItem(ChatRowSpec("dm-left", bobHex, dm = true, membership = SelfMembershipFfi.LEFT))
                .isAcceptedDirectMessage(),
        )
        assertFalse(
            chatItem(ChatRowSpec("dm-leaving", bobHex, dm = true, leavePending = true)).isAcceptedDirectMessage(),
        )
        assertFalse(
            chatItem(ChatRowSpec("dm-disbanding", bobHex, dm = true, disbanding = true)).isAcceptedDirectMessage(),
        )
        assertFalse(
            chatItem(ChatRowSpec("dm-disbanded", bobHex, dm = true, lifecycle = GroupLifecycleStateFfi.DISBANDED))
                .isAcceptedDirectMessage(),
        )
        assertFalse(
            chatItem(
                ChatRowSpec("dm-unrecoverable", bobHex, dm = true, lifecycle = GroupLifecycleStateFfi.UNRECOVERABLE),
            ).isAcceptedDirectMessage(),
        )
    }

    @Test
    fun followedPeopleIdsForAccountReturnsNullUntilLoadedForExactAccount() {
        assertNull(FollowedPeople.None.idsForAccount("acct-a"))

        val loadedEmpty = FollowedPeople.of(emptyList(), ownHex, accountRef = "acct-a", relationshipRevision = 1L)
        assertEquals(emptySet<String>(), loadedEmpty.idsForAccount("acct-a"))
        assertNull(loadedEmpty.idsForAccount("acct-b"))

        val loaded =
            FollowedPeople.of(
                follows = listOf(aliceHex, ownHex),
                ownAccountIdHex = ownHex,
                accountRef = "acct-a",
                relationshipRevision = 1L,
            )
        assertEquals(setOf(aliceHex), loaded.idsForAccount("acct-a"))
        assertNull(loaded.idsForAccount("acct-b"))
    }

    /** Compare the original spelling so sanitizing a title cannot create a false warning. */
    @Test
    fun styledFollowWithSanitizedCachedTitleDoesNotEscalateSameStyledUnknownAccount() {
        // Mathematical Bold "𝐀𝐥𝐢𝐜𝐞" whose NFKC-sanitized cached title is plain "Alice".
        val mathBoldAlice = "\uD835\uDC00\uD835\uDC25\uD835\uDC22\uD835\uDC1C\uD835\uDC1E"
        val unknownHex = "aa".repeat(32)
        val profiles =
            mapOf(
                aliceHex to CachedPeerProfile(displayName = mathBoldAlice, cachedTitle = "Alice"),
            )

        val index =
            buildTrustedContactIndex(
                ownAccountIds = setOf(ownHex),
                nicknames = emptyMap(),
                activeDmPeers = emptySet(),
                followedAccountIds = setOf(aliceHex),
                profileLookup = profiles::get,
            )

        val aliceRef = requireNotNull(index.references.singleOrNull { it.accountIdHex == aliceHex })
        assertEquals(listOf(mathBoldAlice), aliceRef.labels)

        // Unknown sender publishing the exact same styled name (even if UI also passes sanitized cached title)
        // must stay ExactSkeleton/Caution rather than escalating to non-dismissible Homoglyph/High.
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(unknownHex, listOf("Alice", mathBoldAlice)),
                trustedContacts = index.references,
                trustedAccountIds = index.accountIds,
            )

        assertEquals(LookalikeSeverity.Caution, match?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, match?.reason)
    }

    /** A cached title supplies a label for a contact whose published names are unavailable. */
    @Test
    fun buildTrustedContactIndexFallsBackToCachedTitleOnlyWhenRawNamesAreAbsent() {
        val profiles =
            mapOf(
                aliceHex to CachedPeerProfile(cachedTitle = "Alice Cached"),
            )
        val index =
            buildTrustedContactIndex(
                ownAccountIds = setOf(ownHex),
                nicknames = emptyMap(),
                activeDmPeers = emptySet(),
                followedAccountIds = setOf(aliceHex),
                profileLookup = profiles::get,
            )

        val aliceRef = requireNotNull(index.references.singleOrNull { it.accountIdHex == aliceHex })
        assertEquals(listOf("Alice Cached"), aliceRef.labels)
    }

    private data class ChatRowSpec(
        val id: String,
        val peer: String,
        val dm: Boolean,
        val archived: Boolean = false,
        val pendingConfirmation: Boolean = false,
        val unresolvedInvite: Boolean = false,
        val removed: Boolean = false,
        val membership: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
        val leavePending: Boolean = false,
        val disbanding: Boolean = false,
        val lifecycle: GroupLifecycleStateFfi = GroupLifecycleStateFfi.STABLE,
    )

    private fun chatItem(spec: ChatRowSpec): ChatListItem =
        ChatListItem(
            group = groupRecord(spec),
            latest = null,
            otherMemberAccount = spec.peer,
            memberCount = if (spec.dm) 2 else 4,
            memberSnapshot = null,
            presentationOtherMemberAccount = spec.peer,
            presentationMemberCount = if (spec.dm) 2 else 4,
            inviteConfirmationUnresolved = spec.unresolvedInvite,
            removed = spec.removed,
            projection = rowRecord(spec),
        )

    private fun groupRecord(spec: ChatRowSpec): AppGroupRecordFfi =
        AppGroupRecordFfi(
            selfMembership = spec.membership,
            groupIdHex = spec.id,
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            profilePresent = false,
            endpoint = "endpoint-${spec.id}",
            name = if (spec.dm) "" else "Group ${spec.id}",
            description = "",
            admins = emptyList(),
            relays = emptyList(),
            nostrGroupIdHex = "nostr-${spec.id}",
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia = encryptedMedia(),
            archived = spec.archived,
            pendingConfirmation = spec.pendingConfirmation,
            unrecoverable = spec.lifecycle == GroupLifecycleStateFfi.UNRECOVERABLE,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
            disappearingMessageSecs = 0uL,
            leaveRequestPending = spec.leavePending,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = spec.disbanding,
            disbanded = spec.lifecycle == GroupLifecycleStateFfi.DISBANDED,
            reinitialized = spec.lifecycle == GroupLifecycleStateFfi.REINITIALIZED,
            successorGroupIdHex = null,
            successorStatus = null,
            disbandRequest = null,
        )

    private fun rowRecord(spec: ChatRowSpec): ChatListRowFfi =
        ChatListRowFfi(
            selfMembership = spec.membership,
            unreadMentionCount = 0uL,
            unreadMention = false,
            groupIdHex = spec.id,
            archived = spec.archived,
            pendingConfirmation = spec.pendingConfirmation,
            title = if (spec.dm) "" else "Group ${spec.id}",
            groupName = if (spec.dm) "" else "Group ${spec.id}",
            avatarUrl = null,
            avatar = null,
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
            lastReadMessageIdHex = null,
            lastReadTimelineAt = null,
            conversationCreatedAt = 0uL,
            activitySortAt = 0uL,
            updatedAt = 1uL,
            leaveRequestPending = spec.leavePending,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            manuallyMarkedUnread = false,
            conversationKind = if (spec.dm) ChatConversationKindFfi.DIRECT else ChatConversationKindFfi.GROUP,
            muted = false,
            mutedUntilMs = null,
            pinned = false,
            pinnedPosition = null,
            lifecycleState = spec.lifecycle,
            disbanding = spec.disbanding,
            disbandRequest = null,
        )

    private fun encryptedMedia(): AppGroupEncryptedMediaComponentFfi =
        AppGroupEncryptedMediaComponentFfi(
            componentId = 0x8008u,
            component = "marmot.group.encrypted-media.v1",
            required = true,
            version = EncryptedMediaVersionFfi.V1,
            mediaFormat = "encrypted-media-v1",
            allowedLocatorKinds = listOf("blossom-v1"),
            defaultBlobEndpoints =
                listOf(
                    AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.primal.net"),
                ),
        )
}
