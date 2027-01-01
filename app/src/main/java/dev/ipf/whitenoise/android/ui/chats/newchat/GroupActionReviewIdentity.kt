package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountDisplayNameCachedOrNull
import dev.ipf.whitenoise.android.state.isHexAccountId
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.state.presentationNpubFromReference
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.OfficialVerifiedBadge
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.emojiPlainText
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Public identity without repeating technical labels or exposing operational references. */
@Composable
internal fun GroupReviewPersonIdentity(
    appState: WhiteNoiseAppState,
    member: RecipientSearch.Candidate,
    role: String,
    modifier: Modifier = Modifier,
) {
    val person = rememberGroupReviewPerson(appState, member)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        GroupReviewPersonAvatar(member, person, 48.dp)
        GroupReviewPersonText(person, role)
    }
}

/** Identity shown for one reviewed person, with any private nickname on a separate line. */
internal data class GroupReviewPerson(
    val identifier: String,
    val displayName: String?,
    val nickname: String?,
    val picture: String?,
    val official: Boolean,
)

/** The member's public name, picture and npub as the active account currently sees them. */
@Composable
internal fun rememberGroupReviewPerson(
    appState: WhiteNoiseAppState,
    member: RecipientSearch.Candidate,
    suggestionPictures: SelectedRecipientPictures? = null,
): GroupReviewPerson {
    val revision = appState.profileRevisionForCompose
    val profile =
        remember(appState, member.accountIdHex, revision) { appState.userProfile(member.accountIdHex) }
            ?: suggestionPictures?.publishedProfiles?.get(member.accountIdHex)
    val identifier = groupReviewPublicIdentifier(appState, member)
    val keepsCapturedName = member.keepsCapturedName(profile)
    val discovered = member.searchProfile.takeIf { keepsCapturedName }
    val publicName =
        reviewMemberPublicName(profile?.name)
            ?: reviewMemberPublicName(profile?.displayName)
            ?: reviewMemberPublicName(discovered?.name)
            ?: reviewMemberPublicName(discovered?.displayName)
    val nickname =
        appState.contactNickname(member.accountIdHex)?.takeIf { it != publicName }?.let(::reviewMemberPublicName)
    val displayName =
        publicName ?: suggestionPictures?.let {
            val capturedPublicName = member.displayNameIsRealName || member.searchProfile != null
            reviewMemberPublicName(appState.profiles.notificationDisplayNameHint(member.accountIdHex))
                ?: reviewMemberPublicName(member.displayName)
                    .takeIf { nickname == null && (!capturedPublicName || keepsCapturedName) }
        }
    val publicPicture = ProfileSanitizer.protocolImageUrl(profile?.picture ?: member.searchProfile?.picture)
    val picture =
        when {
            suggestionPictures == null -> publicPicture
            else ->
                appState.suggestedPublicAvatar(member, publicPicture, suggestionPictures.published[member.accountIdHex])
        }
    val official = OfficialAccounts.isOfficialAccount(member.accountIdHex)
    return GroupReviewPerson(identifier, displayName, nickname?.takeUnless { it == displayName }, picture, official)
}

/**
 * Name, local nickname and npub, or one unknown label when nothing public exists. The npub is its own
 * copy target unless [copyable] is false because an enclosing [GroupReviewCopyRow] already copies it.
 */
@Composable
internal fun GroupReviewPersonText(
    person: GroupReviewPerson,
    role: String,
    copyable: Boolean = true,
) {
    if (person.official) {
        // The enclosing copy action already announces the public name and official status.
        val merged = !copyable && person.identifier.isNotBlank()
        FlowRow(
            modifier = if (merged) Modifier.clearAndSetSemantics {} else Modifier,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        ) {
            person.displayName?.let { EmojiLabel(it, style = MaterialTheme.typography.titleSmall) }
            OfficialVerifiedBadge(compact = true)
        }
    } else {
        person.displayName?.let { EmojiLabel(it, style = MaterialTheme.typography.titleSmall) }
    }
    groupReviewNicknameLabel(person)?.let { EmojiLabel(it) }
    if (person.identifier.isNotBlank()) {
        if (copyable) {
            GroupReviewNpub(person.identifier, role)
        } else {
            GroupReviewKeyText(person.identifier)
        }
    } else if (person.displayName == null) {
        Text(stringResource(R.string.unknown), style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Compact captured actor; the full canonical npub remains accessible and copyable. When [preferDisplayName] is true,
 * displays a plain "Account" label with the account's resolved profile name, appending its shortened key whenever
 * another signed-in account shares the same displayed name or has an unresolved cached profile name.
 */
@Composable
internal fun GroupActingAccountIdentity(
    appState: WhiteNoiseAppState,
    accountRef: String? = appState.activeAccountRef,
    modifier: Modifier = Modifier.fillMaxWidth(),
    showRole: Boolean = false,
    preferDisplayName: Boolean = false,
) {
    val account = appState.accounts.firstOrNull { it.label == accountRef } ?: return
    val identifier = appState.npubForDisplay(account.accountIdHex)
    val alignment = if (showRole) Alignment.CenterStart else Alignment.CenterEnd
    Box(modifier.testTag("group.action.acting_account"), contentAlignment = alignment) {
        val roleRes =
            if (preferDisplayName) R.string.group_action_account_role else R.string.group_action_acting_account
        val role = stringResource(roleRes)
        val revision = appState.profileRevisionForCompose
        val resolvedName: (String, String) -> String? = { idHex, npub ->
            appState.profiles
                .accountDisplayNameCachedOrNull(idHex)
                .orEmpty()
                .trim()
                .takeUnless { it.isEmpty() || abbreviatesPublicKey(it, npub) }
        }
        val displayName =
            remember(appState, account.accountIdHex, revision, preferDisplayName) {
                if (preferDisplayName) resolvedName(account.accountIdHex, identifier) else null
            }
        val hasIdentifier = identifier.isNotBlank()
        val otherAccounts = appState.accounts.filter { it.isSignedInSigningAccount() } - account
        val ambiguous =
            displayName != null &&
                hasIdentifier &&
                otherAccounts.any { other ->
                    val otherName = resolvedName(other.accountIdHex, appState.npubForDisplay(other.accountIdHex))
                    otherName == null || otherName.equals(displayName, ignoreCase = true)
                }
        val bodySmall = MaterialTheme.typography.bodySmall
        when {
            displayName != null -> {
                val content: @Composable () -> Unit = {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(role, style = bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        EmojiLabel(displayName, style = bodySmall)
                        if (ambiguous) {
                            GroupReviewKeyText(identifier, compact = true, textDirection = TextDirection.Ltr)
                        }
                    }
                }
                if (hasIdentifier) {
                    GroupReviewCopyRow(identifier, emojiPlainText("$role, $displayName, $identifier")) { content() }
                } else {
                    content()
                }
            }
            hasIdentifier -> GroupReviewNpub(identifier, role, compact = true, showRole = showRole)
            else -> Text(stringResource(R.string.group_action_account_label, account.label), style = bodySmall)
        }
    }
}

/** The local nickname line, kept separate from the public name so it is never mistaken for one. */
@Composable
internal fun groupReviewNicknameLabel(person: GroupReviewPerson): String? {
    val nickname = person.nickname ?: return null
    return stringResource(R.string.group_action_local_nickname, nickname)
}

/** What [GroupReviewPersonText] shows, spoken in order with the [role] and full npub, for a merged row. */
@Composable
internal fun groupReviewPersonDescription(
    person: GroupReviewPerson,
    role: String,
): String {
    val nickname = groupReviewNicknameLabel(person)
    val badge = if (person.official) stringResource(R.string.official_account_badge_content_description) else null
    val labels = listOfNotNull(person.displayName, badge, nickname, role, person.identifier)
    return emojiPlainText(labels.joinToString(", "))
}

/** A small visible label with a full-size copy target and complete spoken identity. */
@Composable
private fun GroupReviewNpub(
    npub: String,
    role: String,
    compact: Boolean = false,
    showRole: Boolean = false,
) {
    GroupReviewCopyRow(npub, "$role, $npub") {
        if (showRole) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    role,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                GroupReviewKeyText(npub, compact, textDirection = TextDirection.Ltr)
            }
        } else {
            GroupReviewKeyText(npub, compact)
        }
    }
}

@Composable
private fun GroupReviewKeyText(
    npub: String,
    compact: Boolean = false,
    textDirection: TextDirection = MaterialTheme.typography.bodySmall.textDirection,
) {
    Text(
        text = IdentityFormatter.short(npub, prefix = if (compact) 8 else 10, suffix = if (compact) 4 else 8),
        style = MaterialTheme.typography.bodySmall.copy(textDirection = textDirection),
    )
}

/**
 * A row of at least 48dp that copies the full [npub], announced once as [description] with a Copy action.
 * The merged description replaces the children's text, so it must name everything the row shows.
 */
@Composable
internal fun GroupReviewCopyRow(
    npub: String,
    description: String,
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    content: @Composable RowScope.() -> Unit,
) {
    val clipboard = rememberClipboardCopier()
    val copyLabel = stringResource(R.string.copy)
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clickable(onClickLabel = copyLabel, role = Role.Button) { clipboard.copy(npub) }
            .semantics(mergeDescendants = true) { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = horizontalArrangement,
        content = content,
    )
}

/** Separate destinations retain exact hidden keys without displaying group IDs. */
@Composable
internal fun GroupReviewDestinationIdentity(
    group: MemberReviewGroup,
    actionLabel: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Avatar(
            group.name,
            group.colorSeed,
            48.dp,
            pictureUrl = group.pictureUrl,
            picture = group.image,
            groupAnimation = group.groupAnimation,
            // A group's picture never decodes in the public-profile worker; without its account, single-use.
            pictureDomain = dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
            permission = group.permission,
        )
        EmojiLabel(group.name, style = MaterialTheme.typography.titleSmall)
        actionLabel?.let { Text(it) }
    }
}

/** Display only canonical npubs through the existing presentation boundary. */
internal fun groupReviewPublicIdentifier(
    appState: WhiteNoiseAppState,
    member: RecipientSearch.Candidate,
): String {
    val resolvedHex =
        if (isHexAccountId(member.accountIdHex)) {
            member.accountIdHex
        } else {
            appState.profileReferenceAccountIdHex(member.accountIdHex) ?: member.accountIdHex
        }
    return presentationNpubFromReference(
        member.npub.ifBlank { member.accountIdHex.takeIf { it.startsWith("npub1") }.orEmpty() },
        resolvedHex,
        appState::npubForDisplay,
    )
}
