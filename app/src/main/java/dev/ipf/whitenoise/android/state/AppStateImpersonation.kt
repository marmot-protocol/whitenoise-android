package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.ImpersonationDetector
import dev.ipf.whitenoise.android.core.ImpersonationSkeleton
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.core.LookalikeMatch
import dev.ipf.whitenoise.android.core.TrustedContactReference
import java.util.Locale

private val lookalikeDismissalLock = Any()
private var lookalikeDismissalHolder: Pair<Context, LookalikeDismissalPreferences>? = null

/** Process-wide local dismissal store for lookalike impersonation caution notices. */
internal val WhiteNoiseAppState.lookalikeDismissalPreferences: LookalikeDismissalPreferences
    get() =
        synchronized(lookalikeDismissalLock) {
            lookalikeDismissalHolder?.takeIf { it.first === appContext }?.second
                ?: LookalikeDismissalPreferences(appContext).also {
                    lookalikeDismissalHolder = appContext to it
                }
        }

/** Inputs for evaluating whether an unknown sender mimics one of the viewer's trusted contacts. */
internal data class ImpersonationDetectionInput(
    val accountRef: String?,
    val candidateHex: String?,
    val labels: List<String>,
    val nip05: String? = null,
    val followedAccountIds: Set<String> = emptySet(),
    val dismissedSnapshot: Set<String> = emptySet(),
    val chatItemsSnapshot: List<ChatListItem>? = null,
)

/** Compose-level request for evaluating a candidate against the active account's trusted contacts. */
internal data class LookalikeMatchRequest(
    val appState: WhiteNoiseAppState,
    val accountRef: String?,
    val candidateHex: String?,
    val candidateLabels: List<String>,
    val candidateNip05: String? = null,
)

/** Local trusted references and canonical trusted account IDs used by [ImpersonationDetector]. */
internal data class TrustedContactIndex(
    val references: List<TrustedContactReference>,
    val accountIds: Set<String>,
)

/** Local cached profile summary for a single peer, read without network or FFI calls. */
internal data class CachedPeerProfile(
    val displayName: String? = null,
    val name: String? = null,
    val cachedTitle: String? = null,
    val nip05: String? = null,
)

/**
 * Evaluates [input] locally against saved nicknames, active DM peers, and 1-hop follows without network calls.
 * Safe to invoke on a background dispatcher once [ImpersonationDetectionInput.chatItemsSnapshot] is captured.
 */
internal fun WhiteNoiseAppState.detectLookalikeImpersonation(input: ImpersonationDetectionInput): LookalikeMatch? {
    val accountRef = input.accountRef?.trim()?.takeIf(String::isNotEmpty)
    val candidateHex =
        input.candidateHex
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf(String::isNotEmpty)
    return if (accountRef == null || candidateHex == null) {
        null
    } else {
        val trusted = collectTrustedContactIndex(accountRef, input.followedAccountIds, input.chatItemsSnapshot)
        val cachedCandidateProfile = profiles.cachedUserProfile(candidateHex)
        val candidateRawDisplayName = cachedCandidateProfile?.displayName?.trim()?.takeIf(String::isNotEmpty)
        val candidateRawName = cachedCandidateProfile?.name?.trim()?.takeIf(String::isNotEmpty)
        val candidateLabels =
            buildList {
                addAll(input.labels)
                candidateRawDisplayName?.let(::add)
                candidateRawName?.let(::add)
                if (candidateRawDisplayName == null && candidateRawName == null) {
                    profiles.cachedDisplayName(candidateHex)?.let(::add)
                }
            }
        val candidateNip05 = input.nip05 ?: cachedCandidateProfile?.nip05
        val dismissedPairs = lookalikeDismissalPreferences.dismissedPairs(accountRef, input.dismissedSnapshot)
        ImpersonationDetector.detect(
            candidate = LookalikeCandidate(candidateHex, candidateLabels, candidateNip05),
            trustedContacts = trusted.references,
            trustedAccountIds = trusted.accountIds,
            dismissedPairs = dismissedPairs,
        )
    }
}

/** Persists a caution dismissal for `(candidateHex, matchedHex)` under [accountRef]. */
internal fun WhiteNoiseAppState.dismissLookalikeWarning(
    accountRef: String?,
    candidateHex: String?,
    matchedHex: String?,
) {
    lookalikeDismissalPreferences.dismiss(accountRef, candidateHex, matchedHex)
}

/** Collects local trusted contacts across nicknames, active DMs, and 1-hop follows for [accountRef]. */
internal fun WhiteNoiseAppState.collectTrustedContactIndex(
    accountRef: String,
    followedAccountIds: Set<String>,
    chatItemsSnapshot: List<ChatListItem>? = null,
): TrustedContactIndex {
    val ownIds = accounts.mapTo(hashSetOf()) { it.accountIdHex.trim().lowercase(Locale.ROOT) }
    val nicknames = contactPictureStore.records.allNicknames(accountRef)
    val chats =
        chatItemsSnapshot ?: chatsController
            ?.takeIf { it.boundAccountRef == accountRef }
            ?.let { it.items + it.archivedItems }
            .orEmpty()
    return buildTrustedContactIndex(
        ownAccountIds = ownIds,
        nicknames = nicknames,
        chatItems = chats,
        followedAccountIds = followedAccountIds,
        profileLookup = { peerHex -> cachedPeerProfile(profiles.cachedUserProfile(peerHex), peerHex) },
    )
}

/** Pure builder combining own accounts, saved nicknames, accepted DM peers, and 1-hop follows. */
internal fun buildTrustedContactIndex(
    ownAccountIds: Set<String>,
    nicknames: Map<String, String>,
    chatItems: List<ChatListItem>,
    followedAccountIds: Set<String>,
    profileLookup: (String) -> CachedPeerProfile?,
): TrustedContactIndex {
    val normalizedOwnIds = ownAccountIds.mapNotNullTo(hashSetOf()) { it.trim().lowercase(Locale.ROOT).ifEmpty { null } }
    val normalizedNicknames =
        LinkedHashMap<String, String>().apply {
            nicknames.forEach { (rawHex, label) ->
                val hex = rawHex.trim().lowercase(Locale.ROOT)
                val trimmed = label.trim()
                if (hex.isNotEmpty() && hex !in normalizedOwnIds && trimmed.isNotEmpty()) put(hex, trimmed)
            }
        }
    val activeDmPeers = activeDirectMessagePeers(chatItems, normalizedOwnIds)
    val normalizedFollows =
        followedAccountIds.mapNotNullTo(hashSetOf()) { raw ->
            raw.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() && it !in normalizedOwnIds }
        }

    val trustedIds = hashSetOf<String>()
    trustedIds.addAll(normalizedOwnIds)
    trustedIds.addAll(normalizedNicknames.keys)
    trustedIds.addAll(activeDmPeers)
    trustedIds.addAll(normalizedFollows)

    val knownPeers = LinkedHashSet<String>()
    knownPeers.addAll(normalizedNicknames.keys)
    knownPeers.addAll(activeDmPeers)
    knownPeers.addAll(normalizedFollows)

    val references =
        knownPeers.mapNotNull { peerHex ->
            buildTrustedReference(
                peerHex = peerHex,
                nickname = normalizedNicknames[peerHex],
                isActiveDm = peerHex in activeDmPeers,
                profile = profileLookup(peerHex),
            )
        }
    return TrustedContactIndex(references, trustedIds)
}

/** Extracts lowercase hex peer IDs from accepted, non-terminal direct messages, excluding [ownIds]. */
internal fun activeDirectMessagePeers(
    chatItems: List<ChatListItem>,
    ownIds: Set<String>,
): Set<String> {
    val peers = hashSetOf<String>()
    chatItems.forEach { item ->
        if (item.isAcceptedDirectMessage()) {
            val peer =
                (item.otherMemberAccount ?: item.presentationOtherMemberAccount)
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
            if (!peer.isNullOrEmpty() && peer !in ownIds) {
                peers.add(peer)
            }
        }
    }
    return peers
}

/** Builds a [TrustedContactReference] merging saved nickname, cached profile names, and NIP-05 fields. */
private fun buildTrustedReference(
    peerHex: String,
    nickname: String?,
    isActiveDm: Boolean,
    profile: CachedPeerProfile?,
): TrustedContactReference? {
    val labels = linkedSetOf<String>()
    nickname?.trim()?.takeIf(String::isNotEmpty)?.let(labels::add)
    val rawDisplayName = profile?.displayName?.trim()?.takeIf(String::isNotEmpty)
    val rawName = profile?.name?.trim()?.takeIf(String::isNotEmpty)
    rawDisplayName?.let(labels::add)
    rawName?.let(labels::add)
    if (rawDisplayName == null && rawName == null) {
        profile
            ?.cachedTitle
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let(labels::add)
    }
    val nip05 = profile?.nip05?.trim()?.takeIf(String::isNotEmpty)
    val nip05Domain = ImpersonationSkeleton.extractNip05Domain(nip05)
    val priority =
        when {
            nickname != null -> ImpersonationDetector.PRIORITY_NICKNAME
            isActiveDm -> ImpersonationDetector.PRIORITY_ACTIVE_DM
            else -> ImpersonationDetector.PRIORITY_FOLLOW
        }
    return if (labels.isEmpty() && nip05Domain == null) {
        null
    } else {
        TrustedContactReference(
            accountIdHex = peerHex,
            labels = labels.toList(),
            nip05Domain = nip05Domain,
            priority = priority,
            nip05 = nip05,
        )
    }
}

/** Projects cached profile metadata and presentation title into a [CachedPeerProfile]. */
private fun WhiteNoiseAppState.cachedPeerProfile(
    profile: UserProfileMetadataFfi?,
    peerHex: String,
): CachedPeerProfile =
    CachedPeerProfile(
        displayName = profile?.displayName,
        name = profile?.name,
        cachedTitle = profiles.cachedDisplayName(peerHex),
        nip05 = profile?.nip05,
    )

private val terminalLifecycleStates =
    setOf(GroupLifecycleStateFfi.DISBANDED, GroupLifecycleStateFfi.REINITIALIZED, GroupLifecycleStateFfi.UNRECOVERABLE)

/** True when this chat row is an accepted, active direct message rather than a group, invite, or ended chat. */
internal fun ChatListItem.isAcceptedDirectMessage(): Boolean {
    val row = projection
    val usableRow = isDm() && !removed && !inviteConfirmationUnresolved
    val activeMembership =
        !group.pendingConfirmation &&
            row?.pendingConfirmation != true &&
            group.selfMembership == SelfMembershipFfi.MEMBER
    val activeLifecycle =
        row?.leaveRequestPending != true &&
            row?.disbanding != true &&
            row?.lifecycleState !in terminalLifecycleStates
    return usableRow && activeMembership && activeLifecycle
}
