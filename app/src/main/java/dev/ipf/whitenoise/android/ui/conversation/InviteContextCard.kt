@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardTargetMembersRevision
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.presentAccountProfileAsync
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.state.userProfile
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.OfficialAccountTrustStatus
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.profile.personSharedGroupsForProfile
import dev.ipf.whitenoise.android.ui.theme.ConnectedRowShape
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.connectedRowBorder

internal const val INVITE_CONTEXT_CARD_TAG = "invite.context.card"
internal const val INVITE_CONTEXT_HEADER_TAG = "invite.context.header"
internal const val INVITE_CONTEXT_PRIVACY_TAG = "invite.context.privacy"

private val MaxInviteContextCardWidth = 520.dp
private val InviterAvatarSize = 48.dp
private val VerifiedBadgeSize = 16.dp
private val SignalIconSize = 20.dp
private val PrivacyIconSize = 18.dp
private const val SHORT_NPUB_PREFIX = 10
private const val SHORT_NPUB_SUFFIX = 8

/** Wires live app and conversation state into [InvitePreviewPlaceholder]'s context card. */
@Composable
internal fun ConversationInvitePreview(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
) {
    val context = rememberInviteTrustContext(appState, controller)
    val inviterHex = context.inviterAccountIdHex
    InvitePreviewPlaceholder(
        inviterName = context.inviterName,
        inviterAccountId = inviterHex,
        trustContext = context,
        onOpenInviterProfile =
            inviterHex?.let { hex ->
                { appState.presentAccountProfileAsync(hex, origin = null) }
            },
    )
}

/** Derives [InviteTrustContext] from already-held state; never triggers remote fetches before accept. */
@Composable
internal fun rememberInviteTrustContext(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): InviteTrustContext {
    val followedPeople = LocalFollowedPeople.current
    val boundAccountRef = controller.boundAccountRef
    val activeAccountRef = appState.activeAccountRef
    val sameAccount = boundAccountRef == null || boundAccountRef == activeAccountRef
    val inviterHex = controller.inviteAccount
    val inviterProfile = inviterHex?.let { appState.userProfile(it) }
    val cleanNip05 = sanitizedInviteNip05(inviterProfile?.nip05)
    val relationshipRevision = appState.relationshipRevision
    val isInviterFollowed =
        inviterHex?.takeIf { sameAccount }?.let {
            followedPeople.followingOrNull(activeAccountRef, relationshipRevision, it)
        }
    val shortNpub =
        inviterHex?.let { hex ->
            appState.profileAccountRevisionForCompose(hex)
            appState.profiles.npubs
                .get(hex)
                ?.takeIf(String::isNotBlank)
                ?.let { IdentityFormatter.short(it, prefix = SHORT_NPUB_PREFIX, suffix = SHORT_NPUB_SUFFIX) }
        }
    appState.forwardTargetMembersRevision
    val sharedGroups = inviterHex?.takeIf { sameAccount }?.let { appState.personSharedGroupsForProfile(it) }
    return buildInviteTrustContext(
        InviteTrustInputs(
            inviterAccountIdHex = inviterHex,
            inviterName = inviterHex?.let { appState.chatMemberTitle(it) },
            inviterShortNpub = shortNpub,
            inviterNip05 = cleanNip05,
            inviterNip05ResolvedHex = resolveInviteNip05FromCacheOnly(cleanNip05),
            isInviterFollowed = isInviterFollowed,
            sharedGroupCount = resolvedSharedGroupCount(sharedGroups),
            isGroupInvite = !controller.isDm,
            selfAccountIdHex = controller.boundAccountIdHex ?: appState.activeAccount?.accountIdHex,
            currentGroupIdHex = controller.group.groupIdHex,
            memberAccountIdsHex = controller.members.map { it.memberIdHex },
            totalMemberCount = controller.memberCount,
            activeChats = if (sameAccount) appState.forwardTargets() else emptyList(),
            isAccountFollowed = { hex ->
                sameAccount && followedPeople.followingOrNull(activeAccountRef, relationshipRevision, hex) == true
            },
            inviterAvatarSource = inviterHex?.let { appState.privateContactAvatarSource(it, boundAccountRef) },
            inviterPublishedName =
                inviterProfile?.displayName?.takeIf(String::isNotBlank)
                    ?: inviterProfile?.name?.takeIf(String::isNotBlank),
        ),
    )
}

/** Material 3 Expressive welcome request context card shown above the Accept/Decline bar. */
@Composable
internal fun InviteContextCard(
    context: InviteTrustContext,
    onOpenInviterProfile: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val trustRows = buildTrustSignalRows(context)
    Box(
        modifier = modifier.testTag(INVITE_CONTEXT_CARD_TAG),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .widthIn(max = MaxInviteContextCardWidth)
                    .fadingVerticalScroll()
                    .padding(WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.ConversationCluster),
        ) {
            InviteContextInviterHeader(context = context, onOpenInviterProfile = onOpenInviterProfile)
            OfficialAccountTrustStatus(
                accountIdHexOrNpub = context.inviterAccountIdHex,
                displayName = context.inviterPublishedName,
                nip05 = context.inviterNip05,
            )
            if (trustRows.isNotEmpty()) InviteContextTrustSignals(rows = trustRows)
            InviteContextPrivacyDisclosure()
        }
    }
}

@Composable
private fun InviteContextInviterHeader(
    context: InviteTrustContext,
    onOpenInviterProfile: (() -> Unit)?,
) {
    val displayTitle = context.inviterName?.takeIf(String::isNotBlank) ?: stringResource(R.string.someone)
    val shortNpub = context.inviterShortNpub?.takeIf { it.isNotBlank() && !it.equals(displayTitle, ignoreCase = true) }
    val viewProfileLabel = stringResource(R.string.invite_context_view_profile)
    val clickModifier =
        onOpenInviterProfile?.let {
            Modifier.clickable(role = Role.Button, onClickLabel = viewProfileLabel, onClick = it)
        } ?: Modifier
    Surface(
        modifier = Modifier.fillMaxWidth().testTag(INVITE_CONTEXT_HEADER_TAG).semantics(mergeDescendants = true) {},
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = amoledOutlineBorder(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().then(clickModifier).padding(WhiteNoiseSpacing.CompactScreenMargin),
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.ConversationCluster),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.clearAndSetSemantics {}) {
                Avatar(
                    title = displayTitle,
                    seed = context.inviterAccountIdHex ?: displayTitle,
                    size = InviterAvatarSize,
                    pictureUrl = context.inviterAvatarSource,
                    pictureDomain = AvatarImageLoader.publicProfiles(),
                    allowRemoteFetch = false,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related / 2)) {
                EmojiLabel(
                    text = displayTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                InviteContextIdentifierLine(context.inviterNip05, context.inviterNip05Verified)
                shortNpub?.let { key ->
                    Text(
                        text = key,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
            }
            if (onOpenInviterProfile != null) {
                Icon(
                    painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun InviteContextIdentifierLine(
    nip05: String?,
    verified: Boolean,
) {
    if (verified && !nip05.isNullOrBlank()) {
        val domainColor = MaterialTheme.colorScheme.onSurface
        val localColor = MaterialTheme.colorScheme.onSurfaceVariant
        val formatted =
            remember(nip05, domainColor, localColor) {
                val split = splitNip05ForEmphasis(nip05)
                buildAnnotatedString {
                    if (split == null) {
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = domainColor)) { append(nip05) }
                    } else {
                        withStyle(SpanStyle(color = localColor)) { append(split.first) }
                        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = domainColor)) {
                            append(split.second)
                        }
                    }
                }
            }
        Row(
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related / 2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_verified_filled),
                contentDescription = stringResource(R.string.profile_nip05_verified),
                modifier = Modifier.size(VerifiedBadgeSize),
                tint = MaterialTheme.colorScheme.onSurface,
            )
            // Wrap in full so long local parts or subdomains never truncate the registrable root domain.
            Text(formatted, style = MaterialTheme.typography.bodyMedium)
        }
    } else {
        Text(
            text = stringResource(R.string.invite_context_no_verified_identifier),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private enum class TrustSignalTone {
    POSITIVE,
    NEUTRAL,
    CAUTION,
}

private data class TrustSignalRowModel(
    @DrawableRes val icon: Int,
    val label: String,
    val tone: TrustSignalTone,
)

@Composable
private fun InviteContextTrustSignals(rows: List<TrustSignalRowModel>) {
    Column(modifier = Modifier.fillMaxWidth()) {
        rows.forEachIndexed { index, row ->
            InviteContextTrustSignalRow(row = row, index = index, count = rows.size)
        }
    }
}

@Composable
private fun buildTrustSignalRows(context: InviteTrustContext): List<TrustSignalRowModel> {
    val official = OfficialAccounts.isOfficialAccount(context.inviterAccountIdHex)
    val followRow =
        when (context.isInviterFollowed) {
            true -> {
                val label =
                    context.inviterName
                        ?.takeIf(String::isNotBlank)
                        ?.let { stringResource(R.string.invite_context_following_inviter, it) }
                        ?: stringResource(R.string.invite_context_following_person)
                TrustSignalRowModel(R.drawable.ic_how_to_reg, label, TrustSignalTone.POSITIVE)
            }
            false ->
                TrustSignalRowModel(
                    icon = if (official) R.drawable.ic_person else R.drawable.ic_gpp_maybe,
                    label = stringResource(R.string.invite_context_not_in_follows),
                    tone = if (official) TrustSignalTone.NEUTRAL else TrustSignalTone.CAUTION,
                )
            null -> null
        }
    val sharedGroupsRow =
        when (val count = context.sharedGroupCount) {
            null -> null
            0 ->
                TrustSignalRowModel(
                    icon = if (official) R.drawable.ic_group else R.drawable.ic_gpp_maybe,
                    label = stringResource(R.string.invite_context_no_shared_groups),
                    tone = if (official) TrustSignalTone.NEUTRAL else TrustSignalTone.CAUTION,
                )
            else ->
                TrustSignalRowModel(
                    icon = R.drawable.ic_group,
                    label = pluralStringResource(R.plurals.invite_context_shared_groups, count, count),
                    tone = TrustSignalTone.POSITIVE,
                )
        }
    return listOfNotNull(followRow, sharedGroupsRow, buildRosterSignalRow(context, official))
}

@Composable
private fun buildRosterSignalRow(
    context: InviteTrustContext,
    official: Boolean,
): TrustSignalRowModel? =
    when {
        !context.showsGroupRosterSignal -> null
        context.knownMemberCount > 0 ->
            TrustSignalRowModel(
                icon = R.drawable.ic_supervisor_account,
                label =
                    pluralStringResource(
                        R.plurals.invite_context_known_members,
                        context.knownMemberCount,
                        context.knownMemberCount,
                        context.otherMemberCount,
                    ),
                // Keep inviter-chosen roster rows neutral when the inviter is not followed or official.
                tone =
                    if (context.isInviterFollowed == true || official) {
                        TrustSignalTone.POSITIVE
                    } else {
                        TrustSignalTone.NEUTRAL
                    },
            )
        else ->
            TrustSignalRowModel(
                icon = if (official) R.drawable.ic_supervisor_account else R.drawable.ic_gpp_maybe,
                label = stringResource(R.string.invite_context_no_known_members),
                tone = if (official) TrustSignalTone.NEUTRAL else TrustSignalTone.CAUTION,
            )
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InviteContextTrustSignalRow(
    row: TrustSignalRowModel,
    index: Int,
    count: Int,
) {
    val shape = WhiteNoiseListItemDefaults.segmentedShapes(index, count).shape
    val border = amoledOutlineBorder()
    val iconTint =
        when (row.tone) {
            TrustSignalTone.POSITIVE -> MaterialTheme.colorScheme.onSurface
            TrustSignalTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
            TrustSignalTone.CAUTION -> MaterialTheme.colorScheme.error
        }
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(bottom = if (index == count - 1) 0.dp else WhiteNoiseListItemDefaults.segmentedGap)
                .then(
                    if (shape is ConnectedRowShape && border != null) {
                        Modifier.connectedRowBorder(
                            shape = shape,
                            color = Color.White,
                            suppressChrome = { false },
                            suppressSeam = { false },
                        )
                    } else {
                        Modifier
                    },
                ).semantics(mergeDescendants = true) {},
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (shape is ConnectedRowShape) null else border,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                        vertical = WhiteNoiseSpacing.ConversationCluster,
                    ),
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.ConversationCluster),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(row.icon), contentDescription = null, Modifier.size(SignalIconSize), tint = iconTint)
            Text(row.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable
private fun InviteContextPrivacyDisclosure() {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.Related)
                .testTag(INVITE_CONTEXT_PRIVACY_TAG)
                .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_visibility_off),
            contentDescription = null,
            modifier = Modifier.size(PrivacyIconSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.invite_context_privacy_disclosure),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
