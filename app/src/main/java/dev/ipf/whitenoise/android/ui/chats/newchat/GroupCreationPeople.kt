package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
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
): NewMessagePerson {
    val id = candidate.accountIdHex
    val avatar = if (refreshOnMiss) appState.contactAvatarSource(id) else appState.localSuggestedAvatar(id)
    return NewMessagePerson(
        candidate.copy(
            displayName = selectedMemberDisplayName(candidate, appState, refreshOnMiss),
            npub = appState.npubForDisplay(id).ifBlank { candidate.npub },
        ),
        subtitle,
        selectedMemberAvatarUrl(candidate, avatar),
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
    identifierQuery: Boolean,
    resolutionHex: String?,
    resolvedHex: String?,
    matches: List<RecipientSearch.Candidate>,
    addressFallback: Boolean,
    addressResultLabel: String,
): List<NewMessagePerson> {
    val profileRevision = appState.profileRevisionForCompose
    return remember(
        identifierQuery,
        resolutionHex,
        resolvedHex,
        matches,
        addressFallback,
        addressResultLabel,
        profileRevision,
    ) {
        val displayed =
            if (identifierQuery && resolutionHex != null) {
                resolvedHex
                    ?.let {
                        val npub = appState.npubForDisplay(it)
                        listOf(RecipientSearch.Candidate(it, appState.displayName(it), npub, isLookedUp = true))
                    }.orEmpty()
            } else {
                matches
            }
        displayed.map { person ->
            listedPerson(
                appState,
                candidate = person.copy(npub = appState.npubForDisplay(person.accountIdHex).ifBlank(person::npub)),
                subtitle =
                    if (addressFallback) {
                        addressResultLabel
                    } else {
                        appState.shortNpub(person.accountIdHex).takeIf { it.isNotBlank() }
                    },
                refreshOnMiss = false,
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
): NewMessagePerson {
    val id = candidate.accountIdHex
    val avatar = if (refreshOnMiss) appState.contactAvatarSource(id) else appState.localSuggestedAvatar(id)
    return NewMessagePerson(
        candidate,
        subtitle,
        avatar ?: ProfileSanitizer.protocolImageUrl(candidate.searchProfile?.picture),
    )
}
