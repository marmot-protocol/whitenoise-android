package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.canonicalNpubFromHex
import dev.ipf.whitenoise.android.state.ProfileInviteContext
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openAccountProfileWith
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.WithPicturePermission
import dev.ipf.whitenoise.android.ui.common.lookalikeSecondaryContent
import dev.ipf.whitenoise.android.ui.common.mayRequest
import dev.ipf.whitenoise.android.ui.common.picturesOf

/**
 * The picker supplies its actions and status. Only the recipient's account identifies an official profile. The person
 * shows initials until [picturesOf] has a reason to load their picture (#6279).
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
    val npub =
        remember(candidate.accountIdHex, candidate.displayName, candidate.npub) {
            if (candidate.displayName.isBlank() && candidate.npub.isBlank()) {
                canonicalNpubFromHex(candidate.accountIdHex).orEmpty()
            } else {
                candidate.npub
            }
        }
    val title = candidate.displayName.ifBlank { npub.shortRecipientKey().orEmpty() }
    val key = personKeyPlacement(title, person.subtitle, npub)
    // Search can know about a follow before the first account snapshot. Keep that hint display-only:
    // it must neither hide a lookalike warning nor override a loaded list after an unfollow.
    val pendingFollow =
        candidate.isFollowing && followedAccount != null && LocalFollowedPeople.current === FollowedPeople.None
    val warningCandidate = person.selectedRecipient ?: candidate
    val pictures = picturesOf(candidate, person.suggestionPictures)
    WithPicturePermission(pictures) {
        PersonRow(
            title = title,
            subtitle = key.subtitle,
            avatarSeed = candidate.accountIdHex,
            avatarUrl = person.avatarUrl,
            avatarDomain = AvatarImageLoader.publicProfiles(),
            allowRemoteAvatarFetch = pictures?.mayRequest(candidate.accountIdHex) != false,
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
                    warningCandidate
                        .takeUnless { isFollowed }
                        ?.lookalikeCandidate(selected = person.selectedRecipient != null),
                    secondaryContent,
                    candidatePictureUrl = candidate.searchProfile?.picture,
                    selectedTitle = title.takeIf { person.selectedRecipient != null },
                    selectedRecipient = person.selectedRecipient,
                    selectedPublishedProfile = person.selectedPublishedProfile,
                    selectedPictureRemoved = person.selectedPictureRemoved,
                ),
            trailing = trailing,
        )
    }
}

/** Keeps the local profile already known when this directory result is chosen. */
internal fun RecipientSearch.Candidate.forSelection(appState: WhiteNoiseAppState): RecipientSearch.Candidate =
    if (searchProfile == null) {
        this
    } else {
        copy(cachedProfileAtSelection = appState.profiles.cachedUserProfile(accountIdHex))
    }

/** A selected row supplies its current sender hint separately from the captured public claims. */
private fun RecipientSearch.Candidate.lookalikeCandidate(selected: Boolean) =
    LookalikeCandidate(
        accountIdHex,
        listOfNotNull(
            displayName.takeIf {
                displayNameIsRealName && !hasNickname && !(selected && displayNameIsNotificationHint)
            },
            searchProfile?.displayName,
            searchProfile?.name,
        ),
        searchProfile?.nip05,
    )

/** Opens a selected person's profile with the same current claims as the picker row. */
internal fun WhiteNoiseAppState.selectedRecipientPreview(
    candidate: RecipientSearch.Candidate,
    publishedProfile: UserProfileMetadataFfi?,
    pictureRemoved: Boolean,
): RecipientSearch.Candidate {
    val directory = candidate.searchProfile ?: return candidate
    val profile = profiles.cachedUserProfile(candidate.accountIdHex) ?: publishedProfile
    val preview = if (candidate.keepsCapturedName(profile)) directory else profile
    return candidate.copy(searchProfile = if (pictureRemoved) preview?.copy(picture = null) else preview)
}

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
 * Keep the row origin and discovery context while a missing display key resolves off the main thread. The profile
 * follows the same rule for its pictures as the row (#6279): someone the user looked up loads, a page that belongs to a
 * chat keeps that chat as the origin, and for everyone else the profile names a list of people as its origin.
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
    if (candidate.isLookedUp || pendingProfileSheet.openingInvite != null) {
        open()
    } else {
        val list = ProfileInviteContext(activeAccountRef, groupIdHex = null, withheldAtOpening = true)
        pendingProfileSheet.openedFrom(list, ::open)
    }
}
