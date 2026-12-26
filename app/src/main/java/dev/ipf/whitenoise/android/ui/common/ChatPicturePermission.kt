package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.ProfilePictures
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * The permission of the surface being drawn, which every picture it loads asks for when its download gets its turn
 * (#6279). An open chat, a profile opened from it and a row of a person known from chats provide their own. Null is a
 * neutral place, whose pictures may always load.
 */
internal val LocalPicturePermission = staticCompositionLocalOf<PicturePermission?> { null }

/** The permission for [groupIdHex]'s pictures, the open page's own when it shows that chat. */
@Composable
internal fun rememberChatPictures(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    groupIdHex: String,
): ChatPictures {
    val surface = LocalPicturePermission.current
    val open = surface as? ChatPictures ?: (surface as? ProfilePictures)?.chat
    return remember(open, appState, accountRef, groupIdHex) {
        open?.takeIf { it.isFor(accountRef, groupIdHex) } ?: ChatPictures(appState, accountRef, groupIdHex)
    }
}

/** Draws [content] with the [permission] of the person it shows, or the surface's own when that is null. */
@Composable
@Suppress("FunctionNaming")
internal fun WithPicturePermission(
    permission: PicturePermission?,
    content: @Composable () -> Unit,
) = CompositionLocalProvider(
    LocalPicturePermission provides (permission ?: LocalPicturePermission.current),
    content = content,
)
