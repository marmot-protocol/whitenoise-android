package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick

/** Uses the latest identity details, with a shortened key when no search subtitle is supplied. */
internal fun groupPickerPerson(
    appState: WhiteNoiseAppState,
    candidate: RecipientSearch.Candidate,
    subtitle: String? = appState.shortNpub(candidate.accountIdHex).takeIf { it.isNotBlank() },
    refreshOnMiss: Boolean = true,
    suggestionPictures: PicturePermission? = null,
    selectedPictures: SelectedRecipientPictures? = null,
): NewMessagePerson {
    val id = candidate.accountIdHex
    val published = selectedPictures?.published?.get(id)
    val publishedProfile = selectedPictures?.publishedProfiles?.get(id)
    val searchPicture = ProfileSanitizer.protocolImageUrl(candidate.searchProfile?.picture)
    val avatar =
        if (refreshOnMiss) {
            appState.selectedSuggestedAvatar(candidate, published, searchPicture)
        } else {
            appState.localSuggestedAvatar(candidate, published, searchPicture)
        }
    val person =
        if (refreshOnMiss) {
            val live = selectedMemberLiveName(appState, id, published)
            val npub = appState.npubForDisplay(id).ifBlank { candidate.npub }
            val kept = candidate.keepsCapturedName(appState.profiles.cachedUserProfile(id) ?: publishedProfile)
            candidate.copy(
                displayName = selectedMemberDisplayName(candidate, appState, live, publishedProfile),
                displayNameIsRealName =
                    live != null || (kept && candidate.displayNameIsRealName && !candidate.hasNickname),
                hasNickname = live != null && candidate.hasNickname,
                npub = npub,
            )
        } else {
            candidate
        }
    return NewMessagePerson(person, subtitle, avatar, suggestionPictures)
}

/** Renders a chosen recipient using the picker's live permission and any retained profile update. */
internal fun selectedGroupPickerPerson(
    appState: WhiteNoiseAppState,
    candidate: RecipientSearch.Candidate,
    pictures: SelectedRecipientPictures?,
): NewMessagePerson {
    val person =
        groupPickerPerson(appState, candidate, suggestionPictures = pictures?.permission, selectedPictures = pictures)
    val profile = pictures?.publishedProfiles?.get(candidate.accountIdHex)
    val pictureRemoved = pictures?.published?.get(candidate.accountIdHex)?.avatarExplicitlyAbsent == true
    return person.copy(
        candidate = appState.selectedRecipientPreview(person.candidate, profile, pictureRemoved),
        selectedRecipient = candidate,
        selectedPublishedProfile = profile,
        selectedPictureRemoved = pictureRemoved,
    )
}

/** The direct chat already known for [accountIdHex], so a pasted or scanned key opens it like its listed row does. */
internal fun List<RecipientSearch.Candidate>.knownDirectChatId(accountIdHex: String): String? =
    firstOrNull { it.accountIdHex.equals(accountIdHex, ignoreCase = true) && it.existingDmGroupIdHex != null }
        ?.existingDmGroupIdHex

/**
 * Checked rows lead with the shared checkbox and keep long-press profile preview;
 * setup rows are non-clickable with optional role controls.
 */
@Composable
internal fun GroupCreationPersonRow(
    person: NewMessagePerson,
    index: Int,
    count: Int,
    selected: Boolean?,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    onLongClick: ((Rect?) -> Unit)? = null,
    secondaryContent: (@Composable () -> Unit)? = null,
) {
    val candidate = person.candidate
    val (profileModifier, profileClick) = rememberMeasuredControlClick { origin -> onLongClick?.invoke(origin) }
    RecipientPersonRow(
        person = person,
        modifier = profileModifier.testTag("new_group.person.${candidate.accountIdHex}"),
        index = index,
        count = count,
        // Checked people and the setup roster take their follow status from the live account.
        isFollowed = selected == false && candidate.isFollowing,
        followedAccount = candidate.accountIdHex,
        readyAccount = candidate.accountIdHex,
        selectionState = selected,
        enabled = enabled,
        publicKeyCopyEnabled = true,
        nativeDestination = candidate.accountIdHex,
        onClick = onClick,
        onLongClick = profileClick.takeIf { onLongClick != null },
        secondaryContent = secondaryContent,
    )
}

/** Memoizes [NewMessagePerson] rows so unrelated recompositions skip re-mapping the directory. */
@Composable
internal fun rememberNewMessagePeople(
    appState: WhiteNoiseAppState,
    resolvedIdentifier: Boolean,
    resolvedHex: String?,
    matches: List<RecipientSearch.Candidate>,
    addressFallback: Boolean,
    addressResultLabel: String,
    suggestionPictures: PicturePermission,
): List<NewMessagePerson> {
    val profileRevision = appState.profileRevisionForCompose
    return remember(
        resolvedIdentifier,
        resolvedHex,
        matches,
        addressFallback,
        addressResultLabel,
        profileRevision,
        suggestionPictures,
    ) {
        val displayed =
            if (resolvedIdentifier) {
                listOfNotNull(resolvedHex?.let(appState::resolvedRecipient))
            } else {
                matches
            }
        displayed.map { person ->
            listedPerson(
                appState,
                candidate = person,
                subtitle =
                    if (addressFallback) {
                        addressResultLabel
                    } else {
                        person.npub.shortRecipientKey()
                    },
                refreshOnMiss = false,
                suggestionPictures = suggestionPictures,
            )
        }
    }
}

/** One listed person with the user's own photo of them, or the picture of their profile or search result. */
internal fun listedPerson(
    appState: WhiteNoiseAppState,
    candidate: RecipientSearch.Candidate,
    subtitle: String?,
    refreshOnMiss: Boolean = true,
    suggestionPictures: PicturePermission? = null,
): NewMessagePerson {
    val avatar =
        if (refreshOnMiss) appState.selectedSuggestedAvatar(candidate) else appState.localSuggestedAvatar(candidate)
    return NewMessagePerson(
        candidate,
        subtitle,
        selectedMemberAvatarUrl(candidate, avatar),
        suggestionPictures,
    )
}
