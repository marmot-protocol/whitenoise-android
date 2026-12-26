package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.withholdsPictures
import java.util.Locale

/** Display-only roster summary; never substitutes for the authoritative member snapshot. */
internal data class ChatListMemberPresentation(
    val otherMemberAccount: String?,
    val memberCount: Int,
    val activeAccountIsSoleMember: Boolean,
)

/** Projects the current roster into account-aware chat-list presentation fields. */
internal fun chatListMemberPresentation(
    members: List<AppGroupMemberRecordFfi>,
    activeAccountIdHex: String?,
): ChatListMemberPresentation =
    ChatListMemberPresentation(
        otherMemberAccount = GroupProjector.otherMemberAccount(members, activeAccountIdHex),
        memberCount = GroupProjector.uniqueMemberCount(members),
        activeAccountIsSoleMember = GroupProjector.isSelfSoleMember(members, activeAccountIdHex),
    )

/**
 * Group record as the chat list should display it. A row carrying any avatar
 * signal is authoritative for the whole avatar identity — a URL↔encrypted
 * switch must clear the stale half. A row with no avatar payload at all is a
 * transient projection state: keep the record's last-known identity so a
 * resolved avatar never degrades to generated initials; a genuine
 * removal still propagates through the group record itself.
 */
internal fun chatListDisplayGroup(
    row: ChatListRowFfi,
    baseGroup: AppGroupRecordFfi,
    selectedPresentation: ConversationPresentationFfi? = null,
    presentationMemberCount: Int = 0,
): AppGroupRecordFfi {
    val rowHasAvatarSignal = row.avatarUrl != null || row.avatar != null
    val avatarUrl = if (rowHasAvatarSignal) row.avatarUrl else baseGroup.avatarUrl
    val upgraded = baseGroup.reinitialized || row.lifecycleState == GroupLifecycleStateFfi.REINITIALIZED
    val projected =
        reconcileTerminalSelfMembership(
            update =
                baseGroup.copy(
                    name = row.groupName.ifBlank { baseGroup.name },
                    avatarUrl = avatarUrl,
                    avatarDim = baseGroup.avatarDim.takeIf { avatarUrl == baseGroup.avatarUrl },
                    avatarThumbhash = baseGroup.avatarThumbhash.takeIf { avatarUrl == baseGroup.avatarUrl },
                    imageHashHex = if (rowHasAvatarSignal) row.avatar?.imageHashHex else baseGroup.imageHashHex,
                    archived = row.archived,
                    reinitialized = upgraded,
                    pendingConfirmation = row.pendingConfirmation,
                    selfMembership = row.selfMembership,
                ),
            previous = baseGroup,
        ).withLeaveOf(row, baseGroup)
    return when (val avatar = adoptableSelectedAvatar(selectedPresentation, projected, presentationMemberCount)) {
        is SelectedAvatarFfi.RemoteImage -> projected.copy(avatarUrl = avatar.url, imageHashHex = null)
        is SelectedAvatarFfi.EncryptedGroupImage ->
            projected.copy(
                avatarUrl = null,
                avatarDim = null,
                avatarThumbhash = null,
                imageHashHex = avatar.image.imageHashHex,
            )
        is SelectedAvatarFfi.Placeholder ->
            projected.copy(
                avatarUrl = null,
                avatarDim = null,
                avatarThumbhash = null,
                imageHashHex = null,
            )
        null -> projected
    }
}

/**
 * This chat with the leave that one of MDK's two records of it reports. They arrive one after the other in no fixed
 * order, and a request and its hold belong together: the request of one record beside the missing hold of the other is
 * a leave that nobody reported. The record that withholds the chat's pictures counts (#6279), [row] before [base], and
 * otherwise the one whose membership this chat shows.
 */
private fun AppGroupRecordFfi.withLeaveOf(
    row: ChatListRowFfi,
    base: AppGroupRecordFfi,
): AppGroupRecordFfi {
    val baseCounts = !row.withholdsPictures && (base.withholdsPictures || selfMembership != row.selfMembership)
    return copy(
        leaveRequestPending = if (baseCounts) base.leaveRequestPending else row.leaveRequestPending,
        leaveRequestedAtMs = if (baseCounts) base.leaveRequestedAtMs else row.leaveRequestedAtMs,
        leaveBlocked = if (baseCounts) base.leaveBlocked else row.leaveBlocked,
    )
}

/**
 * True when a dirty (`LAST_KNOWN`) presentation still selects a group picture that [row] no longer has. After a
 * group picture changes, MDK keeps serving the previous selection, with its stored bytes ready, until its worker
 * recomputes the row, so adopting it would draw the replaced picture. The row's own avatar fields already name
 * the new one. A row without any avatar signal is a transient projection state and proves nothing.
 */
internal fun ConversationPresentationFfi.selectsSupersededGroupPicture(row: ChatListRowFfi): Boolean {
    val rowImage = row.avatar
    val rowUrl = ProfileSanitizer.protocolImageUrl(row.avatarUrl)
    val hasRowPicture = rowImage != null || rowUrl != null
    val dirtyGroupPicture =
        resolution == PresentationResolutionFfi.LAST_KNOWN && avatarSource == PresentationSourceFfi.GROUP
    if (!dirtyGroupPicture || !hasRowPicture) {
        return false
    }
    return when (val selected = avatar) {
        is SelectedAvatarFfi.EncryptedGroupImage ->
            !selected.image.imageHashHex.equals(rowImage?.imageHashHex, ignoreCase = true)
        is SelectedAvatarFfi.RemoteImage ->
            rowImage != null || ProfileSanitizer.protocolImageUrl(selected.url) != rowUrl
        is SelectedAvatarFfi.Placeholder -> false
    }
}

/** Applies a local mutation only to its pinned account; null preserves legacy attached-controller routing. */
internal fun ChatsController?.applyLocalGroupUpdateForAccount(
    record: AppGroupRecordFfi,
    accountRef: String?,
    clearedName: String? = null,
) {
    this
        ?.takeIf { accountRef == null || it.boundAccountRef == accountRef }
        ?.applyLocalGroupUpdate(record, clearedName)
}

/**
 * The selected avatar this row may actually wear. MDK resolves a member's
 * profile picture for two-person conversations; adopting it unconditionally
 * puts a contact's face on a named group in the chat list while the
 * conversation header, which asks the projector, still draws the group
 * monogram. Peer-sourced avatars are therefore adopted only where the
 * projector would lend that member's picture anyway.
 */
private fun adoptableSelectedAvatar(
    selectedPresentation: ConversationPresentationFfi?,
    projected: AppGroupRecordFfi,
    presentationMemberCount: Int,
): SelectedAvatarFfi? {
    val presentation = selectedPresentation ?: return null
    val adoptable =
        !presentation.avatarSource.isPeerSourced() ||
            GroupProjector.lendsPeerAvatar(projected, presentationMemberCount)
    return presentation.avatar.takeIf { adoptable }
}

/**
 * True when the row's adopted durable avatar is a member's profile picture rather than the group's own
 * image, so it may animate like any other profile picture.
 */
internal val ChatListItem.selectedAvatarIsPersonPicture: Boolean
    get() = selectedAvatarAsset != null && selectedPresentation?.avatarSource?.isPeerSourced() == true

/** True for the two presentation sources that resolve to a member rather than the group itself. */
internal fun PresentationSourceFfi.isPeerSourced(): Boolean =
    this == PresentationSourceFfi.PEER_PROFILE ||
        this == PresentationSourceFfi.PEER_FALLBACK

/**
 * Keeps a durable selected avatar only when its presentation source belongs to this conversation.
 * A named group remains a group even when its roster has one counterparty, so a peer asset must not
 * override that group's own avatar or monogram.
 */
internal fun adoptableSelectedAvatarAsset(
    asset: AvatarAssetFfi?,
    avatarSource: PresentationSourceFfi?,
    group: AppGroupRecordFfi,
    memberCount: Int,
    selectedAvatar: SelectedAvatarFfi? = null,
): AvatarAssetFfi? =
    asset?.takeIf {
        (avatarSource?.isPeerSourced() != true || GroupProjector.lendsPeerAvatar(group, memberCount)) &&
            when (selectedAvatar) {
                is SelectedAvatarFfi.EncryptedGroupImage ->
                    group.avatarUrl.isNullOrBlank() && selectedAvatar.image.imageHashHex == group.imageHashHex
                is SelectedAvatarFfi.RemoteImage ->
                    avatarSource?.isPeerSourced() == true || selectedAvatar.url == group.avatarUrl
                is SelectedAvatarFfi.Placeholder -> false
                null -> true
            }
    }

data class GroupMemberSnapshot(
    val members: List<AppGroupMemberRecordFfi>,
) {
    val memberCount: Int = GroupProjector.uniqueMemberCount(members)

    /**
     * Case-folded member ids for set-membership rules. Folded once per roster
     * so evaluating F folder rules over this chat stops allocating F lowercase
     * copies of every member id.
     */
    internal val foldedMemberIds: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        members.mapTo(HashSet(members.size)) { it.memberIdHex.lowercase(Locale.ROOT) }
    }

    fun otherMemberAccount(activeAccountIdHex: String?): String? = GroupProjector.otherMemberAccount(members, activeAccountIdHex)

    fun containsAccount(accountIdHex: String): Boolean {
        val normalized = accountIdHex.trim().takeIf { it.isNotEmpty() } ?: return false
        return members.any { it.memberIdHex.equals(normalized, ignoreCase = true) }
    }
}

internal fun memberRecordsFromIds(
    memberIdsHex: Iterable<String>,
    activeAccountIdHex: String?,
): List<AppGroupMemberRecordFfi> =
    memberIdsHex
        .asSequence()
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
        .map { memberIdHex ->
            AppGroupMemberRecordFfi(
                memberIdHex = memberIdHex,
                account = null,
                local = memberIdHex.equals(activeAccountIdHex, ignoreCase = true),
            )
        }.toList()

/** Shares roster-readiness classification across retained rows and off-window forward targets. */
internal fun isDirectConversationRosterCandidate(
    conversationKind: ChatConversationKindFfi?,
    members: List<AppGroupMemberRecordFfi>,
    name: String,
): Boolean {
    val memberCount = GroupProjector.uniqueMemberCount(members)
    val unresolvedDirect =
        conversationKind == ChatConversationKindFfi.UNKNOWN &&
            memberCount <= 1 &&
            GroupProjector.isUnnamed(name)
    return unresolvedDirect || GroupProjector.isDm(conversationKind, memberCount, name)
}
