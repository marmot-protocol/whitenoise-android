package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.mayRequest
import dev.ipf.whitenoise.android.ui.common.picturesOf

/** Scrollable review body holding destination rows (with optional role switches) and member rows. */
@Composable
internal fun GroupMembersReviewBody(
    appState: WhiteNoiseAppState,
    groups: List<MemberReviewGroup>,
    members: List<RecipientSearch.Candidate>,
    busy: Boolean,
    description: String?,
    initialAdminIds: Set<String>,
    onInitialAdminChange: ((RecipientSearch.Candidate, Boolean) -> Unit)?,
    destinationRoles: GroupReviewDestinationRoles?,
    suggestionPictures: PicturePermission? = null,
) {
    Column(
        Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (groups.size > 1 || destinationRoles != null) {
            GroupReviewDestinationList(groups, destinationRoles, busy)
        }
        description?.let { EmojiLabel(it, Modifier.padding(bottom = 8.dp)) }
        if (groups.isNotEmpty()) {
            members.forEach { member ->
                key(member.accountIdHex) {
                    GroupMemberReviewRow(
                        appState = appState,
                        member = member,
                        busy = busy,
                        initialAdminIds = initialAdminIds,
                        onInitialAdminChange = onInitialAdminChange,
                        suggestionPictures = suggestionPictures,
                    )
                }
            }
        }
    }
}

/** One compact member row; the admin switch trails it, or drops below when text is large or space is narrow. */
@Composable
internal fun GroupMemberReviewRow(
    appState: WhiteNoiseAppState,
    member: RecipientSearch.Candidate,
    busy: Boolean,
    initialAdminIds: Set<String>,
    onInitialAdminChange: ((RecipientSearch.Candidate, Boolean) -> Unit)?,
    suggestionPictures: PicturePermission? = null,
) {
    val person = rememberGroupReviewPerson(appState, member, useSuggestionPicture = suggestionPictures != null)
    val label =
        person.publicName
            ?: IdentityFormatter.short(person.identifier, prefix = 10, suffix = 8).ifBlank {
                stringResource(R.string.unknown)
            }
    val memberRole = stringResource(R.string.member)
    val spoken = groupReviewPersonDescription(person, memberRole)
    val admin = initialAdminIds.any { it.equals(member.accountIdHex, ignoreCase = true) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Give the badge and key the full row before placing the role control.
        val stacked = groupReviewStacked(maxWidth) || person.official
        val identity: @Composable (Modifier) -> Unit = { modifier ->
            val content: @Composable RowScope.() -> Unit = {
                GroupReviewPersonAvatar(member, person, GroupReviewAvatarSize, suggestionPictures)
                Column(Modifier.weight(1f)) {
                    GroupReviewPersonText(person, memberRole, copyable = false)
                }
            }
            val tagged = modifier.testTag("group.members.review.member")
            val gap = Arrangement.spacedBy(GroupReviewAvatarGap)
            if (person.identifier.isNotBlank()) {
                GroupReviewCopyRow(person.identifier, spoken, tagged, gap, content)
            } else {
                Row(tagged.heightIn(min = 48.dp), gap, Alignment.CenterVertically, content)
            }
        }
        val change = onInitialAdminChange
        when {
            change == null -> identity(Modifier.fillMaxWidth())
            stacked ->
                Column {
                    identity(Modifier.fillMaxWidth())
                    SelectedMemberRoleControl(label, admin, !busy, inset = 0.dp) { change(member, it) }
                }
            else ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    identity(Modifier.weight(1f))
                    SelectedMemberRoleControl(label, admin, !busy, compact = true) { change(member, it) }
                }
        }
    }
}

/** Lists the reviewed destinations and their optional role controls inside the scrolling body. */
@Composable
internal fun GroupReviewDestinationList(
    groups: List<MemberReviewGroup>,
    roles: GroupReviewDestinationRoles?,
    busy: Boolean,
) {
    Column(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("group.members.review.destination"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        groups.forEach { destination ->
            key(destination.id) {
                if (roles == null) {
                    GroupReviewDestinationLabel(destination)
                } else {
                    GroupReviewDestinationRoleRow(destination, roles, busy)
                }
            }
        }
    }
}

/** Provides one Admin switch per group and stacks it below the name when space is limited. */
@Composable
private fun GroupReviewDestinationRoleRow(
    destination: MemberReviewGroup,
    roles: GroupReviewDestinationRoles,
    busy: Boolean,
) {
    val admin = destination.id in roles.adminGroupIds
    val toggle: @Composable (Boolean) -> Unit = { compact ->
        SelectedMemberRoleControl(destination.name, admin, !busy, compact, inset = 0.dp) {
            roles.onAdminChange(destination.id, it)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (groupReviewStacked(maxWidth)) {
            Column {
                GroupReviewDestinationLabel(destination, Modifier.fillMaxWidth())
                toggle(false)
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                GroupReviewDestinationLabel(destination, Modifier.weight(1f))
                toggle(true)
            }
        }
    }
}

/** Shows the destination's group name and avatar. */
@Composable
private fun GroupReviewDestinationLabel(
    destination: MemberReviewGroup,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        GroupReviewAvatar(destination, 24.dp)
        EmojiLabel(
            destination.name,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A destination group's own picture, decoded single-use because no public-profile worker owns it. */
@Composable
internal fun GroupReviewAvatar(
    group: MemberReviewGroup,
    size: Dp,
) {
    Avatar(
        group.name,
        group.colorSeed,
        size,
        pictureUrl = group.pictureUrl,
        picture = group.image,
        groupAnimation = group.groupAnimation,
        pictureDomain = MediaTrustDomain.Unique,
        permission = group.permission,
    )
}

/** The reviewed person's public picture, or initials while there is no reason to load it (#6279). */
@Composable
internal fun GroupReviewPersonAvatar(
    member: RecipientSearch.Candidate,
    person: GroupReviewPerson,
    size: Dp,
    suggestionPictures: PicturePermission? = null,
) {
    val pictures = picturesOf(member, suggestionPictures)
    Avatar(
        person.publicName ?: person.identifier,
        member.accountIdHex,
        size,
        pictureUrl = person.picture,
        pictureDomain = AvatarImageLoader.publicProfiles(),
        followedAccount = member.accountIdHex,
        allowRemoteFetch = pictures?.mayRequest(member.accountIdHex) != false,
        permission = pictures,
    )
}
