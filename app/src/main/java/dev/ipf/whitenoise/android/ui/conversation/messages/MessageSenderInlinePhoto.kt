package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.isSpecified
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.hidesTranscriptSenderAvatars
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.rememberDurableAvatar

/** Decoded sender picture MarmotKit stores for [sender]; remote fetches stay off for blocked or pending senders. */
@Composable
internal fun rememberConversationSenderAvatarPicture(
    sender: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    allowRemoteFetch: Boolean,
): ImageBitmap? =
    rememberDurableAvatar(
        appState,
        controller.window.frame
            ?.identities
            ?.get(sender)
            ?.avatarAsset,
        domain = MediaTrustDomain.publicProfiles(controller.boundAccountRef),
        acquireMissing = allowRemoteFetch,
    )

/** The URL to hand [Avatar]: a decoded picture replaces it unless the source is a private contact avatar. */
internal fun senderAvatarPictureUrl(
    pictureUrl: String?,
    picture: ImageBitmap?,
): String? = pictureUrl.takeIf { picture == null || PrivateContactAvatarLoader.isPrivate(it) }

/** Line height of the sender-name label, used to size the inline photo so the header does not grow. */
@Composable
internal fun senderNameLineHeight(): Dp {
    val style = MaterialTheme.typography.labelMedium
    val sp = if (style.lineHeight.isSpecified) style.lineHeight else style.fontSize
    return with(LocalDensity.current) { sp.toDp() }
}

/** The photo slot for the shared sender header: only incoming messages in groups that hide the side avatar column. */
internal fun wideBubbleSenderPhoto(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    sender: String,
    mine: Boolean,
): (@Composable (Dp) -> Unit)? =
    if (!mine && controller.hidesTranscriptSenderAvatars(appState)) {
        { size -> ConversationSenderInlinePhoto(sender, size, controller, appState) }
    } else {
        null
    }

/** Small decorative sender photo shown before the name in wide group bubbles; same sources and privacy as the side column. */
@Composable
internal fun ConversationSenderInlinePhoto(
    sender: String,
    size: Dp,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
    val allowRemoteFetch = !controller.automaticMediaBlockedFor(sender)
    val picture = rememberConversationSenderAvatarPicture(sender, controller, appState, allowRemoteFetch)
    Avatar(
        title = appState.displayName(sender),
        seed = sender,
        size = size,
        pictureUrl = senderAvatarPictureUrl(appState.contactAvatarSource(sender), picture),
        picture = picture,
        pictureDomain = AvatarImageLoader.publicProfiles(),
        allowRemoteFetch = allowRemoteFetch,
    )
}
