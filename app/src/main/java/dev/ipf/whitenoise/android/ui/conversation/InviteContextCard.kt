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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardTargetMembersRevision
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.npub
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.state.userProfile
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.OfficialVerifiedBadge
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.profile.personSharedGroupsForProfile
import dev.ipf.whitenoise.android.ui.theme.ConnectedRowShape
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.connectedRowBorder
import java.util.Locale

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
                { appState.presentProfile(appState.npub(hex), origin = null) }
            },
    )
}

/** Derives [InviteTrustContext] from already-held state; never triggers remote fetches for unfollowed inviters. */
@Composable
internal fun rememberInviteTrustContext(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): InviteTrustContext {
    val followedPeople = LocalFollowedPeople.current
    val boundAccountRef = controller.boundAccountRef
    val sameAccount = boundAccountRef == null || boundAccountRef == appState.activeAccountRef
    val selfHex = controller.boundAccountIdHex ?: appState.activeAccount?.accountIdHex
    val inviterHex = controller.inviteAccount
    val inviterName = inviterHex?.let { appState.chatMemberTitle(it) }
    val cleanNip05 = sanitizedInviteNip05(inviterHex?.let { appState.userProfile(it) }?.nip05)
    val isInviterFollowed =
        sameAccount && inviterHex != null && followedPeople.contains(inviterHex.lowercase(Locale.ROOT))
    val resolvedNip05Hex = rememberInviteNip05ResolvedHex(cleanNip05, isInviterFollowed)
    val shortNpub =
        inviterHex?.let { hex ->
            appState.profileAccountRevisionForCompose(hex)
            appState.profiles.npubs
                .get(hex)
                ?.takeIf(String::isNotBlank)
                ?.let { IdentityFormatter.short(it, prefix = SHORT_NPUB_PREFIX, suffix = SHORT_NPUB_SUFFIX) }
        }
    appState.forwardTargetMembersRevision
    val activeChats = if (sameAccount) appState.forwardTargets() else emptyList()
    val sharedGroupCount =
        if (sameAccount && inviterHex != null) appState.personSharedGroupsForProfile(inviterHex).groups.size else 0
    return buildInviteTrustContext(
        InviteTrustInputs(
            inviterAccountIdHex = inviterHex,
            inviterName = inviterName,
            inviterShortNpub = shortNpub,
            inviterNip05 = cleanNip05,
            inviterNip05ResolvedHex = resolvedNip05Hex,
            isInviterFollowed = isInviterFollowed,
            sharedGroupCount = sharedGroupCount,
            isGroupInvite = !controller.isDm,
            selfAccountIdHex = selfHex,
            currentGroupIdHex = controller.group.groupIdHex,
            memberAccountIdsHex = controller.members.map { it.memberIdHex },
            totalMemberCount = controller.memberCount,
            activeChats = activeChats,
            isAccountFollowed = { hex -> sameAccount && followedPeople.contains(hex) },
            inviterAvatarSource = inviterHex?.let { appState.privateContactAvatarSource(it, boundAccountRef) },
        ),
    )
}

/** Uses only cached NIP-05 verification for strangers; followed inviters may resolve over HTTPS if uncached. */
@Composable
private fun rememberInviteNip05ResolvedHex(
    cleanNip05: String?,
    isInviterFollowed: Boolean,
): String? {
    val cached = cleanNip05?.let(Nip05Resolver::peekCached)
    var resolved by remember(cleanNip05, isInviterFollowed) { mutableStateOf(cached) }
    LaunchedEffect(cleanNip05, isInviterFollowed) {
        resolved =
            when {
                cleanNip05 == null -> null
                cached != null -> cached
                isInviterFollowed -> Nip05Resolver.resolve(cleanNip05)
                else -> null
            }
    }
    return cached ?: resolved
}

/** Material 3 Expressive welcome request context card shown above the Accept/Decline bar. */
@Composable
internal fun InviteContextCard(
    context: InviteTrustContext,
    onOpenInviterProfile: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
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
            InviteContextTrustSignals(context = context)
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
                if (OfficialAccounts.isOfficialAccount(context.inviterAccountIdHex)) OfficialVerifiedBadge()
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
            Text(formatted, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    } else {
        Text(
            text = stringResource(R.string.invite_context_no_verified_identifier),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private data class TrustSignalRowModel(
    @DrawableRes val icon: Int,
    val label: String,
    val caution: Boolean,
)

@Composable
private fun InviteContextTrustSignals(context: InviteTrustContext) {
    val rows = buildTrustSignalRows(context)
    Column(modifier = Modifier.fillMaxWidth()) {
        rows.forEachIndexed { index, row ->
            InviteContextTrustSignalRow(row = row, index = index, count = rows.size)
        }
    }
}

@Composable
private fun buildTrustSignalRows(context: InviteTrustContext): List<TrustSignalRowModel> {
    val followRow =
        if (context.isInviterFollowed) {
            val label =
                context.inviterName
                    ?.takeIf(String::isNotBlank)
                    ?.let { stringResource(R.string.invite_context_following_inviter, it) }
                    ?: stringResource(R.string.invite_context_following_person)
            TrustSignalRowModel(R.drawable.ic_how_to_reg, label, caution = false)
        } else {
            TrustSignalRowModel(
                R.drawable.ic_gpp_maybe,
                stringResource(R.string.invite_context_not_in_follows),
                caution = true,
            )
        }
    val sharedGroupsRow =
        if (context.sharedGroupCount > 0) {
            val count = context.sharedGroupCount
            TrustSignalRowModel(
                R.drawable.ic_group,
                pluralStringResource(R.plurals.invite_context_shared_groups, count, count),
                caution = false,
            )
        } else {
            TrustSignalRowModel(
                R.drawable.ic_gpp_maybe,
                stringResource(R.string.invite_context_no_shared_groups),
                caution = true,
            )
        }
    val rosterRow =
        if (!context.showsGroupRosterSignal) {
            null
        } else if (context.knownMemberCount > 0) {
            TrustSignalRowModel(
                R.drawable.ic_supervisor_account,
                pluralStringResource(
                    R.plurals.invite_context_known_members,
                    context.knownMemberCount,
                    context.knownMemberCount,
                    context.otherMemberCount,
                ),
                caution = false,
            )
        } else {
            TrustSignalRowModel(
                R.drawable.ic_gpp_maybe,
                stringResource(R.string.invite_context_no_known_members),
                caution = true,
            )
        }
    return listOfNotNull(followRow, sharedGroupsRow, rosterRow)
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
    val iconTint = if (row.caution) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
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
