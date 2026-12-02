package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.account.StartingAccountIndicator
import dev.ipf.whitenoise.android.ui.chats.chatsExplanation
import dev.ipf.whitenoise.android.ui.common.PersonAvatar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.abbreviatesPublicKey
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.emojiPlainText
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.floatingControlFabElevation

private const val SUMMARY_AVATAR_OVERLAP_DP = 20
private const val SUMMARY_AVATAR_COUNT = 3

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

internal fun selectedMemberDisplayName(
    member: RecipientSearch.Candidate,
    appState: WhiteNoiseAppState,
): String {
    val live = appState.contactDisplayNameCachedOrNull(member.accountIdHex)
    // Same in-composition prefetch appState.displayName() would have done.
    if (live == null) appState.requestProfile(member.accountIdHex)
    return selectedMemberDisplayName(member, live)
}

internal fun selectedMemberAvatarUrl(
    member: RecipientSearch.Candidate,
    localAvatarUrl: String?,
): String? = localAvatarUrl ?: ProfileSanitizer.protocolImageUrl(member.searchProfile?.picture)

/** Summarizes selected contacts through the current viewer's local labels and pictures. */
@Composable
@Suppress("FunctionNaming")
internal fun SelectedMemberSummary(
    members: List<RecipientSearch.Candidate>,
    appState: WhiteNoiseAppState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val reviewSelectionLabel = stringResource(R.string.review_selected_members)
    val displayedAvatarCount = members.size.coerceAtMost(SUMMARY_AVATAR_COUNT)
    val avatarStackWidth =
        (32 + (displayedAvatarCount - 1).coerceAtLeast(0) * SUMMARY_AVATAR_OVERLAP_DP).dp
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(Radii.lg),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceXs)
                .semantics { contentDescription = reviewSelectionLabel },
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
        ) {
            Box(modifier = Modifier.width(avatarStackWidth)) {
                members.take(SUMMARY_AVATAR_COUNT).forEachIndexed { index, member ->
                    Box(modifier = Modifier.padding(start = (index * SUMMARY_AVATAR_OVERLAP_DP).dp)) {
                        PersonAvatar(
                            title = selectedMemberDisplayName(member, appState),
                            seed = member.accountIdHex,
                            size = WhiteNoiseSizes.AvatarSmall,
                            pictureUrl = selectedMemberPicture(member, appState),
                        )
                    }
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    pluralStringResource(R.plurals.selected_members_count, members.size, members.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                EmojiLabel(
                    members.joinToString { member -> selectedMemberDisplayName(member, appState) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Presents a caller-owned recipient selection; callbacks never commit membership themselves.
 * A non-null [onInitialAdminChange] enables per-person roles, with an empty [initialAdminIds] default
 * selecting members. Other selection flows omit that callback and show no role controls. [busy]
 * prevents changes, removal and confirmation while the captured invitation is being submitted.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming", "LongMethod")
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
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { if (!busy) onConfirm() },
                modifier =
                    Modifier
                        // Registered so the floating dictation capsule stacks above Confirm instead of covering it.
                        .floatingDictationAnchor()
                        .testTag(SELECTED_MEMBERS_CONFIRM_TAG)
                        .then(if (busy) Modifier.semantics { disabled() } else Modifier),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                elevation = floatingControlFabElevation(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(confirmIcon, contentDescription = null)
                    }
                    Spacer(Modifier.width(Dimens.spaceSm))
                    Text(confirmLabel)
                }
            }
        },
    ) { padding ->
        // The bar's tint follows the list position, so removing people back to a short list clears it.
        val listState = rememberLazyListState()
        WhiteNoiseLazyColumn(
            modifier = Modifier.fillMaxWidth().padding(padding).trackWhiteNoiseHeader(listState),
            state = listState,
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            items(members, key = { it.accountIdHex }) { member ->
                val memberName = selectedMemberDisplayName(member, appState)
                val memberNpub = appState.npubForDisplay(member.accountIdHex)
                // Only an abbreviation of this member's own key is a key title; a name starting npub1 stays a name.
                val nameIsKey = abbreviatesPublicKey(memberName, memberNpub)
                Column(Modifier.fillMaxWidth()) {
                    PersonRow(
                        title = memberName,
                        subtitle =
                            appState.shortNpub(member.accountIdHex).takeIf {
                                it.isNotBlank() && !nameIsKey
                            },
                        // The copy reads the member's own canonical key, never the displayed short label (#3565).
                        publicKey = memberNpub,
                        publicKeyInTitle = nameIsKey,
                        avatarSeed = member.accountIdHex,
                        avatarUrl = selectedMemberAvatarUrl(member, appState.contactAvatarSource(member.accountIdHex)),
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
                        avatarDomain = AvatarImageLoader.publicProfiles(),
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
@Suppress("FunctionNaming")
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

/** Active-account private picture wins before the search result's published avatar. */
private fun selectedMemberPicture(
    member: RecipientSearch.Candidate,
    appState: WhiteNoiseAppState,
): String? = selectedMemberAvatarUrl(member, appState.contactAvatarSource(member.accountIdHex))
