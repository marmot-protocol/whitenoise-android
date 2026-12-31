package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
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
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.state.retainedAvatarBytesReader
import dev.ipf.whitenoise.android.state.retainedPeerPictureGroups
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

/** A URL mismatch may be a profile update in flight. Keep the target authoritative but disable the tap. */
private data class ProjectedProfilePicture(
    val asset: AvatarAssetFfi,
    val url: String?,
)

private fun WhiteNoiseAppState.profilePicture(
    account: String,
    peer: String,
    origin: ChatPictures?,
): ProjectedProfilePicture? {
    val live = origin?.page?.takeIf { it.boundAccountRef == account && !it.controllerCleared }
    val fromChat = origin?.takeIf { it.accountRef == account }
    return live?.memberPicture(this, peer)
        ?: fromChat?.let { rowPicture(account, peer, it.groupIdHex) }
        ?: retainedPeerPictureGroups(account, peer).firstNotNullOfOrNull {
            rowPicture(account, peer, it, directOnly = true)
        }
}

private fun WhiteNoiseAppState.rowPicture(
    account: String,
    peer: String,
    groupId: String,
    directOnly: Boolean = false,
): ProjectedProfilePicture? {
    val row = currentGroupAvatarItem(account, groupId) ?: return null
    if (directOnly && (!row.isDm() || row.avatarAccount != peer)) return null
    val selected = row.selectedAvatarIsPersonPicture && row.selectedPresentation?.peerId == peer
    // An ended or pending chat cannot own a separate lookup. Its own profile still checks the origin permission.
    return row.selectedAvatarAsset
        ?.takeIf { selected && chatListAvatarFetchEligibility(row, account).allowConversationRemoteFetch }
        ?.let { ProjectedProfilePicture(it, row.selectedAvatarUrl) }
}

private fun ConversationController.memberPicture(
    state: WhiteNoiseAppState,
    peer: String,
): ProjectedProfilePicture? {
    val identity = window.identities[peer]?.takeIf { it.accountIdHex == peer }
    val member =
        identity?.avatarAsset?.let {
            ProjectedProfilePicture(it, (identity.avatar as? SelectedAvatarFfi.RemoteImage)?.url)
        }
    val header = window.header?.selected?.takeIf { it.peerId == peer && it.avatarSource.isPeerSourced() }
    return member ?: header?.let {
        val remote = it.avatar as? SelectedAvatarFfi.RemoteImage
        conversationGroupAvatarAsset(state, this)?.let { asset -> ProjectedProfilePicture(asset, remote?.url) }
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
    val chat = origin as? ChatPictures
    val page = chat?.page
    if (url == null || account == null || peer == null) return ProfileAvatar()
    val privatePhoto = PrivateContactAvatarLoader.isPrivate(url)
    val blocked = appState.profilePictureBlocked(account, peer, page)
    val projected = appState.profilePicture(account, peer, chat)
    if (privatePhoto) {
        val source =
            if (blocked || projected != null) PrivateContactAvatarLoader.withoutPublishedFallback(url) else url
        return ProfileAvatar(source, available = rememberOpenedProfileAvatar(appState, owner, peer, source))
    }
    if (blocked) return ProfileAvatar()
    if (projected == null) {
        return ProfileAvatar(url, available = rememberOpenedProfileAvatar(appState, owner, peer, url))
    }
    val expected = ProfileSanitizer.protocolImageUrl(projected.url) ?: return ProfileAvatar()
    if (expected != ProfileSanitizer.protocolImageUrl(url)) return ProfileAvatar()
    val asset = projected.asset
    val permission = rememberProfilePermission(appState, account, peer, surface, page)
    val selection =
        rememberAvatarSelection(appState, account, asset) {
            owner.canAct() && permission.allows(peer) && appState.profilePicture(account, peer, chat) == projected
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
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val reader =
        remember(appState, selection.asset, account, appState.runtimeGeneration, lifetime) {
            appState.retainedAvatarBytesReader(selection.asset, account)
        }
    return ProfileAvatar(
        image = image,
        readBytes = reader,
        load = selection.load,
    )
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
                page?.ownsRetainedForegroundPresentation != false &&
                !appState.profilePictureBlocked(account, peer, page) &&
                surface?.allows(peer) != false
        }
    }
