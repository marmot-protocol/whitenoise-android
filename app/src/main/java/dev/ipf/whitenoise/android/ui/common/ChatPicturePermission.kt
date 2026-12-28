package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatPictures
import dev.ipf.whitenoise.android.state.LookedUpPictures
import dev.ipf.whitenoise.android.state.PeoplePictures
import dev.ipf.whitenoise.android.state.ProfilePictures
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * The permission of the surface being drawn, which every picture it loads asks for when its download gets its turn
 * (#6279). The app provides [rememberPeoplePictures] to every screen, so a new place withholds a person until there is
 * a reason to load them. An open chat, a profile and the row of a listed person provide their own. A place that shows
 * the result of a lookup names [LookedUpPictures]. Null is a surface outside the app's screens.
 */
internal val LocalPicturePermission = staticCompositionLocalOf<PicturePermission?> { null }

/**
 * The permission the app starts every screen with. [LocalPicturePermission] can be the open chat's below a picker, and
 * that chat says nothing about the people the picker lists.
 */
internal val LocalPeoplePictures = staticCompositionLocalOf<PicturePermission?> { null }

/**
 * Whether the user follows someone right now. The root of the app keeps the answer, so a download that waits still
 * hears of an unfollow after the sheet that asked for it has closed (#6279).
 */
internal val LocalFollowsNow = staticCompositionLocalOf<(String) -> Boolean> { { false } }

/** The answer for [LocalFollowsNow], which always reads the latest [followed]. */
@Composable
internal fun rememberFollowsNow(followed: FollowedPeople): (String) -> Boolean {
    val latest by rememberUpdatedState(followed)
    return remember { { person -> latest.contains(person) } }
}

/** The permission for people without a chat of their own on the screens of the active account. */
@Composable
internal fun rememberPeoplePictures(
    appState: WhiteNoiseAppState,
    follows: (String) -> Boolean = LocalFollowsNow.current,
): PicturePermission {
    val account = appState.activeAccountRef
    return remember(appState, account, follows) { PeoplePictures(appState, account, isFollowed = follows) }
}

/**
 * The permission for people who are listed because they are in [chats], which can hold more than the loaded ones. Such
 * a list names people the user blocked as well, and their pictures never load in it.
 */
@Composable
internal fun rememberPicturesOfPeopleIn(
    appState: WhiteNoiseAppState,
    chats: List<ChatListItem>,
    accountRef: String? = appState.activeAccountRef,
): PicturePermission {
    val latest = rememberUpdatedState(chats)
    val follows = LocalFollowsNow.current
    return remember(appState, accountRef, follows) {
        val blocks = appState.runtimeMirrors.blocks
        PeoplePictures(
            appState = appState,
            accountRef = accountRef,
            others = { latest.value },
            isFollowed = follows,
            isBlocked = { person -> blocks.isBlockedOrUnresolved(accountRef, person) },
        )
    }
}

/**
 * The permission for the picture of [person] in a picker (#6279). Someone the user looked up loads, and the page that
 * was opened from a profile keeps that profile's rule. For everyone else the permission of the app's people decides,
 * and it is asked live, so a row that shows initials gets its picture as soon as there is a reason to load it.
 */
@Composable
internal fun picturesOf(
    person: RecipientSearch.Candidate,
    suggestionPictures: PicturePermission? = null,
): PicturePermission? {
    val surface = LocalPicturePermission.current
    return when {
        person.isLookedUp -> LookedUpPictures
        surface is ProfilePictures -> surface
        else -> suggestionPictures ?: LocalPeoplePictures.current ?: surface
    }
}

/**
 * Whether a place with this permission may ask for [owner]'s picture now, or draws initials. A row that has no
 * chat-list item to ask, such as a message found by a search or a person in a picker, uses it.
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
    val open = surface as? ChatPictures ?: (surface as? ProfilePictures)?.person as? ChatPictures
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
