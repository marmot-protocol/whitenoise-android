package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector

/**
 * Restores this account's source avatar identity before MDK's selected display URL/hash rewrite.
 * Header hydration may lag the opening transition; preserving source identity lets its existing strict
 * avatar checks reuse the row's selected pixels. Other tapped fields, including optimistic archive state,
 * remain intact. Routes outside the current projection keep their seed.
 */
internal fun WhiteNoiseAppState.conversationSourceGroup(
    item: ChatListItem,
    accountRef: String?,
): AppGroupRecordFfi {
    val source = currentGroupAvatarItem(accountRef, item.group.groupIdHex)?.group ?: return item.group
    return item.group.copy(
        avatarUrl = source.avatarUrl,
        avatarDim = source.avatarDim,
        avatarThumbhash = source.avatarThumbhash,
        imageHashHex = source.imageHashHex,
    )
}

/** Match only this receiver's native peer presentations, even while the visible lists are paused. */
internal fun WhiteNoiseAppState.retainedPeerPictureGroups(
    account: String,
    peer: String,
): List<String> {
    forwardTargetsRevision
    val chats = groupPresentationChatsController?.takeIf { it.boundAccountRef == account } ?: return emptyList()
    return chats.selectedPresentationsByGroup.mapNotNull { (key, presentation) ->
        key.takeIf { presentation.peerId == peer }
    }
}

/** Reads the live source projection without ever crossing an account owner. */
internal fun WhiteNoiseAppState.currentGroupAvatarItem(
    accountRef: String?,
    groupIdHex: String,
): ChatListItem? {
    forwardTargetsRevision // Compose observes updates folded while the list is hidden.
    return groupPresentationChatsController
        ?.takeIf { accountRef != null && it.boundAccountRef == accountRef }
        ?.currentGroupAvatarItem(groupIdHex)
}

/**
 * Seed of the color behind an open conversation's initials, matching its chat row: [avatarAccount], else MDK's
 * [selectedPeer] while the members of an unnamed direct chat are still loading, else the group.
 */
internal fun chatColorSeed(
    group: AppGroupRecordFfi,
    avatarAccount: String?,
    selectedPeer: String?,
    memberCount: Int,
): String =
    avatarAccount
        ?: selectedPeer?.takeIf { it.isNotBlank() && GroupProjector.lendsPeerAvatar(group, memberCount) }
        ?: group.groupIdHex

/** Seed of the color behind this conversation's initials, the same one its chat row uses. */
internal val ConversationController.avatarColorSeed: String
    get() = chatColorSeed(group, avatarAccount, window.header?.selected?.peerId, memberCount)

/** Keeps retry admission at the existing controller boundary. */
internal fun WhiteNoiseAppState.requestProfileGroupMembers(
    groupIds: Iterable<String>,
    retry: Boolean = false,
) {
    if (retry) {
        groupPresentationChatsController?.retryMemberSnapshots(groupIds)
    } else {
        groupPresentationChatsController?.requestMemberSnapshots(groupIds)
    }
}
