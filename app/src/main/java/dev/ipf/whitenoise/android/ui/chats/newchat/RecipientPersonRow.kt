package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.core.AvatarImageLoader

/** The picker supplies its actions and status. Only the recipient's account identifies an official profile. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun RecipientPersonRow(
    person: NewMessagePerson,
    index: Int,
    count: Int,
    enabled: Boolean,
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    isFollowed: Boolean = person.candidate.isFollowing,
    followedAccount: String? = null,
    readyAccount: String? = null,
    selectionState: Boolean? = null,
    publicKeyCopyEnabled: Boolean = enabled,
    nativeDestination: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val candidate = person.candidate
    val key = personKeyPlacement(candidate.displayName, person.subtitle, candidate.npub)
    PersonRow(
        title = candidate.displayName,
        subtitle = key.subtitle,
        avatarSeed = candidate.accountIdHex,
        avatarUrl = person.avatarUrl,
        avatarDomain = AvatarImageLoader.publicProfiles(),
        officialAccount = candidate.accountIdHex,
        publicKey = key.publicKey,
        publicKeyInTitle = key.inTitle,
        modifier = modifier,
        index = index,
        count = count,
        isFollowed = isFollowed,
        followedAccount = followedAccount,
        readyAccount = readyAccount,
        selectionState = selectionState,
        enabled = enabled,
        publicKeyCopyEnabled = publicKeyCopyEnabled,
        nativeDestination = nativeDestination,
        onClick = onClick,
        onLongClick = onLongClick,
        trailing = trailing,
    )
}
