package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.withholdsPictures
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.OpenedPeerAvatar
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.adoptableSelectedAvatarAsset
import dev.ipf.whitenoise.android.state.headerRemoteAvatarFetchBlocked
import dev.ipf.whitenoise.android.state.isPeerSourced
import dev.ipf.whitenoise.android.state.selectedAvatarIsPersonPicture
import dev.ipf.whitenoise.android.ui.common.GroupAvatarPresentation

/**
 * Snapshot of a conversation avatar surface asking whether pixels already decoded by opening this
 * direct peer's profile may stand in while MDK holds no local copy.
 */
internal data class OpenedPeerSurface(
    val group: AppGroupRecordFfi,
    val asset: AvatarAssetFfi?,
    val presentation: ConversationPresentationFfi?,
    val peer: String?,
    val isDm: Boolean,
    val viewer: String?,
    val hasPrivateOverride: Boolean,
    val allowRemoteFetch: Boolean,
)

/** Conversation header inputs for [openedHeaderPeerPicture], keeping the top-bar call site compact. */
internal data class OpenedHeaderPeerInput(
    val group: AppGroupRecordFfi,
    val asset: AvatarAssetFfi?,
    val presentation: ConversationPresentationFfi?,
    val memberCount: Int,
    val peer: String?,
    val hasPrivateOverride: Boolean,
)

/** Frozen or live selected-asset inputs for the conversation header. */
internal data class HeaderAvatarSelection(
    val asset: AvatarAssetFfi?,
    val isPersonPicture: Boolean,
    val source: ConversationPresentationFfi?,
)

/** Resolves the conversation header's selected durable asset, person-picture flag, and presentation. */
internal fun conversationHeaderAvatarSelection(
    controller: ConversationController,
    currentRow: ChatListItem?,
    presentedGroup: AppGroupRecordFfi,
    presentedMemberCount: Int,
    freezeRoutePresentation: Boolean,
): HeaderAvatarSelection {
    val header = controller.window.header?.takeUnless { freezeRoutePresentation }
    val asset =
        if (header == null) {
            currentRow?.selectedAvatarAsset
        } else {
            adoptableSelectedAvatarAsset(
                header.avatarAsset,
                header.selected.avatarSource,
                presentedGroup,
                presentedMemberCount,
                header.selected.avatar,
            )
        }
    val source = if (header == null) currentRow?.selectedPresentation else header.selected
    val isPersonPicture =
        asset != null &&
            if (header == null) {
                currentRow?.selectedAvatarIsPersonPicture == true
            } else {
                header.selected.avatarSource.isPeerSourced()
            }
    return HeaderAvatarSelection(asset, isPersonPicture, source)
}

/**
 * Only a missing asset that MDK did not hold for a blocked account may borrow pixels from an
 * explicitly opened profile. Ready/stale assets use MDK's durable copy; blocked accounts never borrow.
 */
private fun allowsOpenedPeerReuse(asset: AvatarAssetFfi?): Boolean {
    if (asset == null) return false
    return asset.availability == AvatarAvailabilityFfi.MISSING &&
        asset.acquisition != AvatarAcquisitionStateFfi.HELD_FOR_BLOCKED_ACCOUNT
}

/** Sanitized remote avatar URL selected by MDK's conversation presentation, if any. */
private fun ConversationPresentationFfi?.selectedRemoteAvatarUrl(): String? =
    (this?.avatar as? SelectedAvatarFfi.RemoteImage)
        ?.url
        ?.let(ProfileSanitizer::protocolImageUrl)

/** Only an accepted direct peer's missing, peer-sourced picture may borrow pixels from the opened profile. */
private fun OpenedPeerSurface.eligiblePeer(): String? {
    if (!allowRemoteFetch || hasPrivateOverride) return null
    if (group.withholdsPictures || !isDm) return null
    if (!allowsOpenedPeerReuse(asset)) return null
    val peerSourced = presentation?.avatarSource?.isPeerSourced() == true
    if (!peerSourced || GroupProjector.ownsGroupPicture(group, asset, peerSourced)) return null
    return peer?.takeIf { presentation.peerId == it }
}

/**
 * Read only the photo that the current viewer saw on this peer's profile for the exact selected URL and
 * public-profile cache lifetime. A new URL, private override, block, invite hold or cache clear wins immediately.
 */
internal fun WhiteNoiseAppState.openedPeerPicture(surface: OpenedPeerSurface): ImageBitmap? {
    val peer = surface.eligiblePeer() ?: return null
    val viewer = surface.viewer?.takeIf { it == activeAccountRef } ?: return null
    if (runtimeMirrors.blocks.isBlockedOrUnresolved(viewer, peer)) return null
    val url = surface.presentation.selectedRemoteAvatarUrl() ?: return null
    val expected = OpenedPeerAvatar(viewer, url, AvatarImageLoader.currentPublicProfileLifetime())
    return if (profiles.openedPeerAvatars[peer] == expected) AvatarImageLoader.peek(url) else null
}

/**
 * Chat-list row entry point for [openedPeerPicture]. Rejects any caller-supplied [fallback] that differs from
 * MDK's selected URL (including private contact overrides).
 */
internal fun WhiteNoiseAppState.openedPeerPicture(
    item: ChatListItem,
    viewer: String?,
    fallback: String?,
): ImageBitmap? {
    val selectedUrl = item.selectedAvatarUrl
    if (selectedUrl == null || fallback != selectedUrl) return null
    return openedPeerPicture(
        OpenedPeerSurface(
            group = item.group,
            asset = item.selectedAvatarAsset,
            presentation = item.selectedPresentation,
            peer = item.avatarAccount,
            isDm = item.isDm(),
            viewer = viewer,
            hasPrivateOverride = false,
            allowRemoteFetch = !item.group.withholdsPictures && !item.inviteConfirmationUnresolved,
        ),
    )
}

/**
 * Conversation header entry point for [openedPeerPicture]. Mirrors the header's frozen [header] state
 * and [allowRemoteFetch] decision without growing the top bar.
 */
internal fun WhiteNoiseAppState.openedHeaderPeerPicture(
    controller: ConversationController,
    header: OpenedHeaderPeerInput,
    allowRemoteFetch: Boolean,
): ImageBitmap? =
    openedPeerPicture(
        OpenedPeerSurface(
            group = header.group,
            asset = header.asset,
            presentation = header.presentation,
            peer = header.peer,
            isDm = controller.isDm && GroupProjector.lendsPeerAvatar(header.group, header.memberCount),
            viewer = controller.boundAccountRef,
            hasPrivateOverride = header.hasPrivateOverride,
            allowRemoteFetch = allowRemoteFetch,
        ),
    )

/** Conversation details and edit inputs for [withOpenedConversationPeerPicture]. */
internal data class OpenedConversationPeerInput(
    val controller: ConversationController,
    val asset: AvatarAssetFfi?,
    val presentation: ConversationPresentationFfi?,
    val peer: String?,
    val hasPrivateOverride: Boolean,
)

/**
 * Conversation details and edit entry point for [openedPeerPicture]. Keeps block, invite-hold,
 * private-override, DM and peer-source checks aligned with the chat list and conversation header.
 */
internal fun GroupAvatarPresentation.withOpenedConversationPeerPicture(
    appState: WhiteNoiseAppState,
    input: OpenedConversationPeerInput,
): GroupAvatarPresentation {
    if (image != null || input.hasPrivateOverride) return this
    val allowRemoteFetch = !input.controller.headerRemoteAvatarFetchBlocked(input.peer)
    val opened =
        appState.openedPeerPicture(
            OpenedPeerSurface(
                group = input.controller.group,
                asset = input.asset,
                presentation = input.presentation,
                peer = input.peer,
                isDm = input.controller.isDm,
                viewer = input.controller.boundAccountRef,
                hasPrivateOverride = input.hasPrivateOverride,
                allowRemoteFetch = allowRemoteFetch,
            ),
        )
    return if (opened != null) copy(image = opened) else this
}
