package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Immutable
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientNip05Verified
import dev.ipf.whitenoise.android.ui.profile.PersonSharedGroups
import java.util.Locale

private const val MIN_GROUP_ROSTER_SIGNAL_MEMBERS = 3
private const val TWO_PART_SUFFIX_COUNTRY_CODE_LENGTH = 2
private const val ROOT_DOMAIN_MIN_LABELS = 2
private const val TWO_PART_SUFFIX_DOMAIN_LABELS = 3
private val SECOND_LEVEL_PUBLIC_LABELS =
    setOf("ac", "co", "com", "edu", "gov", "mil", "ne", "net", "or", "org")

/**
 * Social proof and trust signals presented for a pending invitation before the user accepts.
 * Built strictly from already-available local state so unknown invites trigger no remote fetches.
 *
 * Nullable [isInviterFollowed], [sharedGroupCount] and [knownMemberCount] distinguish an unknown/incomplete local
 * read (omitted from the card) from a verified negative answer.
 */
@Immutable
internal data class InviteTrustContext(
    val inviterName: String?,
    val inviterAccountIdHex: String?,
    val inviterShortNpub: String?,
    val inviterNip05: String?,
    val inviterNip05Verified: Boolean,
    val isInviterFollowed: Boolean?,
    val sharedGroupCount: Int?,
    val isGroupInvite: Boolean,
    val totalMemberCount: Int,
    val knownMemberCount: Int?,
    val inviterAvatarSource: String? = null,
    val inviterPublishedName: String? = null,
) {
    /** Whether the group roster trust signal applies (counted group invites with more than two total members). */
    val showsGroupRosterSignal: Boolean
        get() = isGroupInvite && knownMemberCount != null && totalMemberCount >= MIN_GROUP_ROSTER_SIGNAL_MEMBERS

    /** Number of group members other than self, used as the denominator for the roster trust signal. */
    val otherMemberCount: Int
        get() = (totalMemberCount - 1).coerceAtLeast(knownMemberCount ?: 0)
}

/** Pure inputs for constructing an [InviteTrustContext] without Android or Compose dependencies. */
internal data class InviteTrustInputs(
    val inviterAccountIdHex: String?,
    val inviterName: String?,
    val inviterShortNpub: String?,
    val inviterNip05: String?,
    val inviterNip05ResolvedHex: String?,
    val isInviterFollowed: Boolean?,
    val sharedGroupCount: Int?,
    val isGroupInvite: Boolean,
    val selfAccountIdHex: String?,
    val currentGroupIdHex: String?,
    val memberAccountIdsHex: Collection<String>,
    val totalMemberCount: Int,
    val activeChats: List<ChatListItem>,
    val isAccountFollowed: (String) -> Boolean,
    val activeChatsSettled: Boolean = true,
    val inviterAvatarSource: String? = null,
    val inviterPublishedName: String? = null,
)

/** Builds a normalized [InviteTrustContext] from local roster, follow, and active-chat snapshots. */
internal fun buildInviteTrustContext(inputs: InviteTrustInputs): InviteTrustContext {
    val cleanNip05 = sanitizedInviteNip05(inputs.inviterNip05)
    val inviterHex = inputs.inviterAccountIdHex?.takeIf(String::isNotBlank)
    val nip05Verified =
        recipientNip05Verified(
            declaredNip05 = cleanNip05,
            nip05ResolvedHex = inputs.inviterNip05ResolvedHex,
            resolvedHex = inviterHex,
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
        inviterAccountIdHex = inviterHex,
        inviterShortNpub = inputs.inviterShortNpub?.takeIf(String::isNotBlank),
        inviterNip05 = cleanNip05,
        inviterNip05Verified = nip05Verified,
        isInviterFollowed = if (inviterHex != null) inputs.isInviterFollowed else null,
        sharedGroupCount = if (inviterHex != null) inputs.sharedGroupCount?.coerceAtLeast(0) else null,
        isGroupInvite = inputs.isGroupInvite,
        totalMemberCount = inputs.totalMemberCount.coerceAtLeast(0),
        knownMemberCount = knownMembers.takeIf { inputs.activeChatsSettled },
        inviterAvatarSource = inputs.inviterAvatarSource,
        inviterPublishedName = inputs.inviterPublishedName?.takeIf(String::isNotBlank),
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

/** Maps a [PersonSharedGroups] snapshot to a count, or null when zero groups could reflect an incomplete read. */
internal fun resolvedSharedGroupCount(sharedGroups: PersonSharedGroups?): Int? =
    when {
        sharedGroups == null -> null
        sharedGroups.groups.isNotEmpty() -> sharedGroups.groups.size
        sharedGroups.incomplete -> null
        else -> 0
    }

/** Validates a raw kind:0 NIP-05 string without asserting domain ownership. */
internal fun sanitizedInviteNip05(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    return trimmed.takeIf(Nip05Address::isDeclared)
}

/**
 * Resolves a pending invite's NIP-05 strictly from the in-memory cache for every inviter
 * (followed or not), so viewing an unaccepted invite never triggers an automatic HTTPS lookup.
 */
internal fun resolveInviteNip05FromCacheOnly(
    cleanNip05: String?,
    peekCached: (String) -> String? = Nip05Resolver::peekCached,
): String? = cleanNip05?.let(peekCached)

/**
 * Splits a verified NIP-05 address into a muted prefix (non-root local part and any subdomains)
 * and the emphasized registrable root domain (last two labels, or last three for common
 * two-part country-code suffixes such as `.co.uk`).
 */
internal fun splitNip05ForEmphasis(nip05: String): Pair<String, String>? {
    val trimmed = nip05.trim()
    val at = trimmed.lastIndexOf('@')
    if (at !in 1 until trimmed.lastIndex) return null
    val host = trimmed.substring(at + 1)
    val localPrefix = Nip05Address.forDisplay(trimmed).removeSuffix(host)
    val labels = host.split('.')
    val tld = labels.last().lowercase(Locale.ROOT)
    val secondLevel = labels.getOrNull(labels.lastIndex - 1)?.lowercase(Locale.ROOT)
    val twoPartSuffix =
        labels.size >= TWO_PART_SUFFIX_DOMAIN_LABELS &&
            tld.length == TWO_PART_SUFFIX_COUNTRY_CODE_LENGTH &&
            secondLevel in SECOND_LEVEL_PUBLIC_LABELS
    val rootLabelCount = if (twoPartSuffix) TWO_PART_SUFFIX_DOMAIN_LABELS else ROOT_DOMAIN_MIN_LABELS
    val splitIndex = (labels.size - rootLabelCount).coerceAtLeast(0)
    val subdomainPrefix =
        if (splitIndex > 0) labels.subList(0, splitIndex).joinToString(".") + "." else ""
    val rootDomain = labels.subList(splitIndex, labels.size).joinToString(".")
    return (localPrefix + subdomainPrefix) to rootDomain
}
