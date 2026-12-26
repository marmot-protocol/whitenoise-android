package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hidesTranscriptSenderAvatars
import dev.ipf.whitenoise.android.state.isRenderable
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.state.withholdsPictures
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.rememberChatPictures
import dev.ipf.whitenoise.android.ui.common.rememberDurableAvatar

/**
 * Decoded sender picture MarmotKit stores for [sender]; remote fetches stay off for blocked or pending senders, and a
 * conversation that withholds its pictures draws none, so the whole chat changes to initials together. A [size] no
 * larger than a chat row draws the row-sized copy while the full pixels load.
 */
@Composable
internal fun rememberConversationSenderAvatarPicture(
    sender: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    allowRemoteFetch: Boolean,
    size: Dp? = null,
): ImageBitmap? =
    rememberDurableAvatar(
        appState,
        controller.storedSenderAvatar(sender).takeUnless { controller.withholdsPictures },
        accountRef = controller.boundAccountRef,
        domain = MediaTrustDomain.publicProfiles(controller.boundAccountRef),
        acquireMissing = allowRemoteFetch,
        rowCopyEdgePx = size?.let { with(LocalDensity.current) { it.roundToPx() } },
        permission = rememberChatPictures(appState, controller.boundAccountRef, controller.group.groupIdHex),
        pictureOwner = sender,
    )

/** The durable avatar selected by the conversation window for this sender. */
private fun ConversationController.storedSenderAvatar(sender: String): AvatarAssetFfi? =
    window.frame
        ?.identities
        ?.get(sender)
        ?.avatarAsset

/** Resolves the bound account's URL when local bytes are unavailable, preserving private contact pictures. */
internal fun conversationSenderAvatarUrl(
    sender: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): String? {
    val account = controller.boundAccountRef
    if (account != appState.activeAccountRef) return null
    val source = appState.contactAvatarSource(sender, account)
    val hasStoredAvatar = controller.storedSenderAvatar(sender)?.isRenderable() == true
    return source.takeIf { !hasStoredAvatar || PrivateContactAvatarLoader.isPrivate(it) }
}

/** The URL to hand [Avatar]: a decoded picture replaces it unless the source is a private contact avatar. */
internal fun senderAvatarPictureUrl(
    pictureUrl: String?,
    picture: ImageBitmap?,
): String? = pictureUrl.takeIf { picture == null || PrivateContactAvatarLoader.isPrivate(it) }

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

/** Small decorative sender photo before the name in wide group bubbles, with the side column's sources and privacy. */
@Composable
@Suppress("FunctionNaming")
private fun ConversationSenderInlinePhoto(
    sender: String,
    size: Dp,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
    val allowRemoteFetch = !controller.remotePictureBlockedFor(sender)
    val picture = rememberConversationSenderAvatarPicture(sender, controller, appState, allowRemoteFetch, size)
    Avatar(
        title = appState.displayName(sender),
        seed = sender,
        size = size,
        pictureUrl = conversationSenderAvatarUrl(sender, controller, appState),
        picture = picture,
        pictureDomain = MediaTrustDomain.publicProfiles(controller.boundAccountRef),
        allowRemoteFetch = allowRemoteFetch,
    )
}
