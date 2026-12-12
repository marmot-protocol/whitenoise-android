package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.state.StateRecords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupProjectorTest {
    private val aliceSelf = member(memberId = "alice", account = "alice", local = true)
    private val bobPeer = member(memberId = "bob", account = "bob", local = false)
    private val carolPeer = member(memberId = "carol", account = "carol", local = false)

    @Test
    fun memberReferencePrefersResolvedAccountId() {
        assertEquals("alice", GroupProjector.memberRef(member("credential-a", account = "alice")))
        assertEquals("credential-b", GroupProjector.memberRef(member("credential-b", account = null)))
    }

    @Test
    fun projectedConversationKindOverridesTheHeuristic() {
        // A decided engine kind wins even when the heuristic disagrees.
        assertTrue(GroupProjector.isDm(ChatConversationKindFfi.DIRECT, memberCount = 5, name = "Named"))
        assertFalse(GroupProjector.isDm(ChatConversationKindFfi.GROUP, memberCount = 2, name = ""))
        // UNKNOWN and unprojected rows fall back to name/headcount.
        assertTrue(GroupProjector.isDm(ChatConversationKindFfi.UNKNOWN, memberCount = 2, name = ""))
        assertFalse(GroupProjector.isDm(null, memberCount = 3, name = ""))
    }

    @Test
    fun isDmRequiresExactlyTwoMembersAndNoName() {
        // Unnamed pair → DM.
        assertTrue(GroupProjector.isDm(memberCount = 2, name = ""))
        assertTrue(GroupProjector.isDm(memberCount = 2, name = "   "))
        // Named pair → group, not a DM.
        assertFalse(GroupProjector.isDm(memberCount = 2, name = "Project Marmot"))
        // Larger conversations are always groups, named or not.
        assertFalse(GroupProjector.isDm(memberCount = 3, name = ""))
        assertFalse(GroupProjector.isDm(memberCount = 5, name = "Team"))
    }

    @Test
    fun isDmTreatsNameOfOnlyDefaultIgnorableCharsAsUnnamed() {
        // A "name" of only zero-width / bidi default-ignorable chars is invisible
        // and sanitizes away entirely, so displayTitle already treats such a pair
        // as an unnamed DM. isDm must agree: name.isBlank() returns false for
        // these non-whitespace chars, so classification would diverge from title.
        assertTrue(GroupProjector.isDm(memberCount = 2, name = "\u200B\u200E\uFEFF"))
    }

    @Test
    fun implicitDmMatchesUnnamedPairWhoseNameIsOnlyDefaultIgnorableChars() {
        // Start-DM dedup (#825) must reuse an unnamed DM even when its stored name
        // is only invisible default-ignorable chars — the same pair displayTitle
        // renders as unnamed. A raw isBlank() check would misread it as a renamed
        // group and open a duplicate DM.
        assertTrue(implicitDm(listOf(aliceSelf, bobPeer), name = "\u200B\u200E\uFEFF"))
    }

    @Test
    fun implicitDmMatchesActiveUnnamedPairWithTarget() {
        // #825 happy path: an unnamed two-person conversation with self + Bob,
        // both present, resolves as the DM with Bob (hex or npub target form).
        assertTrue(implicitDm(listOf(aliceSelf, bobPeer)))
        // Hex compare is case-insensitive, like the rest of the roster checks.
        assertTrue(implicitDm(listOf(aliceSelf, bobPeer), active = "ALICE", target = "BOB"))
        // Target pasted as an npub the caller maps back to the peer's hex.
        assertTrue(
            implicitDm(listOf(aliceSelf, bobPeer), target = "npub1bob", equivalentTarget = { it == "bob" }),
        )
    }

    @Test
    fun implicitDmRejectsRenamedTwoPersonConversation() {
        // #825 bug 1: a renamed pair is a group, not a DM — Start-DM must open a
        // fresh DM rather than land in "Project planning".
        assertFalse(implicitDm(listOf(aliceSelf, bobPeer), name = "Project planning"))
    }

    @Test
    fun implicitDmRejectsConversationTargetWasRemovedFrom() {
        // #825 bug 2: after Bob is removed the live roster is {Alice} only, so a
        // "DM with Bob" lookup must not match — even unnamed.
        assertFalse(implicitDm(listOf(aliceSelf)))
        // Renamed *and* removed — still no match.
        assertFalse(implicitDm(listOf(aliceSelf), name = "Project planning"))
    }

    @Test
    fun implicitDmRequiresActiveAccountStillPresent() {
        // The current user must still be a member; a pair of two other people
        // (e.g. a roster read before self was evicted) is not "my DM with Bob".
        assertFalse(implicitDm(listOf(bobPeer, carolPeer)))
    }

    @Test
    fun implicitDmRejectsPairWithADifferentPerson() {
        // Unnamed pair with self, but the other member is Carol, not the Bob
        // target — no match, so no wrong-conversation reuse.
        assertFalse(implicitDm(listOf(aliceSelf, carolPeer), equivalentTarget = { it == "npub1bob" }))
    }

    @Test
    fun implicitDmRejectsBlankTarget() {
        assertFalse(implicitDm(listOf(aliceSelf, bobPeer), target = "   ", equivalentTarget = { true }))
    }

    @Test
    fun adminStatusAcceptsAccountOrMemberCredentialIds() {
        val group = admins("alice", "credential-b")
        assertTrue(GroupProjector.isAdmin(group, member("credential-a", account = "alice")))
        assertTrue(GroupProjector.isAdmin(group, member("credential-b", account = "bob")))
        assertFalse(GroupProjector.isAdmin(group, member("credential-c", account = "carol")))
    }

    @Test
    fun lastAdminCannotLeaveGroupWhileOtherMembersRemain() {
        assertFalse(GroupProjector.canLeaveGroup(admins("alice"), activeAccountIdHex = "alice", memberCount = 3))
        assertFalse(GroupProjector.canLeaveGroup(admins("ALICE"), activeAccountIdHex = "alice", memberCount = 3))
        assertTrue(GroupProjector.canLeaveGroup(admins("alice", "bob"), activeAccountIdHex = "alice", memberCount = 3))
        assertTrue(GroupProjector.canLeaveGroup(admins("alice"), activeAccountIdHex = "carol", memberCount = 3))
    }

    @Test
    fun soleAdminCanLeaveWhenTheyAreTheOnlyMember() {
        val sole = admins("alice")
        // Regression for #46: a sole admin who is also the last remaining member
        // was stuck in their own group. There is no one to orphan, so leaving
        // (dissolving the group) must be allowed...
        assertTrue(GroupProjector.canLeaveGroup(sole, activeAccountIdHex = "alice", memberCount = 1))
        assertTrue(GroupProjector.canLeaveGroup(sole, activeAccountIdHex = "alice", memberCount = 0))
        // ...and they must not be asked to self-demote the last admin first.
        assertFalse(GroupProjector.requiresSelfDemoteBeforeLeave(sole, activeAccountIdHex = "alice", memberCount = 1))
        assertFalse(GroupProjector.requiresSelfDemoteBeforeLeave(sole, activeAccountIdHex = "alice", memberCount = 0))
    }

    @Test
    fun shouldDissolveAsSoleMemberUsesAuthoritativeRosterOnly() {
        val self = member("credential-a", account = "alice", local = true)
        assertTrue(GroupProjector.shouldDissolveAsSoleMember(roster = listOf(self), activeAccountIdHex = "alice"))
        assertFalse(
            GroupProjector.shouldDissolveAsSoleMember(roster = listOf(self, bobPeer), activeAccountIdHex = "alice"),
        )
    }

    @Test
    fun shouldDissolveAsSoleMemberRejectsMissingEmptyOrWrongRoster() {
        assertFalse(GroupProjector.shouldDissolveAsSoleMember(roster = null, activeAccountIdHex = "alice"))
        assertFalse(GroupProjector.shouldDissolveAsSoleMember(roster = emptyList(), activeAccountIdHex = "alice"))
        assertFalse(GroupProjector.shouldDissolveAsSoleMember(roster = listOf(bobPeer), activeAccountIdHex = "alice"))
    }

    @Test
    fun selfSoleMemberIsTrueWhenLiveRosterHoldsOnlyTheActiveAccount() {
        // #811: when the live roster is just you, Leave/Delete must convert to
        // local cleanup — there is no one to coordinate an MLS commit with — so
        // callers key off this instead of an MLS leave. Admin status is
        // irrelevant: a sole member orphans no one.
        assertTrue(GroupProjector.isSelfSoleMember(listOf(aliceSelf), activeAccountIdHex = "alice"))
        // Hex casing can drift between the roster id and the active account id.
        assertTrue(
            GroupProjector.isSelfSoleMember(listOf(member("ALICE", local = true)), activeAccountIdHex = "alice"),
        )
        // MLS seat id can differ from the Nostr account id carried in `account`
        // (#1171): sole-member dissolve must still recognize self.
        assertTrue(
            GroupProjector.isSelfSoleMember(
                listOf(member("credential-a", account = "alice", local = true)),
                activeAccountIdHex = "alice",
            ),
        )
    }

    @Test
    fun selfSoleMemberIsFalseWhenOthersRemainOrSelfIsAbsent() {
        // Another member is still present → a real MLS leave, not local cleanup.
        assertFalse(GroupProjector.isSelfSoleMember(listOf(aliceSelf, bobPeer), activeAccountIdHex = "alice"))
        // A lone member who is not the active account isn't self-sole.
        assertFalse(GroupProjector.isSelfSoleMember(listOf(bobPeer), activeAccountIdHex = "alice"))
        // No active account → nothing matches self.
        assertFalse(GroupProjector.isSelfSoleMember(listOf(aliceSelf), activeAccountIdHex = null))
        assertFalse(GroupProjector.isSelfSoleMember(listOf(aliceSelf), activeAccountIdHex = ""))
        // An empty roster (unloaded / already gone) is not a sole-member leave.
        assertFalse(GroupProjector.isSelfSoleMember(emptyList(), activeAccountIdHex = "alice"))
    }

    @Test
    fun adminsRequireSelfDemotionBeforeLeaving() {
        val coAdmins = admins("alice", "bob")
        assertTrue(GroupProjector.requiresSelfDemoteBeforeLeave(coAdmins, "alice", memberCount = 3))
        assertTrue(GroupProjector.requiresSelfDemoteBeforeLeave(admins("ALICE", "bob"), "alice", memberCount = 3))
        assertFalse(GroupProjector.requiresSelfDemoteBeforeLeave(coAdmins, "carol", memberCount = 3))
    }

    @Test
    fun leaveActionClassifiesTheStandardMemberCase() {
        // Non-admin in a multi-member group → ordinary leave.
        assertEquals(
            LeaveAction.Standard,
            GroupProjector.leaveAction(admins("alice"), activeAccountIdHex = "carol", memberCount = 3),
        )
        // Admin in a group that still has another admin → ordinary leave; the
        // group keeps an admin after they go.
        assertEquals(
            LeaveAction.Standard,
            GroupProjector.leaveAction(admins("alice", "bob"), activeAccountIdHex = "alice", memberCount = 3),
        )
    }

    @Test
    fun leaveActionForcesAdminTransferWhenSoleAdminWithOtherMembers() {
        assertEquals(
            LeaveAction.SoleAdminMustTransfer,
            GroupProjector.leaveAction(admins("alice"), activeAccountIdHex = "alice", memberCount = 3),
        )
        // Hex casing can drift between the admin list and the active account id.
        assertEquals(
            LeaveAction.SoleAdminMustTransfer,
            GroupProjector.leaveAction(admins("ALICE"), activeAccountIdHex = "alice", memberCount = 3),
        )
    }

    @Test
    fun leaveActionDegradesToDeleteWhenSoleMember() {
        // Sole member who is also the only admin → leaving dissolves the group.
        // The sole-member branch wins over the sole-admin gate (no one orphaned).
        assertEquals(
            LeaveAction.SoleMemberDeletesGroup,
            GroupProjector.leaveAction(admins("alice"), activeAccountIdHex = "alice", memberCount = 1),
        )
        // Sole member who isn't an admin (degenerate, but classify defensively).
        assertEquals(
            LeaveAction.SoleMemberDeletesGroup,
            GroupProjector.leaveAction(admins(), activeAccountIdHex = "alice", memberCount = 1),
        )
    }

    @Test
    fun revokingTheLastAdminWouldDepleteAdminsWhileOtherMembersRemain() {
        val soleAdmin = admins("alice")
        val alice = member("alice")
        // Demoting the only admin in a multi-member group empties the admin set.
        assertTrue(GroupProjector.revokeWouldDepleteAdmins(soleAdmin, alice, memberCount = 3))
        // Hex casing drift between the admin list and the member id must not hide it.
        assertTrue(GroupProjector.revokeWouldDepleteAdmins(admins("ALICE"), alice, memberCount = 3))
        // A non-admin member is never an admin-depletion risk.
        assertFalse(GroupProjector.revokeWouldDepleteAdmins(soleAdmin, member("bob"), memberCount = 3))
        // With a co-admin, demoting one leaves the other — no depletion.
        assertFalse(GroupProjector.revokeWouldDepleteAdmins(admins("alice", "bob"), alice, memberCount = 3))
        // A sole admin who is the only member can be demoted/leave freely.
        assertFalse(GroupProjector.revokeWouldDepleteAdmins(soleAdmin, alice, memberCount = 1))
    }

    @Test
    fun transferAdminTargetMustBeAnotherNonAdminMemberAndCallerMustBeAdmin() {
        val group = admins("alice")
        val bob = member("bob")
        // Caller (alice) is admin; bob is a non-admin member → valid target.
        assertTrue(GroupProjector.canTransferAdminTo(group, bob, activeAccountIdHex = "alice"))
        // The active account itself is never a transfer target.
        assertFalse(GroupProjector.canTransferAdminTo(group, member("alice"), activeAccountIdHex = "alice"))
        // An existing admin can't receive a transfer (already an admin).
        assertFalse(GroupProjector.canTransferAdminTo(admins("alice", "bob"), bob, activeAccountIdHex = "alice"))
        // A non-admin caller can't transfer admin at all.
        assertFalse(GroupProjector.canTransferAdminTo(group, bob, activeAccountIdHex = "carol"))
    }

    @Test
    fun soleAdminWithOtherMembersIsTrapped() {
        val sole = admins("alice")
        // Alice is the only admin and other members remain → trapped.
        assertTrue(GroupProjector.isSoleAdminWithOtherMembers(sole, activeAccountIdHex = "alice", memberCount = 3))
        assertTrue(
            GroupProjector.isSoleAdminWithOtherMembers(admins("ALICE"), activeAccountIdHex = "alice", memberCount = 3),
        )
        // With a co-admin she's free to leave/step down.
        assertFalse(
            GroupProjector.isSoleAdminWithOtherMembers(
                admins("alice", "bob"),
                activeAccountIdHex = "alice",
                memberCount = 3,
            ),
        )
        // The only remaining member isn't trapped — leaving dissolves the group.
        assertFalse(GroupProjector.isSoleAdminWithOtherMembers(sole, activeAccountIdHex = "alice", memberCount = 1))
        // A non-admin is never the trapped sole admin.
        assertFalse(GroupProjector.isSoleAdminWithOtherMembers(sole, activeAccountIdHex = "carol", memberCount = 3))
        // The same admin listed twice with casing drift is still one admin, so
        // she stays trapped — a raw admins.size would read two and free her.
        val duplicated = admins("alice", "ALICE")
        assertTrue(
            GroupProjector.isSoleAdminWithOtherMembers(duplicated, activeAccountIdHex = "alice", memberCount = 3),
        )
        assertTrue(GroupProjector.revokeWouldDepleteAdmins(duplicated, member("alice"), memberCount = 3))
    }

    @Test
    fun unnamedChatTitleUsesOtherMemberDisplayName() {
        assertEquals("Bob", titleFor(group(name = ""), other = "bob", memberTitle = { "Bob" }))
    }

    @Test
    fun directConversationWithOnlySelfShowsExplicitSoleMemberTitle() {
        val selfOnly = listOf(aliceSelf)
        assertEquals(
            "Just you",
            GroupProjector.displayTitle(
                group = group(name = ""),
                otherMemberAccount = null,
                memberCount = 1,
                memberTitle = { it },
                copy = GroupTitleCopy.Default,
                conversationKind = ChatConversationKindFfi.DIRECT,
                soleSelfMember = GroupProjector.isSelfSoleMember(selfOnly, activeAccountIdHex = "alice"),
            ),
        )
    }

    @Test
    fun directConversationWithOnlyFormerPeerDoesNotShowSoleMemberTitle() {
        val peerOnly = listOf(bobPeer)
        assertEquals(
            "Unknown",
            GroupProjector.displayTitle(
                group = group(name = ""),
                otherMemberAccount = "bob",
                memberCount = 1,
                memberTitle = { it },
                copy = GroupTitleCopy.Default,
                conversationKind = ChatConversationKindFfi.DIRECT,
                soleSelfMember = GroupProjector.isSelfSoleMember(peerOnly, activeAccountIdHex = "alice"),
            ),
        )
    }

    @Test
    fun namedChatTitleUsesGroupName() {
        assertEquals("Product", titleFor(group(name = "Product"), other = "alice", memberTitle = { "Alice" }))
    }

    @Test
    fun namedChatTitleStripsBidiOverrideCharacters() {
        // #980: the group name is peer-supplied; a title must never carry bidi
        // override/isolate controls that could visually reverse surrounding UI
        // text. Same policy as the transcript export and the #681 rename rows.
        val named = group(name = "\u202Egnp.exe\u202C safe")
        assertEquals("gnp.exe safe", titleFor(named, other = "alice", memberTitle = { "Alice" }))
    }

    @Test
    fun nameOfOnlyZeroWidthCharactersFallsThroughToUnnamedProjection() {
        // A "name" of zero-width/default-ignorable chars is invisible; treating
        // it as a real name would render a blank title. It must fall through to
        // the same fallbacks an unnamed chat uses.
        val invisible = group(name = "\u200B\u200E\uFEFF")
        assertEquals("Bob", titleFor(invisible, other = "bob", memberCount = 2, memberTitle = { "Bob" }))
        assertEquals("Group of 4 people", titleFor(invisible, other = "bob", memberCount = 4, memberTitle = { "Bob" }))
    }

    @Test
    fun namedChatTitleIsCappedAt80CodePoints() {
        assertEquals("x".repeat(80), titleFor(group(name = "x".repeat(200)), memberCount = 3))
    }

    @Test
    fun namedChatTitleFoldsFullwidthHomoglyphs() {
        // NFKC compatibility folding, mirroring ProfileSanitizer.displayName:
        // fullwidth look-alikes must not impersonate another group's title.
        assertEquals("ABC", titleFor(group(name = "ＡＢＣ"), memberCount = 3))
    }

    @Test
    fun unnamedChatTitleUsesGroupSizeBeforeMemberNameForLargerGroups() {
        assertEquals(
            "Group of 3 people",
            titleFor(group(name = ""), other = "alice", memberCount = 3, memberTitle = { "Alice" }),
        )
    }

    @Test
    fun unnamedTwoPersonChatTitleCanFallBackToOtherMemberNpub() {
        assertEquals("npub1other", titleFor(group(name = ""), other = "other", memberTitle = { "npub1other" }))
    }

    @Test
    fun pendingInviteTitleUsesWelcomerBeforeRosterLoads() {
        val invite = group(name = "", pending = true, welcomer = "alice")
        assertEquals("Invite from Alice", titleFor(invite, memberCount = 0, memberTitle = { "Alice" }))
    }

    @Test
    fun avatarAccountResolvesPeerForUnnamedTwoMemberDm() {
        // The conversation top bar and the chat-list row must agree on the peer
        // whose picture stands in for a DM (#837).
        assertEquals("bob", GroupProjector.avatarAccount(group(name = ""), otherMemberAccount = "bob", memberCount = 2))
    }

    @Test
    fun avatarAccountResolvesPeerWhenNameIsOnlyDefaultIgnorableChars() {
        // #837: the avatar rule must agree with displayTitle, which treats a name
        // of only invisible default-ignorable chars as unnamed. group.name.isBlank()
        // is false for these non-whitespace chars, so the DM peer would be dropped
        // and the top bar / chat-list row would disagree on the DM's avatar.
        val invisible = group(name = "\u200B\u200E\uFEFF")
        assertEquals("bob", GroupProjector.avatarAccount(invisible, otherMemberAccount = "bob", memberCount = 2))
    }

    @Test
    fun avatarAccountIsNullForNamedTwoMemberGroup() {
        // A named two-member conversation is a group; its own avatar wins, so no
        // peer account is resolved.
        assertNull(GroupProjector.avatarAccount(group(name = "Project"), otherMemberAccount = "bob", memberCount = 2))
    }

    @Test
    fun avatarAccountIsNullForMultiMemberGroup() {
        assertNull(GroupProjector.avatarAccount(group(name = ""), otherMemberAccount = "bob", memberCount = 3))
    }

    @Test
    fun avatarAccountUsesWelcomerForPendingInviteBeforeRosterLoads() {
        // On a pending invite the roster isn't loaded yet, so the inviter is the
        // peer whose avatar the top bar should show.
        val invite = group(name = "", pending = true, welcomer = "alice")
        assertEquals("alice", GroupProjector.avatarAccount(invite, otherMemberAccount = null, memberCount = 0))
    }

    /** An invitation passed on by one of the account's own devices names the other member, never the account. */
    @Test
    fun inviteAccountSkipsAWelcomerThatIsTheAccountItself() {
        val forwarded = group(name = "", pending = true, welcomer = "ME")
        assertEquals("bob", GroupProjector.inviteAccount(forwarded, "bob", selfAccountIdHex = "me"))
        assertNull(GroupProjector.inviteAccount(forwarded, otherMemberAccount = null, selfAccountIdHex = "me"))
        assertNull(GroupProjector.avatarAccount(forwarded, null, memberCount = 3, selfAccountIdHex = "me"))
        assertEquals("ME", GroupProjector.inviteAccount(forwarded, otherMemberAccount = "bob"))
    }

    /** A roster holding only the account's own devices offers the account as the other member, which is not named. */
    @Test
    fun inviteAccountNeverFallsBackToTheAccountItself() {
        val forwarded = group(name = "", pending = true, welcomer = "me")
        assertNull(GroupProjector.inviteAccount(forwarded, otherMemberAccount = "ME", selfAccountIdHex = "me"))
        assertNull(GroupProjector.avatarAccount(forwarded, "ME", memberCount = 2, selfAccountIdHex = "me"))
    }

    /** An unnamed pending chat passed on by the account's own device is titled after the other member. */
    @Test
    fun aForwardedInvitationIsTitledAfterTheOtherMember() {
        val forwarded = group(name = "", pending = true, welcomer = "me")
        val title = { self: String? ->
            GroupProjector.displayTitle(forwarded, "bob", 2, memberTitle = { "name:$it" }, selfAccountIdHex = self)
        }
        assertTrue(title("me").contains("name:bob"))
        assertTrue(title(null).contains("name:me"))
    }

    @Test
    fun verifiedTwoMemberGroupUsesDirectTranscriptChromeWithoutChangingConversationKind() {
        val namedIsDm = GroupProjector.isDm(ChatConversationKindFfi.GROUP, memberCount = 2, name = "Group 2")
        val unnamedIsDm = GroupProjector.isDm(ChatConversationKindFfi.GROUP, memberCount = 2, name = "")
        assertFalse(namedIsDm)
        assertFalse(unnamedIsDm)
        assertTrue(GroupProjector.usesDirectTranscriptChrome(namedIsDm, memberCount = 2, memberCountStable = true))
        assertFalse(GroupProjector.usesDirectTranscriptChrome(namedIsDm, memberCount = 2, memberCountStable = false))
        assertTrue(GroupProjector.usesDirectTranscriptChrome(unnamedIsDm, memberCount = 2, memberCountStable = true))
        assertFalse(GroupProjector.usesDirectTranscriptChrome(namedIsDm, memberCount = 3, memberCountStable = true))
        assertTrue(GroupProjector.usesDirectTranscriptChrome(true, memberCount = 0, memberCountStable = false))
        assertFalse(GroupProjector.shouldShowTranscriptSenderAvatar(isDm = true, mine = false))
        assertFalse(GroupProjector.shouldShowTranscriptSenderAvatar(isDm = false, mine = true))
    }

    @Test
    fun transcriptSenderDecorationUsesOneIdentityAtEachEndOfAConsecutiveRun() {
        assertEquals(
            TranscriptSenderDecoration(showName = true, showAvatar = false),
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = true,
            ),
        )
        assertEquals(
            TranscriptSenderDecoration(showName = false, showAvatar = true),
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = true,
                sameSenderAsNewerBubble = false,
            ),
        )
        assertEquals(
            TranscriptSenderDecoration(showName = false, showAvatar = false),
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = true,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = false,
            ),
        )
    }

    @Test
    fun transcriptSenderRunRequiresSameSenderDayAndThreeMinuteWindow() {
        assertTrue(GroupProjector.messagesShareTranscriptSenderRun("alice", 100uL, "ALICE", 280uL, sameDay = true))
        assertFalse(GroupProjector.messagesShareTranscriptSenderRun("alice", 100uL, "alice", 281uL, sameDay = true))
        assertFalse(GroupProjector.messagesShareTranscriptSenderRun("alice", 100uL, "bob", 101uL, sameDay = true))
        assertFalse(GroupProjector.messagesShareTranscriptSenderRun("alice", 100uL, "alice", 101uL, sameDay = false))
    }

    /** The other member of a two-person group is the one that is neither the local seat nor the active account. */
    @Test
    fun otherMemberSkipsTheLocalOrActiveSeat() {
        val localAlice = listOf(member("alice", account = "Jeff", local = true), member("bob"))
        val unflagged = listOf(member("alice"), member("bob"))
        assertEquals("bob", GroupProjector.otherMemberAccount(localAlice, activeAccountIdHex = "alice"))
        assertEquals("bob", GroupProjector.otherMemberAccount(localAlice, activeAccountIdHex = null))
        assertEquals("bob", GroupProjector.otherMemberAccount(unflagged, activeAccountIdHex = "alice"))
    }

    /** Only the active account counts as self, matched by seat id or resolved account and ignoring hex case. */
    @Test
    fun activeAccountMemberMatchesOnlyTheActiveAccountBySeatOrResolvedAccount() {
        listOf(
            "member id" to Triple(aliceSelf, "alice", true),
            "resolved account, other seat" to Triple(member("credential-a", "alice", local = true), "alice", true),
            "hex case" to Triple(member("ALICE", local = true), "alice", true),
            // Another local account on a multi-account install is not self for menu gating.
            "other local account" to Triple(member("bob", "bob", local = true), "alice", false),
            "remote member" to Triple(member("carol", local = false), "alice", false),
            "no active account" to Triple(member("alice", local = true), null, false),
            "blank active account" to Triple(member("alice", local = true), "", false),
        ).forEach { (label, case) ->
            val (row, active, expected) = case
            assertEquals(label, expected, GroupProjector.isActiveAccountMember(row, activeAccountIdHex = active))
        }
    }

    /** Roster helpers drop only the active account's own seat, so another local account stays in the roster. */
    @Test
    fun selfRosterHelpersDropOnlyTheActiveAccount() {
        val upperSelf = member("ALICE", local = true)
        val roster = listOf(aliceSelf, bobPeer)
        // #545: a successful leave rewrites the cached snapshot without self.
        assertEquals(listOf(bobPeer), GroupProjector.membersWithoutActiveAccount(roster, activeAccountIdHex = "alice"))
        assertEquals(listOf(bobPeer), GroupProjector.membersWithoutActiveAccount(listOf(upperSelf, bobPeer), "alice"))
        assertEquals(roster, GroupProjector.membersWithoutActiveAccount(roster, activeAccountIdHex = null))
        assertEquals(roster, GroupProjector.membersWithoutActiveAccount(roster, activeAccountIdHex = ""))
        assertTrue(GroupProjector.isSelfStillMember(roster, activeAccountIdHex = "alice", selfLeft = false))
        assertFalse(GroupProjector.isSelfStillMember(listOf(bobPeer), activeAccountIdHex = "alice", selfLeft = false))
        // #787: the local self-left latch wins over a pre-eviction roster that still lists self.
        assertFalse(GroupProjector.isSelfStillMember(roster, activeAccountIdHex = "alice", selfLeft = true))
        assertEquals(roster, GroupProjector.rosterHonoringSelfLeft(roster, "alice", selfLeft = false))
        assertEquals(listOf(bobPeer), GroupProjector.rosterHonoringSelfLeft(roster, "alice", selfLeft = true))
    }

    @Test
    fun uniqueMemberCountCollapsesHexCasingDrift() {
        val members = listOf(member("ABCDEF"), member("abcdef"), member("123456"))
        assertEquals(2, GroupProjector.uniqueMemberCount(members))
    }

    @Test
    fun uniqueMemberCountFallsBackToAccountAndKeepsAnonymousMembersDistinct() {
        val members = listOf(member("", "npub-a"), member("", "NPUB-A"), member(""), member(""))
        assertEquals(3, GroupProjector.uniqueMemberCount(members))
    }

    @Test
    fun identityDistinctMembersDoesNotConflateMemberAndAccountNamespaces() {
        val memberIdentity = member("abc")
        val accountIdentity = member("", account = "ABC")
        assertEquals(
            listOf(memberIdentity, accountIdentity),
            GroupProjector.identityDistinctMembers(listOf(memberIdentity, accountIdentity)),
        )
        assertEquals(
            listOf(accountIdentity, memberIdentity),
            GroupProjector.identityDistinctMembers(listOf(accountIdentity, memberIdentity)),
        )
    }

    @Test
    fun duplicatedRosterStillClassifiesAsImplicitDm() {
        // The exact drift uniqueAdminCount guards against: one identity listed
        // twice with different hex casing must not turn a DM into a group.
        val members = listOf(member("ALICE00"), member("alice00"), member("bob0000"))
        assertTrue(implicitDm(members, active = "alice00", target = "bob0000"))
    }

    @Test
    fun duplicatedSelfRosterStillCountsAsSoleMember() {
        val members = listOf(member("ALICE00"), member("alice00"))
        assertTrue(GroupProjector.isSelfSoleMember(members, activeAccountIdHex = "alice00"))
        assertFalse(GroupProjector.isSelfSoleMember(members, activeAccountIdHex = "bob0000"))
    }

    /** One ownership rule: a peer-sourced selection or an image-less conversation lends a member's picture. */
    @Test
    fun ownsGroupPictureFollowsSelectionAndOwnImages() {
        val asset =
            AvatarAssetFfi(
                target = "group-image",
                reference = "group-image-reference",
                availability = AvatarAvailabilityFfi.READY,
                acquisition = AvatarAcquisitionStateFfi.IDLE,
                contentRevision = 1uL,
                byteCount = 1uL,
            )
        val withUrl = group().copy(avatarUrl = "https://img.example/group.png")
        assertFalse(GroupProjector.ownsGroupPicture(group(), selectedAsset = null, peerSourced = false))
        assertTrue(GroupProjector.ownsGroupPicture(group(), selectedAsset = asset, peerSourced = false))
        assertTrue(GroupProjector.ownsGroupPicture(withUrl, selectedAsset = null, peerSourced = false))
        assertTrue(GroupProjector.ownsGroupPicture(group().copy(imageHashHex = "ab"), null, peerSourced = false))
        assertFalse(GroupProjector.ownsGroupPicture(withUrl, selectedAsset = asset, peerSourced = true))
    }

    /** Only an encrypted, hash-pinned group image is member-pinned; a URL, alone or beside a hash, is not (#3373). */
    @Test
    fun onlyAnEncryptedGroupImageIsMemberPinned() {
        val url = "https://img.example/group.png"
        assertTrue(GroupProjector.pictureIsMemberPinned(group().copy(imageHashHex = "ab")))
        assertFalse(GroupProjector.pictureIsMemberPinned(group().copy(avatarUrl = url)))
        assertFalse(GroupProjector.pictureIsMemberPinned(group().copy(avatarUrl = url, imageHashHex = "ab")))
        assertFalse(GroupProjector.pictureIsMemberPinned(group()))
    }

    private fun implicitDm(
        members: List<AppGroupMemberRecordFfi>,
        name: String = "",
        active: String = "alice",
        target: String = "bob",
        equivalentTarget: (String) -> Boolean = { false },
    ) = GroupProjector.isImplicitDmWith(
        members = members,
        name = name,
        activeAccountIdHex = active,
        targetIdHex = target,
        equivalentTarget = equivalentTarget,
    )

    private fun titleFor(
        group: AppGroupRecordFfi,
        other: String? = null,
        memberCount: Int = 2,
        memberTitle: (String) -> String = { it },
    ) = GroupProjector.displayTitle(
        group = group,
        otherMemberAccount = other,
        memberCount = memberCount,
        memberTitle = memberTitle,
    )

    private fun admins(vararg ids: String) = group(admins = ids.toList())

    private fun member(
        memberId: String,
        account: String? = null,
        local: Boolean = false,
    ) = StateRecords.groupMember(memberIdHex = memberId, account = account, local = local)

    private fun group(
        admins: List<String> = emptyList(),
        name: String = "Test Group",
        pending: Boolean = false,
        welcomer: String? = null,
    ) = StateRecords.groupRecord(
        groupIdHex = "group",
        nostrGroupIdHex = "nostr",
        endpoint = "endpoint",
        name = name,
        description = "A group",
        admins = admins,
        relays = listOf("wss://relay.example"),
        pendingConfirmation = pending,
        welcomerAccountIdHex = welcomer,
    )
}
