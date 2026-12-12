package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.ProfileFieldValidation
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientNip05Verified
import java.util.Locale

private const val MIN_GROUP_ROSTER_SIGNAL_MEMBERS = 3

/**
 * Social proof and trust signals presented for a pending invitation before the user accepts.
 * Built strictly from already-available local state so unknown invites trigger no remote fetches.
 */
@Immutable
internal data class InviteTrustContext(
    val inviterName: String?,
    val inviterAccountIdHex: String?,
    val inviterShortNpub: String?,
    val inviterNip05: String?,
    val inviterNip05Verified: Boolean,
    val isInviterFollowed: Boolean,
    val sharedGroupCount: Int,
    val isGroupInvite: Boolean,
    val totalMemberCount: Int,
    val knownMemberCount: Int,
    val inviterAvatarSource: String? = null,
) {
    /** Whether the group roster trust signal applies (group invites with more than two total members). */
    val showsGroupRosterSignal: Boolean
        get() = isGroupInvite && totalMemberCount >= MIN_GROUP_ROSTER_SIGNAL_MEMBERS

    /** Number of group members other than self, used as the denominator for the roster trust signal. */
    val otherMemberCount: Int
        get() = (totalMemberCount - 1).coerceAtLeast(knownMemberCount)
}

/** Pure inputs for constructing an [InviteTrustContext] without Android or Compose dependencies. */
internal data class InviteTrustInputs(
    val inviterAccountIdHex: String?,
    val inviterName: String?,
    val inviterShortNpub: String?,
    val inviterNip05: String?,
    val inviterNip05ResolvedHex: String?,
    val isInviterFollowed: Boolean,
    val sharedGroupCount: Int,
    val isGroupInvite: Boolean,
    val selfAccountIdHex: String?,
    val currentGroupIdHex: String?,
    val memberAccountIdsHex: Collection<String>,
    val totalMemberCount: Int,
    val activeChats: List<ChatListItem>,
    val isAccountFollowed: (String) -> Boolean,
    val inviterAvatarSource: String? = null,
)

/** Builds a normalized [InviteTrustContext] from local roster, follow, and active-chat snapshots. */
internal fun buildInviteTrustContext(inputs: InviteTrustInputs): InviteTrustContext {
    val cleanNip05 = sanitizedInviteNip05(inputs.inviterNip05)
    val nip05Verified =
        recipientNip05Verified(
            declaredNip05 = cleanNip05,
            nip05ResolvedHex = inputs.inviterNip05ResolvedHex,
            resolvedHex = inputs.inviterAccountIdHex,
        )
    val activePeers =
        activeChatPeerHexes(
            activeChats = inputs.activeChats,
            selfAccountIdHex = inputs.selfAccountIdHex,
            excludeGroupIdHex = inputs.currentGroupIdHex,
        )
    val knownMembers =
        knownInviteMemberCount(
            memberAccountIdsHex = inputs.memberAccountIdsHex,
            selfAccountIdHex = inputs.selfAccountIdHex,
            isAccountFollowed = inputs.isAccountFollowed,
            activeChatPeers = activePeers,
        )
    return InviteTrustContext(
        inviterName = inputs.inviterName?.takeIf(String::isNotBlank),
        inviterAccountIdHex = inputs.inviterAccountIdHex?.takeIf(String::isNotBlank),
        inviterShortNpub = inputs.inviterShortNpub?.takeIf(String::isNotBlank),
        inviterNip05 = cleanNip05,
        inviterNip05Verified = nip05Verified,
        isInviterFollowed = inputs.isInviterFollowed,
        sharedGroupCount = inputs.sharedGroupCount.coerceAtLeast(0),
        isGroupInvite = inputs.isGroupInvite,
        totalMemberCount = inputs.totalMemberCount.coerceAtLeast(0),
        knownMemberCount = knownMembers,
        inviterAvatarSource = inputs.inviterAvatarSource,
    )
}

/** Collects lowercase hex pubkeys of people sharing at least one non-pending active chat with [selfAccountIdHex]. */
internal fun activeChatPeerHexes(
    activeChats: List<ChatListItem>,
    selfAccountIdHex: String?,
    excludeGroupIdHex: String? = null,
): Set<String> {
    if (selfAccountIdHex.isNullOrBlank()) return emptySet()
    val self = selfAccountIdHex.lowercase(Locale.ROOT)
    val excluded = excludeGroupIdHex?.lowercase(Locale.ROOT)
    val peers = linkedSetOf<String>()
    for (item in activeChats) {
        val eligible =
            !item.group.pendingConfirmation &&
                (excluded == null || !item.group.groupIdHex.equals(excluded, ignoreCase = true)) &&
                !item.removedFromGroup(self)
        val snapshot = item.memberSnapshot?.takeIf { eligible && it.containsAccount(self) } ?: continue
        for (member in snapshot.members) {
            val id = member.memberIdHex.trim().lowercase(Locale.ROOT)
            if (id.isNotEmpty() && id != self) peers.add(id)
        }
    }
    return peers
}

/** Counts distinct non-self members who are either followed or share an active chat. */
internal fun knownInviteMemberCount(
    memberAccountIdsHex: Collection<String>,
    selfAccountIdHex: String?,
    isAccountFollowed: (String) -> Boolean,
    activeChatPeers: Set<String>,
): Int {
    val self = selfAccountIdHex?.lowercase(Locale.ROOT)
    return memberAccountIdsHex
        .asSequence()
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() && it != self }
        .distinct()
        .count { hex -> isAccountFollowed(hex) || hex in activeChatPeers }
}

/** Validates a raw kind:0 NIP-05 string without asserting domain ownership. */
internal fun sanitizedInviteNip05(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    return trimmed.takeIf { it.isNotEmpty() && ProfileFieldValidation.isAcceptableNip05(it) }
}

/** Splits a verified NIP-05 address into `local@` and `domain` so the domain can be visually emphasized. */
internal fun splitNip05ForEmphasis(nip05: String): Pair<String, String>? {
    val trimmed = nip05.trim()
    val at = trimmed.lastIndexOf('@')
    return if (at in 1 until trimmed.lastIndex) {
        trimmed.substring(0, at + 1) to trimmed.substring(at + 1)
    } else {
        null
    }
}
