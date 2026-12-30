package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ProfilePictures
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListAvatarFetchEligibility
import dev.ipf.whitenoise.android.state.currentGroupAvatarItem
import dev.ipf.whitenoise.android.state.isPeerSourced
import dev.ipf.whitenoise.android.state.loadedChats
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.state.retainedAvatarBytesReader
import dev.ipf.whitenoise.android.state.selectedAvatarIsPersonPicture
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.common.conversationGroupAvatarAsset
import dev.ipf.whitenoise.android.ui.common.rememberAvatarSelection
import dev.ipf.whitenoise.android.ui.common.rememberDurableAvatar

/** One source for the sheet, its picture button and the full-screen viewer. */
internal data class ProfileAvatar(
    val url: String? = null,
    val image: ImageBitmap? = null,
    val readBytes: (suspend () -> ByteArray?)? = null,
    val load: (() -> Unit)? = null,
    val available: Boolean = image != null,
) {
    val clickable: Boolean get() = available || load != null
}

/** Use only the target of this exact profile photo. A group-owned image cannot authorize its member. */
private fun WhiteNoiseAppState.profileAsset(
    account: String,
    peer: String,
    url: String,
    page: ConversationController?,
): AvatarAssetFfi? {
    val live = page?.takeIf { it.boundAccountRef == account && !it.controllerCleared }
    return live?.memberAsset(this, peer, url) ?: directPeerAsset(account, peer, url)
}

private fun ConversationController.memberAsset(
    state: WhiteNoiseAppState,
    peer: String,
    url: String,
): AvatarAssetFfi? {
    val identity = window.identities[peer]
    val remote = identity?.avatar as? SelectedAvatarFfi.RemoteImage
    val member =
        identity?.avatarAsset?.takeIf {
            identity.accountIdHex == peer && ProfileSanitizer.protocolImageUrl(remote?.url) == url
        }
    if (member != null) return member
    val header = window.header?.selected
    val picture = header?.avatar as? SelectedAvatarFfi.RemoteImage
    return conversationGroupAvatarAsset(state, this)?.takeIf {
        header?.peerId == peer &&
            header.avatarSource.isPeerSourced() &&
            ProfileSanitizer.protocolImageUrl(picture?.url) == url
    }
}

private fun WhiteNoiseAppState.directPeerAsset(
    account: String,
    peer: String,
    url: String,
): AvatarAssetFfi? {
    val dm = loadedChats(account).firstOrNull { it.isDm() && it.avatarAccount == peer } ?: return null
    val current = currentGroupAvatarItem(account, dm.group.groupIdHex) ?: return null
    return current.selectedAvatarAsset?.takeIf {
        current.selectedAvatarIsPersonPicture &&
            current.selectedPresentation?.peerId == peer &&
            current.selectedAvatarUrl == url &&
            chatListAvatarFetchEligibility(current, account).allowConversationRemoteFetch
    }
}

/** Observe the originating identity or the live DM projection, including updates while Chats is hidden. */
@Composable
internal fun rememberProfileAvatar(
    appState: WhiteNoiseAppState,
    owner: PersonProfileOwner,
    peer: String?,
    url: String?,
): ProfileAvatar {
    val account = appState.activeAccountRef
    val surface = LocalPicturePermission.current
    val origin = (surface as? ProfilePictures)?.person ?: surface
    // A chat behind an independently opened profile does not own its picture.
    val page = (origin as? ChatPictures)?.page
    if (url == null || account == null || peer == null) return ProfileAvatar()
    val privatePhoto = PrivateContactAvatarLoader.isPrivate(url)
    val blocked = appState.profilePictureBlocked(account, peer, page)
    if (privatePhoto) {
        val source = appState.privateProfilePicture(account, peer, page, url, blocked)
        return ProfileAvatar(source, available = rememberOpenedProfileAvatar(appState, owner, peer, source))
    }
    if (blocked) return ProfileAvatar()
    val asset = appState.profileAsset(account, peer, url, page)
    if (asset == null) {
        return ProfileAvatar(url, available = rememberOpenedProfileAvatar(appState, owner, peer, url))
    }
    val permission = rememberProfilePermission(appState, account, peer, surface, page)
    val selection =
        rememberAvatarSelection(appState, account, asset) {
            owner.canAct() && permission.allows(peer) && appState.profileAsset(account, peer, url, page) == asset
        }
    val image =
        rememberDurableAvatar(
            appState,
            selection.asset,
            account,
            MediaTrustDomain.publicProfiles(account),
            permission = permission,
            pictureOwner = peer,
        )
    return ProfileAvatar(
        image = image,
        readBytes = appState.retainedAvatarBytesReader(selection.asset, account),
        load = selection.load,
    )
}

/** A missing private file must not start a parallel acquisition of a native selection. */
private fun WhiteNoiseAppState.privateProfilePicture(
    account: String,
    peer: String,
    page: ConversationController?,
    source: String,
    blocked: Boolean,
): String? {
    val published = PrivateContactAvatarLoader.publishedFallback(source) ?: return source
    if (!blocked && profileAsset(account, peer, published, page) == null) return source
    return PrivateContactAvatarLoader.withoutPublishedFallback(source)
}

private fun WhiteNoiseAppState.profilePictureBlocked(
    account: String,
    peer: String,
    page: ConversationController?,
): Boolean = runtimeMirrors.blocks.isBlockedOrUnresolved(account, peer) || page?.remotePictureBlockedFor(peer) == true

/** A queued acquisition checks the same account, block mirror and invitation as the visible sheet. */
@Composable
private fun rememberProfilePermission(
    appState: WhiteNoiseAppState,
    account: String,
    peer: String,
    surface: PicturePermission?,
    page: ConversationController?,
): PicturePermission =
    remember(appState, account, peer, surface, page) {
        PicturePermission {
            appState.activeAccountRef == account &&
                !appState.profilePictureBlocked(account, peer, page) &&
                surface?.allows(peer) != false
        }
    }
