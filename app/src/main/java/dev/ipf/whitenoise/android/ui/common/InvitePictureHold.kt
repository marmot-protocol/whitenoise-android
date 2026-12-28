package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingProfileSheet
import dev.ipf.whitenoise.android.state.ProfileInviteContext
import dev.ipf.whitenoise.android.state.ProfilePictures
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.holdsInvitePictures
import dev.ipf.whitenoise.android.state.picturesFrom

/**
 * Keeps one person's published pictures from loading while the user is not in the [invite] chat their profile was
 * opened from (#6279). [personHex] is null while that person's key is still being read, and then everyone's pictures
 * wait.
 */
@Immutable
internal data class InvitePictureHold(
    val invite: ProfileInviteContext,
    val personHex: String?,
    private val sheet: PendingProfileSheet,
) {
    /** Whether a picture of [owner] waits for the user to join. */
    fun covers(owner: String?): Boolean = personHex == null || personHex.equals(owner, ignoreCase = true)

    /** Runs [open] for [owner]'s profile, which belongs to the same chat while their pictures wait for it. */
    fun openingProfile(
        owner: String,
        open: () -> Unit,
    ) = if (covers(owner)) sheet.openedFrom(invite, open) else open()
}

/** The hold over the surface being drawn, which [Avatar] applies to every picture of that person. */
internal val LocalInvitePictureHold = staticCompositionLocalOf<InvitePictureHold?> { null }

/**
 * Draws [content] with [personHex]'s pictures held while [invite] is unanswered or a chat the user is no longer in, or
 * for a list of people while nothing the user knows them from lets their picture load. Leaving holds them and joining
 * releases them in place, and the user's own pictures never wait. [conversation] is the open page, which knows the
 * answer before the chat list. While nothing is held, a download that had to wait still asks when its turn comes. The
 * person of a profile without an origin was looked up, so their pictures load.
 */
@Suppress("FunctionNaming")
@Composable
internal fun HoldInvitePictures(
    appState: WhiteNoiseAppState,
    conversation: ConversationController?,
    invite: ProfileInviteContext?,
    personHex: String?,
    content: @Composable () -> Unit,
) {
    val people = rememberPeoplePictures(appState)
    val held by remember(appState, conversation, invite, personHex, people) {
        derivedStateOf {
            when {
                invite == null -> false
                invite.groupIdHex == null -> !people.allows(personHex)
                else -> appState.holdsInvitePictures(invite, conversation)
            }
        }
    }
    val self = personHex != null && personHex.equals(appState.activeAccount?.accountIdHex, ignoreCase = true)
    // A profile opened from here starts withheld, also when the user left only after this one opened.
    val origin = invite?.takeIf { held && !self }?.copy(withheldAtOpening = true)
    val hold = origin?.let { InvitePictureHold(it, personHex, appState.pendingProfileSheet) }
    val permission =
        remember(appState, conversation, invite, personHex, people) {
            ProfilePictures(appState.picturesFrom(invite, conversation, people), personHex, people)
        }
    CompositionLocalProvider(
        LocalInvitePictureHold provides hold,
        LocalPicturePermission provides permission,
        content = content,
    )
}
