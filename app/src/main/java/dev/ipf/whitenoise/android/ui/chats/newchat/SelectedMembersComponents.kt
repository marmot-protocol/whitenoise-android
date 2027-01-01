package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.defaultPseudonymOrNull
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.account.StartingAccountIndicator
import dev.ipf.whitenoise.android.ui.chats.chatsExplanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionConfirmBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.emojiPlainText
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * Selection holds a frozen [RecipientSearch.Candidate], so the name it captured
 * can be a short-npub placeholder taken before the profile resolved. Prefer the
 * live lookup and keep the captured/ephemeral name only as a fallback.
 */
internal fun selectedMemberDisplayName(
    member: RecipientSearch.Candidate,
    liveDisplayName: String?,
): String {
    val name =
        liveDisplayName?.takeIf { it.isNotBlank() }
            ?: ProfileSanitizer.displayName(member.searchProfile?.displayName)
            ?: ProfileSanitizer.displayName(member.searchProfile?.name)
            ?: member.displayName
    return if (IdentityFormatter.isNostrIdentityFallback(name)) {
        IdentityFormatter.short(name, prefix = 10, suffix = 8)
    } else {
        name
    }
}

/** Keeps the current published name when the shared presentation is evicted during this picker visit. */
internal fun selectedMemberLiveName(
    appState: WhiteNoiseAppState,
    accountIdHex: String,
    published: ProfilePresentation?,
): String? =
    appState.contactDisplayNameCachedOrNull(accountIdHex)
        ?: published?.displayName?.takeUnless { appState.profiles.hasCachedPresentation(accountIdHex) }

/** Uses the latest public name or a valid alternative for the selected row. */
internal fun selectedMemberDisplayName(
    member: RecipientSearch.Candidate,
    appState: WhiteNoiseAppState,
    live: String? = appState.contactDisplayNameCachedOrNull(member.accountIdHex),
    publishedProfile: UserProfileMetadataFfi? = null,
): String {
    if (live != null) return selectedMemberDisplayName(member, live)
    val id = member.accountIdHex
    appState.requestProfile(id)
    val profile = appState.profiles.cachedUserProfile(id) ?: publishedProfile
    return when {
        !member.displayNameIsRealName && IdentityFormatter.isNostrIdentityFallback(member.displayName) ->
            appState.defaultPseudonymOrNull(id) ?: selectedMemberDisplayName(member, null)
        !member.hasNickname && member.keepsCapturedName(profile) -> selectedMemberDisplayName(member, null)
        !member.hasNickname && !member.displayNameIsRealName ->
            selectedMemberDisplayName(member.copy(searchProfile = null), null)
        else ->
            appState.defaultPseudonymOrNull(id) ?: appState
                .npubForDisplay(id)
                .ifBlank { member.npub }
                .shortRecipientKey()
                .orEmpty()
    }
}

internal fun selectedMemberAvatarUrl(
    member: RecipientSearch.Candidate,
    localAvatarUrl: String?,
): String? = localAvatarUrl ?: ProfileSanitizer.protocolImageUrl(member.searchProfile?.picture)

/**
 * Presents a caller-owned recipient selection; callbacks never commit membership themselves.
 * A non-null [onInitialAdminChange] enables per-person roles, with an empty [initialAdminIds] default
 * selecting members. Other selection flows omit that callback and show no role controls. [busy]
 * prevents changes, removal and confirmation while the captured invitation is being submitted.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongMethod")
internal fun SelectedMembersReviewScreen(
    members: List<RecipientSearch.Candidate>,
    appState: WhiteNoiseAppState,
    busy: Boolean,
    onBack: () -> Unit,
    onRemove: (RecipientSearch.Candidate) -> Unit,
    onConfirm: () -> Unit,
    confirmIcon: ImageVector,
    confirmLabel: String,
    initialAdminIds: Set<String> = emptySet(),
    onInitialAdminChange: ((RecipientSearch.Candidate, Boolean) -> Unit)? = null,
    startingAs: StartingAccount? = null,
    suggestionPictures: SelectedRecipientPictures? = null,
) {
    WhiteNoiseScaffold(
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets,
        topBar = {
            WhiteNoiseTopBar(
                title = stringResource(R.string.review_selection),
                onBack = onBack,
                navigationEnabled = !busy,
                titleContent = {
                    Column {
                        Text(stringResource(R.string.review_selection))
                        Text(
                            pluralStringResource(R.plurals.selected_members_count, members.size, members.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = { StartingAccountIndicator(startingAs) },
            )
        },
        bottomBar = {
            WhiteNoiseSelectionConfirmBar(
                label = confirmLabel,
                count = members.size,
                onClick = { if (!busy) onConfirm() },
                busy = busy,
                icon = confirmIcon,
                buttonModifier = Modifier.testTag(SELECTED_MEMBERS_CONFIRM_TAG),
            )
        },
    ) { padding ->
        // The bar's tint follows the list position, so removing people back to a short list clears it.
        val listState = rememberLazyListState()
        WhiteNoiseLazyColumn(
            modifier = Modifier.fillMaxWidth().padding(padding).trackWhiteNoiseHeader(listState),
            state = listState,
            contentPadding = PaddingValues(bottom = Dimens.spaceXl),
        ) {
            items(members, key = { it.accountIdHex }) { member ->
                val person = selectedGroupPickerPerson(appState, member, suggestionPictures)
                val memberName = person.candidate.displayName
                Column(Modifier.fillMaxWidth()) {
                    RecipientPersonRow(
                        person = person,
                        isFollowed = false,
                        followedAccount = member.accountIdHex,
                        titleMaxLines = Int.MAX_VALUE,
                        trailing = {
                            IconButton(
                                onClick = { onRemove(member) },
                                enabled = !busy,
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_close),
                                    contentDescription =
                                        stringResource(R.string.remove_member_named, emojiPlainText(memberName)),
                                )
                            }
                        },
                    )
                    onInitialAdminChange?.let { change ->
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                            SelectedMemberRoleControl(
                                name = memberName,
                                admin = initialAdminIds.any { it.equals(member.accountIdHex, ignoreCase = true) },
                                enabled = !busy,
                                onChange = { change(member, it) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The admin toggle with a 48dp target and one spoken label. By default it is a separate full-width row
 * clear of member identity, its content inset by [inset]; [compact] instead sizes it to its content so it
 * can trail a member row.
 */
@Composable
internal fun SelectedMemberRoleControl(
    name: String,
    admin: Boolean,
    enabled: Boolean,
    compact: Boolean = false,
    inset: Dp = Dimens.spaceSm,
    onChange: (Boolean) -> Unit,
) {
    val adminLabel = stringResource(R.string.admin)
    val spokenName = emojiPlainText(name)
    val explanation = chatsExplanation(R.string.admin, R.string.explanation_new_message_admin)
    Row(
        (if (compact) Modifier else Modifier.fillMaxWidth())
            .heightIn(min = 48.dp)
            .explainOnLongPress(explanation)
            .toggleable(value = admin, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(start = if (compact) 8.dp else inset, end = if (compact) 0.dp else inset)
            .semantics { contentDescription = "$adminLabel, $spokenName" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (compact) {
            Text(adminLabel, style = MaterialTheme.typography.labelMedium)
        } else {
            Text(adminLabel, modifier = Modifier.weight(1f))
        }
        Switch(checked = admin, onCheckedChange = null, enabled = enabled)
    }
}

internal const val SELECTED_MEMBERS_CONFIRM_TAG = "selected_members_confirm"
