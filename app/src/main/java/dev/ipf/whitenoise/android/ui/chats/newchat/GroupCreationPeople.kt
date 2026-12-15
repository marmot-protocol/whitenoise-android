// The file names its primary composable; its row/action model stays colocated.
@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick

/** Current native person reference plus sanitized display data; this is not a discovery cache. */
internal data class GroupCreationPerson(
    val candidate: RecipientSearch.Candidate,
    val subtitle: String?,
    val avatarUrl: String?,
)

/** Checked rows lead with the shared checkbox and keep long-press profile preview; setup rows are read-only. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming", "LongMethod") // Native measurement and input callbacks belong to the same row.
internal fun GroupCreationPersonRow(
    person: GroupCreationPerson,
    index: Int,
    count: Int,
    selected: Boolean?,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    onLongClick: ((Rect?) -> Unit)? = null,
) {
    val candidate = person.candidate
    val key = personKeyPlacement(candidate.displayName, person.subtitle, candidate.npub)
    val (profileModifier, profileClick) = rememberMeasuredControlClick { origin -> onLongClick?.invoke(origin) }
    PersonRow(
        title = candidate.displayName,
        subtitle = key.subtitle,
        avatarSeed = candidate.accountIdHex,
        avatarUrl = person.avatarUrl,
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
        publicKey = key.publicKey,
        publicKeyInTitle = key.inTitle,
        avatarDomain = AvatarImageLoader.publicProfiles(),
    )
}
