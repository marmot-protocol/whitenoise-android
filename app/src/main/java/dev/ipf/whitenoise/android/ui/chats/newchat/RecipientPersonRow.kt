package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ProfileInviteContext
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openAccountProfileWith
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.WithPicturePermission
import dev.ipf.whitenoise.android.ui.common.lookalikeSecondaryContent

/**
 * The picker supplies its actions and status. Only the recipient's account identifies an official profile. Someone
 * known only from chats that withhold their pictures shows initials (#6279).
 */
@Composable
internal fun RecipientPersonRow(
    person: NewMessagePerson,
    index: Int = 0,
    count: Int = 1,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    isFollowed: Boolean = person.candidate.isFollowing,
    followedAccount: String? = null,
    readyAccount: String? = null,
    selectionState: Boolean? = null,
    publicKeyCopyEnabled: Boolean = enabled,
    nativeDestination: String? = null,
    wrapPublicKey: Boolean = false,
    titleMaxLines: Int = 1,
    secondaryContent: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val candidate = person.candidate
    val key = personKeyPlacement(candidate.displayName, person.subtitle, candidate.npub)
    // Search can know about a follow before the first account snapshot. Keep that hint display-only:
    // it must neither hide a lookalike warning nor override a loaded list after an unfollow.
    val pendingFollow =
        candidate.isFollowing && followedAccount != null && LocalFollowedPeople.current === FollowedPeople.None
    WithPicturePermission(person.pictures) {
        PersonRow(
            title = candidate.displayName,
            subtitle = key.subtitle,
            avatarSeed = candidate.accountIdHex,
            avatarUrl = person.avatarUrl,
            avatarDomain = AvatarImageLoader.publicProfiles(),
            allowRemoteAvatarFetch = candidate.mayRequestPicture,
            officialAccount = candidate.accountIdHex,
            publicKey = key.publicKey,
            publicKeyInTitle = key.inTitle,
            modifier = modifier,
            index = index,
            count = count,
            isFollowed = isFollowed || pendingFollow,
            followedAccount = followedAccount,
            readyAccount = readyAccount,
            selectionState = selectionState,
            enabled = enabled,
            publicKeyCopyEnabled = publicKeyCopyEnabled,
            nativeDestination = nativeDestination,
            onClick = onClick,
            onLongClick = onLongClick,
            wrapPublicKey = wrapPublicKey,
            titleMaxLines = titleMaxLines,
            secondaryContent =
                lookalikeSecondaryContent(
                    candidate.takeUnless { isFollowed }?.lookalikeCandidate(),
                    secondaryContent,
                    candidatePictureUrl = candidate.searchProfile?.picture,
                ),
            trailing = trailing,
        )
    }
}

/** Discovery can have raw labels and an address before a profile reaches the local cache. */
private fun RecipientSearch.Candidate.lookalikeCandidate() =
    LookalikeCandidate(
        accountIdHex,
        listOfNotNull(searchProfile?.displayName, searchProfile?.name),
        searchProfile?.nip05,
    )

/** Reject callbacks from an old picker even before Compose disposes it. */
internal fun WhiteNoiseAppState.ownsRecipientPicker(
    account: String?,
    runtime: Int,
): Boolean =
    account != null &&
        activeAccountRef == account &&
        runtimeGeneration == runtime &&
        !signOutInProgress &&
        !wipeInProgress

/**
 * Keep the row origin and discovery context while a missing display key resolves off the main thread. The profile of
 * someone known only from chats that withhold their pictures opens as part of such a chat (#6279).
 */
internal fun WhiteNoiseAppState.presentCandidateProfile(
    candidate: RecipientSearch.Candidate,
    origin: Rect?,
    isCurrent: () -> Boolean,
) {
    /** Presents the person under [npub], with what discovery already knows. */
    fun present(npub: String) {
        if (!isCurrent()) return
        if (candidate.searchProfile != null) {
            presentDiscoveredProfile(npub, candidate.searchProfile, origin = origin)
        } else {
            presentProfile(npub, origin = origin)
        }
    }

    /** Opens the profile, at once or after its key is known. */
    fun open() =
        if (candidate.npub.isBlank()) {
            openAccountProfileWith(candidate.accountIdHex, ::present)
        } else {
            present(candidate.npub)
        }

    if (!isCurrent()) return
    val chat = candidate.knownFromChats?.withheldByChatIdHex
    if (chat == null) {
        open()
    } else {
        val invite = ProfileInviteContext(activeAccountRef, chat, withheldAtOpening = true)
        pendingProfileSheet.openedFrom(invite, ::open)
    }
}
