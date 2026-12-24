package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.isPeerSourced

data class GroupTitleCopy(
    val inviteFromFormat: String,
    val groupOfPeopleFormat: String,
    val unknownTitle: String,
    val soleMemberTitle: String = "Just you",
    val unnamedGroupTitle: String = "Unnamed group",
    val unavailableConversationTitle: String = "Conversation unavailable",
) {
    fun inviteFrom(name: String): String = String.format(inviteFromFormat, name)

    fun groupOfPeople(count: Int): String = String.format(groupOfPeopleFormat, count)

    companion object {
        val Default =
            GroupTitleCopy(
                inviteFromFormat = "Invite from %1\$s",
                groupOfPeopleFormat = "Group of %1\$d people",
                unknownTitle = "Unknown",
            )
    }
}

data class TranscriptSenderDecoration(
    val showName: Boolean,
    val showAvatar: Boolean,
)

object GroupProjector {
    private const val TranscriptSenderRunWindowSeconds = 180uL

    /** A two-person roster is the only shape that borrows a member's avatar. */
    private const val DIRECT_CHAT_MEMBER_COUNT = 2

    fun displayTitle(
        group: AppGroupRecordFfi,
        otherMemberAccount: String?,
        memberCount: Int,
        memberTitle: (String) -> String,
        copy: GroupTitleCopy = GroupTitleCopy.Default,
        conversationKind: ChatConversationKindFfi? = null,
        soleSelfMember: Boolean = false,
        selfAccountIdHex: String? = null,
    ): String =
        displayTitle(
            name = group.name,
            pendingInviteAccount = inviteAccount(group, otherMemberAccount, selfAccountIdHex),
            groupIdHex = group.groupIdHex,
            otherMemberAccount = otherMemberAccount?.takeUnless { it.equals(selfAccountIdHex, ignoreCase = true) },
            memberCount = memberCount,
            memberTitle = memberTitle,
            copy = copy,
            conversationKind = conversationKind,
            soleSelfMember = soleSelfMember,
        )

    /**
     * Title resolution from primitive parts, so callers without a full
     * [AppGroupRecordFfi] (e.g. the notification pipeline, which only has the
     * group id + members) resolve exactly the same title the chat list shows:
     * the group name when set, an invite line when pending, "Group of N people"
     * for larger unnamed groups, the other member for a pair, "Just you" for a
     * hydrated direct conversation whose peer has left, else an Unknown fallback —
     * never the group id hex, which is opaque to users.
     *
     * The group name is peer-supplied, so it is routed through
     * [ProfileSanitizer.displayName] (strip bidi overrides / zero-width and
     * other default-ignorable spoofing chars, NFKC-fold homoglyphs, cap the
     * length) like every other group-name surface (#980). A name that
     * sanitizes away entirely falls through to the unnamed fallbacks.
     */
    fun displayTitle(
        name: String,
        pendingInviteAccount: String?,
        groupIdHex: String,
        otherMemberAccount: String?,
        memberCount: Int,
        memberTitle: (String) -> String,
        copy: GroupTitleCopy = GroupTitleCopy.Default,
        conversationKind: ChatConversationKindFfi? = null,
        soleSelfMember: Boolean = false,
    ): String {
        ProfileSanitizer.displayName(name)?.let { return it }
        pendingInviteAccount?.takeIf { it.isNotBlank() }?.let { return copy.inviteFrom(memberTitle(it)) }
        if (memberCount > 2) return copy.groupOfPeople(memberCount)
        if (memberCount == 2) {
            otherMemberAccount?.takeIf { it.isNotBlank() }?.let { return memberTitle(it) }
        }
        if (conversationKind == ChatConversationKindFfi.DIRECT && memberCount == 1 && soleSelfMember) {
            return copy.soleMemberTitle
        }
        // An unresolved roster (e.g. a DM whose peer snapshot is still empty)
        // must not leak the opaque group id hex as a title.
        return copy.unknownTitle
    }

    /**
     * The account a pending invitation is shown as coming from: MDK's welcomer, else the other member. A welcomer
     * equal to [selfAccountIdHex] is one of the account's own devices passing the invitation on, which is not an
     * inviter to name, so the other member stands in or nobody is named. The other member is never the account
     * itself either, which a roster holding only the account's own devices would otherwise offer.
     */
    fun inviteAccount(
        group: AppGroupRecordFfi,
        otherMemberAccount: String?,
        selfAccountIdHex: String? = null,
    ): String? {
        if (!group.pendingConfirmation) return null
        val named = { account: String -> account.isNotBlank() && !account.equals(selfAccountIdHex, true) }
        return group.welcomerAccountIdHex?.takeIf(named) ?: otherMemberAccount?.takeIf(named)
    }

    /**
     * The peer account whose profile picture stands in for a 1:1 conversation's
     * avatar: the inviter while a welcome is pending, otherwise the lone
     * counterparty of an unnamed two-member chat. Null for multi-member or named
     * groups, which render their own group avatar instead. Shared by the
     * chat-list row and the conversation top bar so both surfaces resolve a DM's
     * avatar from the same rule (#837).
     */
    fun avatarAccount(
        group: AppGroupRecordFfi,
        otherMemberAccount: String?,
        memberCount: Int,
        selfAccountIdHex: String? = null,
    ): String? =
        inviteAccount(group, otherMemberAccount, selfAccountIdHex)
            ?: otherMemberAccount?.takeIf {
                !it.equals(selfAccountIdHex, ignoreCase = true) && isUnnamed(group.name) && memberCount == 2
            }

    /**
     * Seed of the color behind an open conversation's initials, matching its chat row: [avatarAccount], else MDK's
     * [selectedPeer] while the members of an unnamed direct chat are still loading, else the group.
     */
    fun avatarColorSeed(
        group: AppGroupRecordFfi,
        avatarAccount: String?,
        selectedPeer: String?,
        memberCount: Int,
    ): String =
        avatarAccount
            ?: selectedPeer?.takeIf { it.isNotBlank() && lendsPeerAvatar(group, memberCount) }
            ?: group.groupIdHex

    /**
     * Whether a member's own picture may stand in for this conversation's
     * avatar. MDK selects a peer profile image for two-person conversations,
     * but a named group must keep its own avatar (or its monogram) exactly as
     * the conversation header does, so a group created with a single
     * avatar-bearing contact never wears that contact's face in the chat list.
     * An unresolved roster counts as at most a pair so an unnamed direct chat
     * still shows the peer while its members load.
     */
    fun lendsPeerAvatar(
        group: AppGroupRecordFfi,
        memberCount: Int,
    ): Boolean = group.pendingConfirmation || (isUnnamed(group.name) && memberCount <= DIRECT_CHAT_MEMBER_COUNT)

    /**
     * Whether a group's own picture is its encrypted image, whose bytes a member pinned by hash, rather than a public
     * URL whose bytes its host serves (#3373). Only such a picture decodes in its conversation's worker; a group with
     * both, or with only a URL, decodes single-use.
     */
    fun pictureIsMemberPinned(group: AppGroupRecordFfi): Boolean {
        val hashPinned = !group.imageHashHex.isNullOrBlank()
        return hashPinned && group.avatarUrl.isNullOrBlank()
    }

    /**
     * Whether the conversation presents an image of its own. A peer-sourced selection, or a conversation
     * with no selected asset, avatar URL or image hash, borrows a member's picture instead; only then may a
     * viewer's private contact picture stand in for it. Every surface shares this one rule.
     */
    fun ownsGroupPicture(
        group: AppGroupRecordFfi,
        selectedAsset: AvatarAssetFfi?,
        peerSourced: Boolean,
    ): Boolean =
        !peerSourced &&
            (selectedAsset != null || !group.avatarUrl.isNullOrBlank() || !group.imageHashHex.isNullOrBlank())

    /** [ownsGroupPicture] over a chat-list row's selected presentation and asset. */
    fun ownsGroupPicture(item: ChatListItem): Boolean =
        ownsGroupPicture(
            item.group,
            item.selectedAvatarAsset,
            item.selectedPresentation?.avatarSource?.isPeerSourced() == true,
        )

    fun otherMemberAccount(
        members: List<AppGroupMemberRecordFfi>,
        activeAccountIdHex: String?,
    ): String? {
        // memberIdHex is the Nostr pubkey/account id; account is a local label.
        val active = activeAccountIdHex?.takeIf { it.isNotBlank() }
        if (active != null) {
            members
                .firstOrNull { member ->
                    member.memberIdHex.isNotBlank() && !member.memberIdHex.equals(active, ignoreCase = true)
                }?.memberIdHex
                ?.let { return it }
        }
        return members.firstOrNull { !it.local && it.memberIdHex.isNotBlank() }?.memberIdHex
            ?: members.firstOrNull { it.memberIdHex.isNotBlank() }?.memberIdHex
    }

    fun shouldShowTranscriptSenderAvatar(
        isDm: Boolean,
        mine: Boolean,
        hideSenderAvatars: Boolean = false,
    ): Boolean = !mine && !isDm && !hideSenderAvatars

    /**
     * Whether the transcript should use the compact two-party presentation.
     *
     * This is deliberately separate from [isDm]: an MLS group remains a group
     * for titles, permissions, settings, notifications, and lifecycle even
     * when its latest stable roster contains only two people. A restored
     * last-known roster may preserve this presentation through hydration, but
     * an unresolved roster with no stable member count cannot enable it.
     */
    fun usesDirectTranscriptChrome(
        isDirectConversation: Boolean,
        memberCount: Int,
        memberCountStable: Boolean,
    ): Boolean = isDirectConversation || (memberCountStable && memberCount == 2)

    fun transcriptSenderDecoration(
        isDm: Boolean,
        mine: Boolean,
        sameSenderAsOlderBubble: Boolean,
        sameSenderAsNewerBubble: Boolean,
        hideSenderAvatars: Boolean = false,
    ): TranscriptSenderDecoration {
        val showSenderIdentity = !mine && !isDm
        return TranscriptSenderDecoration(
            showName = showSenderIdentity && !sameSenderAsOlderBubble,
            showAvatar = showSenderIdentity && !hideSenderAvatars && !sameSenderAsNewerBubble,
        )
    }

    fun messagesShareTranscriptSenderRun(
        firstSender: String,
        firstRecordedAt: ULong,
        secondSender: String,
        secondRecordedAt: ULong,
        sameDay: Boolean,
    ): Boolean {
        val elapsed =
            if (firstRecordedAt >= secondRecordedAt) {
                firstRecordedAt - secondRecordedAt
            } else {
                secondRecordedAt - firstRecordedAt
            }
        return sameDay &&
            firstSender.equals(secondSender, ignoreCase = true) &&
            elapsed <= TranscriptSenderRunWindowSeconds
    }

    /**
     * A conversation is a DM when it has exactly two members **and** no group
     * name. A named two-member group is still a group, and anything larger is
     * always a group regardless of name. (The core's canonical `isDm` isn't
     * exposed on the group/chat-list records, so classify from the fields we
     * have — the same name/headcount signals [displayTitle] already uses.)
     */
    fun isDm(
        memberCount: Int,
        name: String,
    ): Boolean = memberCount == 2 && isUnnamed(name)

    /**
     * The engine's projected conversation kind when it has decided, falling
     * back to the name/headcount heuristic for UNKNOWN or unprojected rows.
     */
    fun isDm(
        conversationKind: ChatConversationKindFfi?,
        memberCount: Int,
        name: String,
    ): Boolean =
        when (conversationKind) {
            ChatConversationKindFfi.DIRECT -> true
            ChatConversationKindFfi.GROUP -> false
            ChatConversationKindFfi.UNKNOWN, null -> isDm(memberCount, name)
        }

    /**
     * Whether a peer-supplied group [name] should be treated as absent — the
     * "unnamed" signal DM classification and avatar resolution key off. Uses
     * the same [ProfileSanitizer.displayName] policy [displayTitle] applies, so
     * a name that sanitizes away entirely (e.g. only zero-width / bidi
     * default-ignorable chars) reads as unnamed everywhere instead of diverging
     * from the rendered title. A raw `name.isBlank()` would miss those
     * non-whitespace-but-invisible names.
     */
    internal fun isUnnamed(name: String): Boolean = ProfileSanitizer.displayName(name) == null

    /**
     * True when [members] is an implicit DM between the active account and
     * [targetIdHex] (npub or hex), as the Start-DM resolver requires (#825).
     *
     * All three must hold, read from *current* MLS state, never a historical
     * snapshot:
     * - the group has no custom [name] (it still presents as an implicit DM;
     *   a renamed two-person conversation is a group, not a DM);
     * - the active account is still a member;
     * - the currently-active roster is exactly `{me, target}`.
     *
     * So a conversation the target was removed from (roster now `{me}`), or one
     * that was renamed, never matches — Start-DM must open a fresh DM instead
     * of landing in the stale group. [equivalentTarget] resolves the peer's
     * account id against the target in whatever form it was pasted (the peer is
     * stored as hex; the target may be an npub), mirroring [otherMemberAccount]'s
     * hex/npub comparison at the call site.
     */
    fun isImplicitDmWith(
        members: List<AppGroupMemberRecordFfi>,
        name: String,
        activeAccountIdHex: String?,
        targetIdHex: String,
        equivalentTarget: (other: String) -> Boolean,
    ): Boolean {
        if (targetIdHex.isBlank()) return false
        if (!isDm(memberCount = uniqueMemberCount(members), name = name)) return false
        if (!members.any { isActiveAccountMember(it, activeAccountIdHex) }) return false
        val other = otherMemberAccount(members, activeAccountIdHex)?.takeIf { it.isNotBlank() } ?: return false
        return other.equals(targetIdHex, ignoreCase = true) || equivalentTarget(other)
    }

    fun memberRef(member: AppGroupMemberRecordFfi): String = member.account?.takeIf { it.isNotBlank() } ?: member.memberIdHex

    fun isAdmin(
        group: AppGroupRecordFfi,
        member: AppGroupMemberRecordFfi,
    ): Boolean {
        val ref = memberRef(member)
        // Case-insensitive: hex casing can drift between admins and member ids.
        return isAdminRef(group, ref) || isAdminRef(group, member.memberIdHex)
    }

    fun isAdminRef(
        group: AppGroupRecordFfi,
        accountIdHex: String?,
    ): Boolean {
        val id = accountIdHex?.takeIf { it.isNotBlank() } ?: return false
        return group.admins.any { it.equals(id, ignoreCase = true) }
    }

    /**
     * Number of distinct admins, compared case-insensitively. The admin list
     * can carry the same identity twice with hex-casing drift (the same drift
     * [isAdminRef] already guards against); a raw `admins.size` would then
     * misread a sole admin as two and unlock leave/transfer gates that should
     * stay closed.
     */
    internal fun uniqueAdminCount(group: AppGroupRecordFfi): Int =
        group.admins
            .asSequence()
            .filter { it.isNotBlank() }
            .map { it.lowercase() }
            .distinct()
            .count()

    /** One display/action row per proven identity; blank identities remain distinct. */
    fun identityDistinctMembers(members: List<AppGroupMemberRecordFfi>): List<AppGroupMemberRecordFfi> {
        val identityIndexes = HashMap<String, Int>()
        val distinct = ArrayList<AppGroupMemberRecordFfi>(members.size)
        members.forEach { member ->
            val identity =
                member.memberIdHex
                    .takeIf { it.isNotBlank() }
                    ?.let { "member:${it.lowercase()}" }
                    ?: member.account
                        ?.takeIf { it.isNotBlank() }
                        ?.let { "account:${it.lowercase()}" }
            val existingIndex = identity?.let(identityIndexes::get)
            if (existingIndex == null) {
                if (identity != null) identityIndexes[identity] = distinct.size
                distinct += member
            } else {
                val existing = distinct[existingIndex]
                distinct[existingIndex] =
                    existing.copy(
                        account = existing.account?.takeIf { it.isNotBlank() } ?: member.account,
                        local = existing.local || member.local,
                    )
            }
        }
        return distinct
    }

    /**
     * Number of distinct members, compared case-insensitively — the member
     * mirror of [uniqueAdminCount]. A roster snapshot can carry the same
     * identity in multiple MLS leaves; a raw `members.size` then counts a
     * 2-member DM as 3 and misclassifies it as a group (title, avatar, and
     * Start-DM routing all key off this count). Members with no id at all are
     * counted individually rather than collapsed.
     */
    fun uniqueMemberCount(members: List<AppGroupMemberRecordFfi>): Int = identityDistinctMembers(members).size

    /**
     * True iff [member] is the currently active account on this device.
     *
     * Distinct from [AppGroupMemberRecordFfi.local], which Marmot sets to true
     * when ANY account on this device matches the member identity. With
     * multi-account installs that broader flag mis-identifies other local
     * accounts as "self" and hides admin actions on rows that should be
     * manageable.
     */
    fun isActiveAccountMember(
        member: AppGroupMemberRecordFfi,
        activeAccountIdHex: String?,
    ): Boolean {
        val active = activeAccountIdHex?.takeIf { it.isNotBlank() } ?: return false
        // memberIdHex is the MLS seat id and can differ from the Nostr account id
        // carried in `account`; mirror [isAdmin]'s memberRef matching (#1171).
        return member.memberIdHex.equals(active, ignoreCase = true) ||
            memberRef(member).equals(active, ignoreCase = true)
    }

    /**
     * True when the live roster holds exactly one member and that member is the
     * active account (issue #811). In this state a Leave/Delete has no one to
     * coordinate an MLS commit with, so callers convert the action to local
     * cleanup instead of attempting a normal MLS leave commit — and bypass the
     * sole-admin "transfer admin first" block, since a sole member orphans no
     * one regardless of admin status. Decided from the live roster (not a
     * cached member count) so a stale count can't misroute the action.
     */
    fun isSelfSoleMember(
        members: List<AppGroupMemberRecordFfi>,
        activeAccountIdHex: String?,
    ): Boolean =
        uniqueMemberCount(members) == 1 &&
            members.any { isActiveAccountMember(it, activeAccountIdHex) }

    /**
     * Whether Leave/Delete should dissolve the group with a local wipe instead
     * of attempting an MLS leave commit (issues #811 / #1171). This requires an
     * authoritative live roster containing exactly the active account; cached
     * counts or snapshots can be stale and must not choose the local-wipe path.
     */
    fun shouldDissolveAsSoleMember(
        roster: List<AppGroupMemberRecordFfi>?,
        activeAccountIdHex: String?,
    ): Boolean = roster != null && isSelfSoleMember(roster, activeAccountIdHex)

    /**
     * The roster with the active account dropped. Used on a successful leave
     * to rewrite the cached member snapshot synchronously, so re-opening the
     * just-left group seeds a snapshot that no longer places self in the group
     * (issue #545). A blank [activeAccountIdHex] leaves the roster untouched —
     * [isActiveAccountMember] never matches a blank id, so there is nothing to
     * remove.
     */
    fun membersWithoutActiveAccount(
        members: List<AppGroupMemberRecordFfi>,
        activeAccountIdHex: String?,
    ): List<AppGroupMemberRecordFfi> = members.filterNot { isActiveAccountMember(it, activeAccountIdHex) }

    /**
     * Whether the active account should be treated as a member of [members].
     *
     * [selfLeft] is the controller's authoritative local self-leave latch
     * (issue #787): once a self-leave (or engine eviction) is observed, the
     * answer is false even if a transient roster round-trip still lists self,
     * because that roster predates the engine eviction landing locally. While
     * the latch is clear this is just [isActiveAccountMember] over the roster.
     */
    fun isSelfStillMember(
        members: List<AppGroupMemberRecordFfi>,
        activeAccountIdHex: String?,
        selfLeft: Boolean,
    ): Boolean = !selfLeft && members.any { isActiveAccountMember(it, activeAccountIdHex) }

    /**
     * The roster to commit from an authoritative group-details round-trip,
     * honouring the local self-leave latch (issue #787). When [selfLeft] is
     * set, self is stripped so a details read that still predates the engine
     * eviction cannot re-add self (reviving the member count and composer right
     * after a leave). Otherwise the roster is taken as-is.
     */
    fun rosterHonoringSelfLeft(
        members: List<AppGroupMemberRecordFfi>,
        activeAccountIdHex: String?,
        selfLeft: Boolean,
    ): List<AppGroupMemberRecordFfi> = if (selfLeft) membersWithoutActiveAccount(members, activeAccountIdHex) else members

    fun canLeaveGroup(
        group: AppGroupRecordFfi,
        activeAccountIdHex: String?,
        memberCount: Int,
    ): Boolean {
        if (!isAdminRef(group, activeAccountIdHex)) return true
        // A sole admin who is also the only remaining member can always leave:
        // dissolving the group orphans no one. Without this they'd be stuck.
        if (memberCount <= 1) return true
        return uniqueAdminCount(group) > 1
    }

    fun requiresSelfDemoteBeforeLeave(
        group: AppGroupRecordFfi,
        activeAccountIdHex: String?,
        memberCount: Int,
    ): Boolean {
        // No one to hand admin to when you're the only member — just leave.
        if (memberCount <= 1) return false
        return isAdminRef(group, activeAccountIdHex)
    }

    /**
     * Which leave-confirmation flow the group-settings "Leave group" action
     * should present for the active account, derived purely from the group
     * record + headcount so it can be unit-tested without Compose. The three
     * cases (issue #416) are mutually exclusive:
     *
     * - [LeaveAction.SoleMemberDeletesGroup]: the active account is the only
     *   member, so leaving dissolves the group entirely. Takes precedence over
     *   the admin gate — a sole member orphans no one even if they're admin.
     * - [LeaveAction.SoleAdminMustTransfer]: the active account is the only
     *   admin of a group that still has other members. Leaving would strand the
     *   group with no admin, so the flow blocks the leave and asks the user to
     *   transfer admin first. Lines up with [canLeaveGroup] returning false.
     * - [LeaveAction.Standard]: an ordinary leave — either a non-admin, or an
     *   admin in a group that retains at least one other admin.
     */
    fun leaveAction(
        group: AppGroupRecordFfi,
        activeAccountIdHex: String?,
        memberCount: Int,
    ): LeaveAction {
        // Sole member wins over the admin gate: dissolving a one-person group
        // strands no one, so it's always a (destructive) leave, never a
        // transfer-admin block. Mirrors canLeaveGroup's memberCount <= 1 branch.
        if (memberCount <= 1) return LeaveAction.SoleMemberDeletesGroup
        if (isAdminRef(group, activeAccountIdHex) && uniqueAdminCount(group) <= 1) {
            return LeaveAction.SoleAdminMustTransfer
        }
        return LeaveAction.Standard
    }

    /**
     * True when revoking [member]'s admin rights would leave a group that
     * still has other members with no admin at all. The engine refuses such a
     * demote (`WouldRemoveLastAdmin` / `AdminDepletion`); the UI mirrors the
     * check so it can offer "Transfer admin first" instead of letting the call
     * fail. A single-member group is exempt: dissolving it orphans no one.
     */
    fun revokeWouldDepleteAdmins(
        group: AppGroupRecordFfi,
        member: AppGroupMemberRecordFfi,
        memberCount: Int,
    ): Boolean {
        if (!isAdmin(group, member)) return false
        if (memberCount <= 1) return false
        // Only this member is left holding admin, so demoting them empties it.
        return uniqueAdminCount(group) <= 1
    }

    /**
     * True when [member] is a valid recipient for a "Transfer admin" (grant +
     * step down) initiated by the active account. The target must be another
     * member who is not already an admin, and the active account must itself
     * be an admin (only admins can change the admin list).
     */
    fun canTransferAdminTo(
        group: AppGroupRecordFfi,
        member: AppGroupMemberRecordFfi,
        activeAccountIdHex: String?,
    ): Boolean {
        if (!isAdminRef(group, activeAccountIdHex)) return false
        if (isActiveAccountMember(member, activeAccountIdHex)) return false
        return !isAdmin(group, member)
    }

    /**
     * True when the active account is the *sole* admin of a group that still
     * has other members. Such an admin is trapped — they cannot revoke their
     * own admin rights or leave without first handing admin to someone else
     * (issue #417 / #46). The UI uses this to surface the "Transfer admin"
     * entry point from the otherwise-blocked revoke and leave paths.
     */
    fun isSoleAdminWithOtherMembers(
        group: AppGroupRecordFfi,
        activeAccountIdHex: String?,
        memberCount: Int,
    ): Boolean {
        if (!isAdminRef(group, activeAccountIdHex)) return false
        if (memberCount <= 1) return false
        return uniqueAdminCount(group) <= 1
    }
}

/**
 * The leave-confirmation variant the group-settings screen should show.
 * See [GroupProjector.leaveAction].
 */
enum class LeaveAction {
    Standard,
    SoleAdminMustTransfer,
    SoleMemberDeletesGroup,
}
