package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.ImpersonationDetector
import dev.ipf.whitenoise.android.core.ImpersonationSkeleton
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.ProfilePictureFingerprint
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.TrustedContactReference
import dev.ipf.whitenoise.android.core.cachedProfilePictureFingerprint
import dev.ipf.whitenoise.android.core.publicProfilePictureUrl
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

private const val DIRECT_MEMBER_COUNT = 2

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

/** Compose-level request for evaluating a candidate against the active account's trusted contacts. */
internal data class LookalikeMatchRequest(
    val appState: WhiteNoiseAppState,
    val accountRef: String?,
    val candidateHex: String?,
    val candidateLabels: List<String>,
    val candidateNip05: String? = null,
    val candidatePictureUrl: String? = null,
    /** The title shown for a selected recipient, if this row comes from a selection. */
    val selectedTitle: String? = null,
    val selectedRecipient: RecipientSearch.Candidate? = null,
    val selectedPublishedProfile: UserProfileMetadataFfi? = null,
    val selectedPictureRemoved: Boolean = false,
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
    val pictureFingerprint: ProfilePictureFingerprint? = null,
)

/** Combines transient discovery metadata with cached profile fields and already-decoded public pixels. */
internal fun WhiteNoiseAppState.withCachedLookalikeProfile(
    candidate: LookalikeCandidate,
    request: LookalikeMatchRequest,
): LookalikeCandidate {
    val profile = profiles.cachedUserProfile(candidate.accountIdHex) ?: request.selectedPublishedProfile
    val selectedRecipient = request.selectedRecipient
    val rawNames = listOfNotNull(profile?.displayName, profile?.name).filter(String::isNotBlank)
    // The local profile may already have been unnamed when a fresh directory result supplied the name.
    val useCandidate = selectedRecipient?.keepsCapturedName(profile) != false
    val senderHint =
        request.selectedTitle?.takeIf { it == profiles.notificationDisplayNameHint(candidate.accountIdHex) }
    val labels =
        buildList {
            if (useCandidate && (senderHint == null || selectedRecipient?.searchProfile != null)) {
                addAll(candidate.labels)
            }
            senderHint?.let(::add)
            addAll(rawNames)
            if (rawNames.isEmpty()) profiles.cachedDisplayName(candidate.accountIdHex)?.let(::add)
        }.map(String::trim).filter(String::isNotEmpty).distinct()
    return candidate.copy(
        labels = labels,
        nip05 = candidate.nip05?.takeIf { useCandidate && it.isNotBlank() } ?: profile?.nip05,
        pictureFingerprint =
            if (request.selectedPictureRemoved) {
                null
            } else {
                cachedPublishedPicture(candidate.accountIdHex, profile, request.candidatePictureUrl)
            },
    )
}

/** Persists a caution dismissal for `(candidateHex, matchedHex)` under [accountRef]. */
internal fun WhiteNoiseAppState.dismissLookalikeWarning(
    accountRef: String?,
    candidateHex: String?,
    matchedHex: String?,
) {
    lookalikeDismissalPreferences.dismiss(accountRef, candidateHex, matchedHex)
}

/**
 * Collects [accountRef]'s local trusted contacts: nicknames, active DMs, 1-hop follows and marked agents. It uses the
 * names the app has read; [readStoredProfiles] reads the others of [activeDmPeers], and the index is then built again.
 */
internal suspend fun WhiteNoiseAppState.collectTrustedContactIndex(
    accountRef: String,
    followedAccountIds: Set<String>,
    activeDmPeers: Set<String>,
    ownAccountIds: Set<String>,
): TrustedContactIndex {
    val context = currentCoroutineContext()
    val marked = myAgentsStore.marked(settingOwner(accountRef))
    // A marked agent without a shared chat has no row that loads its stored name, and without one no copy is noticed.
    marked.forEach(profiles::ensureProfileMaterialized)
    return buildTrustedContactIndex(
        ownAccountIds = ownAccountIds,
        nicknames = contactPictureStore.records.allNicknames(accountRef),
        activeDmPeers = activeDmPeers,
        followedAccountIds = followedAccountIds,
        markedAgentIds = marked,
        profileLookup = { peerHex ->
            context.ensureActive()
            cachedPeerProfile(profiles.cachedUserProfile(peerHex), peerHex)
        },
    )
}

/**
 * Pure builder combining official identities, own accounts, saved nicknames, accepted DM peers, 1-hop follows and the
 * agents the user marked as their own.
 */
internal fun buildTrustedContactIndex(
    ownAccountIds: Set<String>,
    nicknames: Map<String, String>,
    activeDmPeers: Set<String>,
    followedAccountIds: Set<String>,
    markedAgentIds: Set<String> = emptySet(),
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
    val normalizedFollows =
        followedAccountIds.mapNotNullTo(hashSetOf()) { raw ->
            raw.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() && it !in normalizedOwnIds }
        }

    val markedAgents = markedAgentIds.mapNotNullTo(linkedSetOf(), ::normalizedLowerHex) - normalizedOwnIds

    val trustedIds = hashSetOf<String>()
    trustedIds.addAll(normalizedOwnIds)
    trustedIds.addAll(OfficialAccounts.referenceNamesByHex.keys)
    trustedIds.addAll(normalizedNicknames.keys)
    trustedIds.addAll(activeDmPeers)
    trustedIds.addAll(normalizedFollows)
    trustedIds.addAll(markedAgents)

    val knownPeers = LinkedHashSet<String>()
    knownPeers.addAll(OfficialAccounts.referenceNamesByHex.keys - normalizedOwnIds)
    knownPeers.addAll(normalizedNicknames.keys)
    knownPeers.addAll(activeDmPeers)
    knownPeers.addAll(normalizedFollows)
    knownPeers.addAll(markedAgents)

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

/** Extracts lowercase hex peer IDs from accepted, non-terminal direct messages in list order, excluding [ownIds]. */
internal fun activeDirectMessagePeers(
    chatItems: List<ChatListItem>,
    ownIds: Set<String>,
): Set<String> {
    val peers = linkedSetOf<String>()
    chatItems.forEach { item ->
        if (item.isAcceptedDirectMessage()) {
            val peer =
                item
                    .directMessagePeer()
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
            if (!peer.isNullOrEmpty() && peer !in ownIds) {
                peers.add(peer)
            }
        }
    }
    return peers
}

/** Reads a chat's current peer, using the display projection only until a roster is available. */
internal fun ChatListItem.directMessagePeer(): String? {
    val roster = memberSnapshot ?: return otherMemberAccount ?: presentationOtherMemberAccount
    return otherMemberAccount?.takeIf { roster.memberCount == DIRECT_MEMBER_COUNT }
}

/** Builds a [TrustedContactReference] merging saved nickname, cached profile names, and NIP-05 fields. */
private fun buildTrustedReference(
    peerHex: String,
    nickname: String?,
    isActiveDm: Boolean,
    profile: CachedPeerProfile?,
): TrustedContactReference? {
    val officialName = OfficialAccounts.referenceNamesByHex[peerHex]
    val labels = linkedSetOf<String>()
    officialName?.let(labels::add)
    nickname?.trim()?.takeIf(String::isNotEmpty)?.let(labels::add)
    val rawDisplayName = profile?.displayName?.trim()?.takeIf(String::isNotEmpty)
    val rawName = profile?.name?.trim()?.takeIf(String::isNotEmpty)
    rawDisplayName?.let(labels::add)
    rawName?.let(labels::add)
    val comparisonName = rawDisplayName ?: nickname
    val distinctUsername =
        if (rawName != null && comparisonName != null) {
            val displaySkeleton = ImpersonationSkeleton.normalizeLabel(comparisonName).skeleton
            rawName.takeUnless { ImpersonationSkeleton.normalizeLabel(it).skeleton == displaySkeleton }
        } else {
            null
        }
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
            officialName != null -> ImpersonationDetector.PRIORITY_OFFICIAL
            nickname != null -> ImpersonationDetector.PRIORITY_NICKNAME
            isActiveDm -> ImpersonationDetector.PRIORITY_ACTIVE_DM
            else -> ImpersonationDetector.PRIORITY_FOLLOW
        }
    val picture = profile?.pictureFingerprint
    return if (labels.isEmpty() && nip05Domain == null && picture == null) {
        null
    } else {
        TrustedContactReference(
            accountIdHex = peerHex,
            labels = labels.toList(),
            nip05Domain = nip05Domain,
            priority = priority,
            nip05 = nip05,
            distinctUsername = distinctUsername,
            pictureFingerprint = picture,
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
        pictureFingerprint = cachedPublishedPicture(peerHex, profile),
    )

/** Reads published profile pictures only. Android-only contact photos never enter this comparison. */
private fun WhiteNoiseAppState.cachedPublishedPicture(
    hex: String,
    profile: UserProfileMetadataFfi?,
    fallbackPicture: String? = null,
): ProfilePictureFingerprint? {
    val url =
        publicProfilePictureUrl(profiles.cachedAvatarUrl(hex))
            ?: publicProfilePictureUrl(profile?.picture)
            ?: publicProfilePictureUrl(fallbackPicture)
    return cachedProfilePictureFingerprint(url)
}

private val terminalLifecycleStates =
    setOf(GroupLifecycleStateFfi.DISBANDED, GroupLifecycleStateFfi.REINITIALIZED, GroupLifecycleStateFfi.UNRECOVERABLE)

/** True when this chat row is an accepted, active direct message rather than a group, invite, or ended chat. */
internal fun ChatListItem.isAcceptedDirectMessage(): Boolean {
    val row = projection
    val usableRow = isDirectByCurrentRoster() && !removed && !inviteConfirmationUnresolved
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

/** Use the same membership evidence for accepting direct chats and excluding blocked agents. */
internal fun ChatListItem.isDirectByCurrentRoster(): Boolean =
    memberSnapshot?.let { GroupProjector.isDm(projection?.conversationKind, it.memberCount, group.name) } ?: isDm()
