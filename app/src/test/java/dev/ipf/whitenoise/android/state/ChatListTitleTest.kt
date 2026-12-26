package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatListItemTitle
import dev.ipf.whitenoise.android.core.selectedChatPresentationTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the five title cases the chat-list rows route through:
 *  1. Named group → the group's name.
 *  2. Unnamed 2-member group → the other member's resolved title.
 *  3. Unnamed 3+ member group → "Group of N people" copy.
 *  4. Pending invite → "Invite from <welcomer>" via welcomer fallback.
 *  5. A raw-hex projected title from the FFI does NOT override the
 *     local member-driven projection for an unnamed group.
 *
 * The chat-list helper itself is private to the UI surface, so these
 * tests exercise `GroupProjector.displayTitle` with the same inputs
 * `chatListItemFromProjection` feeds it. Case 5 also checks the
 * projection helper populates `otherMemberAccount` + `memberCount`
 * from a passed-in members snapshot.
 */
class ChatListTitleTest {
    private val copy =
        GroupTitleCopy(
            inviteFromFormat = "Invite from %1\$s",
            peopleCount = { count -> "Group of $count people" },
            unknownTitle = "Unknown",
            unnamedGroupTitle = "Unnamed test group",
            unavailableConversationTitle = "Unavailable test conversation",
        )

    /** A local nickname replaces the public DM title, then clearing it restores MDK's title. */
    @Test
    fun directRowPrefersPrivateNicknameOverSelectedPublicTitle() {
        val item =
            chatItem("dm", name = "", members = listOf(member("me-acc", true), member("peer-acc", false)))
                .copy(selectedPresentation = presentation(PresentationTextFfi.Literal("Jade Crane")))
        assertEquals(
            "Hermes",
            chatListItemTitle(item, { if (it == "peer-acc") "Hermes" else null }, { "Fallback" }, copy),
        )
        assertEquals(
            "Hermes",
            chatListItemTitle(item.copy(selectedPresentation = null), { "Hermes" }, { "Fallback" }, copy),
        )
        assertEquals("Jade Crane", chatListItemTitle(item, { null }, { "Fallback" }, copy))
        assertEquals("Jade Crane", chatListItemTitle(item, { " \u200b " }, { "Fallback" }, copy))
    }

    /** A two-member named group cannot borrow one member's private label. */
    @Test
    fun groupRowNeverUsesMembersPrivateNickname() {
        val item =
            chatItem("group", name = "Marmot Lab", members = listOf(member("me-acc", true), member("peer-acc", false)))
                .copy(selectedPresentation = presentation(PresentationTextFfi.Literal("Marmot Lab")))
        assertEquals("Marmot Lab", chatListItemTitle(item, { error("group nickname lookup") }, { "Fallback" }, copy))
    }

    /** A literal selected title is used directly after hostile-text sanitization. */
    @Test
    fun selectedLiteralTitleWinsWithoutProfileLookup() {
        assertEquals("Alice", selectedChatPresentationTitle(presentation(PresentationTextFfi.Literal("Alice")), copy))
    }

    /** Typed fallbacks remain localizable instead of leaking group identifiers. */
    @Test
    fun selectedFallbackTitlesUseHostCopy() {
        assertEquals(
            "Unnamed test group",
            selectedChatPresentationTitle(presentation(PresentationTextFfi.UnnamedGroup(4uL)), copy),
        )
        assertEquals(
            "Unavailable test conversation",
            selectedChatPresentationTitle(presentation(PresentationTextFfi.UnavailableConversation), copy),
        )
    }

    @Test
    fun namedGroupTitleWinsOverEverything() {
        val title =
            GroupProjector.displayTitle(
                group = group(name = "Marmot Lab"),
                otherMemberAccount = "peer-acc",
                memberCount = 7,
                memberTitle = { "Should Not Be Used" },
                copy = copy,
            )
        assertEquals("Marmot Lab", title)
    }

    @Test
    fun unnamedTwoMemberGroupShowsOtherMemberTitle() {
        val title =
            GroupProjector.displayTitle(
                group = group(name = ""),
                otherMemberAccount = "peer-acc",
                memberCount = 2,
                memberTitle = { id -> if (id == "peer-acc") "Alice" else "you" },
                copy = copy,
            )
        assertEquals("Alice", title)
    }

    @Test
    fun unnamedManyMemberGroupShowsGroupOfPeopleCopy() {
        val title =
            GroupProjector.displayTitle(
                group = group(name = ""),
                otherMemberAccount = "peer-acc",
                memberCount = 5,
                memberTitle = { "Should Not Be Used" },
                copy = copy,
            )
        assertEquals("Group of 5 people", title)
    }

    @Test
    fun whitespaceOnlyGroupNameRoutesThroughUnnamedPath() {
        // Locks the `isNotBlank()` contract: a name of pure whitespace
        // must not satisfy the named-group branch. Otherwise the title
        // would render as a blank string instead of the peer name.
        val title =
            GroupProjector.displayTitle(
                group = group(name = "   "),
                otherMemberAccount = "peer-acc",
                memberCount = 2,
                memberTitle = { id -> if (id == "peer-acc") "Alice" else "you" },
                copy = copy,
            )
        assertEquals("Alice", title)
    }

    @Test
    fun pendingInviteUsesWelcomerFallback() {
        val title =
            GroupProjector.displayTitle(
                group = group(name = "", pendingConfirmation = true, welcomer = "welcomer-acc"),
                otherMemberAccount = null,
                memberCount = 0,
                memberTitle = { id -> if (id == "welcomer-acc") "Bob" else "?" },
                copy = copy,
            )
        assertEquals("Invite from Bob", title)
    }

    @Test
    fun chatListProjectionTrustsLocalMembersOverRawHexTitle() {
        // Even when the FFI row's `title` is the raw group hex (the
        // exact failure mode the chat-list bug landed on), the
        // projection helper, fed a real members snapshot, must
        // populate `otherMemberAccount` + `memberCount = 2`. That's
        // what lets the local display projector return the peer's
        // title instead of the hex.
        val me = "me-acc"
        val peer = "peer-acc"
        val members = listOf(member(me, local = true), member(peer, local = false))
        val hexLikeTitle = "00deadbeef".repeat(6)
        val item =
            chatListItemFromProjection(
                row = row("test-group", hexLikeTitle),
                group = group(name = ""),
                activeAccountIdHex = me,
                members = members,
            )
        assertEquals(2, item.memberCount)
        assertEquals(peer, item.otherMemberAccount)
        val title =
            GroupProjector.displayTitle(
                group = item.group,
                otherMemberAccount = item.otherMemberAccount,
                memberCount = item.memberCount,
                memberTitle = { id -> if (id == peer) "Alice" else "Self" },
                copy = copy,
            )
        assertEquals("Alice", title)
    }

    @Test
    fun bothMembersLocallySignedInStillResolvesThePeerTitle() {
        // Two accounts signed in on the same device share a DM: both members
        // carry local = true. The peer must still resolve from memberIdHex
        // (active-account comparison), not collapse to the hex fallback.
        val me = "me-acc"
        val peer = "peer-acc"
        val item =
            chatListItemFromProjection(
                row = row(groupId = "test-group", rawTitle = "00deadbeef".repeat(6)),
                group = group(name = ""),
                activeAccountIdHex = me,
                members = listOf(member(me, local = true), member(peer, local = true)),
            )
        assertEquals(2, item.memberCount)
        assertEquals(peer, item.otherMemberAccount)
        val title =
            GroupProjector.displayTitle(
                group = item.group,
                otherMemberAccount = item.otherMemberAccount,
                memberCount = item.memberCount,
                memberTitle = { id -> if (id == peer) "Alice" else "Self" },
                copy = copy,
            )
        assertEquals("Alice", title)
    }

    @Test
    fun unresolvedRosterFallsBackToUnknownNeverGroupHex() {
        // When the peer can't be resolved (empty/unloaded roster — e.g. the
        // snapshot was cleared after a wipe), the title must degrade to the
        // Unknown copy, never the opaque group id hex.
        val groupId = "00deadbeef".repeat(6)
        val emptyRoster =
            GroupProjector.displayTitle(
                group = group(name = "", groupId = groupId),
                otherMemberAccount = null,
                memberCount = 0,
                memberTitle = { "unused" },
                copy = copy,
            )
        val twoMemberNoPeer =
            GroupProjector.displayTitle(
                group = group(name = "", groupId = groupId),
                otherMemberAccount = null,
                memberCount = 2,
                memberTitle = { "unused" },
                copy = copy,
            )
        assertEquals("Unknown", emptyRoster)
        assertEquals("Unknown", twoMemberNoPeer)
    }

    @Test
    fun sharedGroupsRequireLocalAndTargetMembersInSnapshot() {
        val me = "me-acc"
        val alice = "alice-acc"
        val bob = "bob-acc"
        val shared = chatItem("shared", name = "Shared", members = listOf(member(me, true), member(alice, false)))
        val missingTarget = chatItem("missing-target", name = "No Alice", members = listOf(member(me, true), member(bob, false)))
        val missingSelf = chatItem("missing-self", name = "No Me", members = listOf(member(alice, false), member(bob, false)))
        val noSnapshot = chatItem("no-snapshot", name = "Unknown", members = null)
        val matches = sharedChatListItemsWith(listOf(shared, missingTarget, missingSelf, noSnapshot), "ALICE-ACC", "ME-ACC")
        assertEquals(listOf("shared"), matches.map { it.group.groupIdHex })
    }

    @Test
    fun rowWithoutAvatarKeepsTheGroupRecordAvatarIdentity() {
        // A chat-list row arriving with no avatar payload is a transient
        // projection state, not an avatar removal — removal propagates through
        // the group record. The item must keep the last-known identity so a
        // resolved avatar never degrades to generated initials.
        val item =
            chatListItemFromProjection(
                row = row(groupId = "test-group", rawTitle = "Named"),
                group =
                    group(name = "Named").copy(
                        avatarUrl = "https://example.com/avatar.jpg",
                        imageHashHex = "hash-1234",
                    ),
                activeAccountIdHex = "me-acc",
                members = null,
            )
        assertEquals("https://example.com/avatar.jpg", item.group.avatarUrl)
        assertEquals("hash-1234", item.group.imageHashHex)
    }

    @Test
    fun explicitAuthoritativeGroupAvatarRemovalClearsTheIdentity() {
        val item =
            chatListItemFromProjection(
                row = row(groupId = "test-group", rawTitle = "Named"),
                group = group(name = "Named").copy(avatarUrl = null, imageHashHex = null),
                activeAccountIdHex = "me-acc",
                members = null,
            )
        assertNull(item.group.avatarUrl)
        assertNull(item.group.imageHashHex)
    }

    // --- fixtures ---

    private fun group(
        name: String,
        pendingConfirmation: Boolean = false,
        welcomer: String? = null,
        groupId: String = "test-group",
    ) = StateRecords.groupRecord(
        groupIdHex = groupId,
        endpoint = "endpoint",
        name = name,
        nostrGroupIdHex = "nostr-test-group",
        pendingConfirmation = pendingConfirmation,
        welcomerAccountIdHex = welcomer,
    )

    private fun chatItem(
        groupId: String,
        name: String,
        members: List<AppGroupMemberRecordFfi>?,
    ): ChatListItem =
        chatListItemFromProjection(
            row = row(groupId = groupId, rawTitle = name),
            group = group(name = name, groupId = groupId),
            activeAccountIdHex = "me-acc",
            members = members,
        )

    /** Builds a row whose member and preview fields can vary independently of title selection. */
    private fun row(
        groupId: String,
        rawTitle: String,
    ) = StateRecords.chatListRow(
        groupIdHex = groupId,
        title = rawTitle,
        lastMessage =
            StateRecords.chatListPreview(messageIdHex = "last-message", sender = "peer-acc", timelineAt = 1uL),
    )

    private fun member(
        accountIdHex: String,
        local: Boolean,
    ) = AppGroupMemberRecordFfi(memberIdHex = accountIdHex, account = if (local) accountIdHex else null, local = local)

    private fun presentation(title: PresentationTextFfi) =
        ConversationPresentationFfi(
            title = title,
            avatar = SelectedAvatarFfi.Placeholder("stable", PresentationSourceFfi.GROUP_FALLBACK),
            titleSource = PresentationSourceFfi.GROUP_FALLBACK,
            avatarSource = PresentationSourceFfi.GROUP_FALLBACK,
            peerId = null,
            resolution = PresentationResolutionFfi.FALLBACK,
        )

    private fun encryptedMedia() =
        StateRecords.encryptedMedia(
            defaultBlobEndpoints =
                listOf(AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.primal.net")),
        )
}
