package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.LookedUpPictures
import dev.ipf.whitenoise.android.state.PeoplePictures
import dev.ipf.whitenoise.android.state.ProfilePictures
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * The permission of the surface being drawn, which every picture it loads asks for when its download gets its turn
 * (#6279). The app provides [rememberPeoplePictures] to every screen, so a new place withholds a person whom the user
 * knows only from chats they are not in. An open chat, a profile and a row of a person known from chats provide their
 * own. A place that shows the result of a lookup names [LookedUpPictures]. Null is a surface outside the app's screens.
 */
internal val LocalPicturePermission = staticCompositionLocalOf<PicturePermission?> { null }

/** The permission for people without a chat of their own on the screens of the active account. */
@Composable
internal fun rememberPeoplePictures(
    appState: WhiteNoiseAppState,
    followed: FollowedPeople = LocalFollowedPeople.current,
): PicturePermission {
    val follows by rememberUpdatedState(followed)
    val account = appState.activeAccountRef
    return remember(appState, account) { PeoplePictures(appState, account) { follows.contains(it) } }
}

/**
 * Whether a place with this permission may ask for [owner]'s picture now, or draws initials. A row that has no
 * chat-list item to ask, such as a message found by a search, uses it.
 */
@Composable
internal fun PicturePermission.mayRequest(owner: String?): Boolean {
    val allowed by remember(this, owner) { derivedStateOf { allows(owner) } }
    return allowed
}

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
