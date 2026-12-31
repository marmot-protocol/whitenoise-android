package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberConversationSenderAvatarPicture

/** Details, reactions and votes use the same MDK identity and private override as the message. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationParticipantAvatar(
    title: String,
    seed: String,
    size: Dp,
    pictureUrl: String?,
    allowRemoteFetch: Boolean,
) {
    val context = LocalPicturePermission.current as? ChatPictures
    val page = context?.page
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
    Avatar(
        title = title,
        seed = seed,
        size = size,
        pictureUrl = source.takeIf { current },
        picture = image,
        pictureDomain = AvatarImageLoader.publicProfiles(),
        followedAccount = seed,
        allowRemoteFetch = allowed,
    )
}
