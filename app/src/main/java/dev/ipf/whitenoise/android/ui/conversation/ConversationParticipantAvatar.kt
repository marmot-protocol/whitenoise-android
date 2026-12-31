package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberConversationSenderAvatarPicture
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

/** Details, reactions and votes use the same MDK identity and private override as the message. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationParticipantAvatar(
    title: String,
    seed: String,
    size: Dp,
    pictureUrl: String?,
    allowRemoteFetch: Boolean,
    page: ConversationController? = (LocalPicturePermission.current as? ChatPictures)?.page,
) {
    val picture = rememberParticipantPicture(page, seed, size, pictureUrl, allowRemoteFetch)
    Avatar(
        title = title,
        seed = seed,
        size = size,
        pictureUrl = picture.url,
        picture = picture.image,
        pictureDomain = AvatarImageLoader.publicProfiles(),
        followedAccount = seed,
        allowRemoteFetch = picture.allowed,
    )
}

internal data class ParticipantPicture(
    val url: String?,
    val image: ImageBitmap?,
    val allowed: Boolean,
)

/** PersonRow uses the same photo size across the roster, member actions and mentions. */
@Composable
internal fun rememberRosterPicture(
    peer: String,
    url: String?,
    page: ConversationController? = (LocalPicturePermission.current as? ChatPictures)?.page,
): ParticipantPicture = rememberParticipantPicture(page, peer, WhiteNoiseSizes.AvatarPicker, url, true)

/** Use an available conversation identity before considering the compatibility URL. */
@Composable
private fun rememberParticipantPicture(
    page: ConversationController?,
    seed: String,
    size: Dp,
    pictureUrl: String?,
    allowRemoteFetch: Boolean,
): ParticipantPicture {
    val current = page == null || (!page.controllerCleared && page.boundAccountRef == page.appState.activeAccountRef)
    val allowed = current && allowRemoteFetch && page?.remotePictureBlockedFor(seed) != true
    val selected = page?.let { it.window.identities[seed]?.avatarAsset }
    val source =
        if (selected == null) pictureUrl else pictureUrl?.let(PrivateContactAvatarLoader::withoutPublishedFallback)
    val drawSelected = selected != null && source == null
    val image =
        if (allowed && page != null && drawSelected) {
            rememberConversationSenderAvatarPicture(seed, page, page.appState, true, size)
        } else {
            null
        }
    return ParticipantPicture(source.takeIf { current }, image, allowed)
}
