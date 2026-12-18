package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.LookalikeMatchRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.dismissLookalikeWarning
import dev.ipf.whitenoise.android.state.signedInSigningAccountIds
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.LookalikeWarningBanner
import dev.ipf.whitenoise.android.ui.common.OfficialAccountTrustStatus
import dev.ipf.whitenoise.android.ui.common.OfficialVerifiedBadge
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.isKnownAgentAccount
import dev.ipf.whitenoise.android.ui.common.isOfficialOrBrandImpersonator
import dev.ipf.whitenoise.android.ui.common.rememberLookalikeMatch
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Empty-history invitation placeholder naming the inviter with verified and AI agent badges when applicable. */
@Composable
internal fun InvitePreviewPlaceholder(
    inviterName: String?,
    inviterAccountId: String? = null,
    trustContext: InviteTrustContext? = null,
    onOpenInviterProfile: (() -> Unit)? = null,
) {
    if (trustContext != null) {
        InviteContextCard(
            context = trustContext,
            onOpenInviterProfile = onOpenInviterProfile,
            modifier = Modifier.fillMaxSize(),
        )
        return
    }
    val inviterIsAgent = isKnownAgentAccount(inviterAccountId)
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                painterResource(R.drawable.ic_group),
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            EmojiLabel(
                text =
                    inviterName
                        ?.takeIf { it.isNotBlank() }
                        ?.let { stringResource(R.string.invite_preview_with_inviter, it) }
                        ?: stringResource(R.string.invited_to_this_group),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            if (OfficialAccounts.isOfficialAccount(inviterAccountId)) {
                OfficialVerifiedBadge()
            }
            if (inviterIsAgent) {
                AgentAccountBadge()
            }
        }
    }
}

/** Presentation for the account bound to the invitation. */
internal data class InviteReceivingAccount(
    val accountIdHex: String,
    val name: String,
    val pictureUrl: String?,
)

/** The conversation binding remains authoritative during notification-routed account switches. */
internal fun inviteReceivingAccount(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): InviteReceivingAccount? {
    val boundId = controller.boundAccountIdHex
    val signedInIds = appState.accounts.signedInSigningAccountIds()
    if (boundId == null || signedInIds.size < 2 || boundId !in signedInIds) return null
    return InviteReceivingAccount(boundId, appState.accountDisplayNameCached(boundId), appState.avatarUrl(boundId))
}

/** Connects the live invitation consent gate with the inviter's verified/impersonation trust status. */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationInviteActions(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    onAccept: () -> Unit,
    onBack: () -> Unit,
) {
    val inviterAccount = controller.inviteAccount
    val inviterName = inviterAccount?.let(appState::chatMemberTitle)
    val inviterProfile = inviterAccount?.let(appState::userProfileCached)
    val inviterPublishedName =
        inviterProfile?.displayName?.takeIf { it.isNotBlank() }
            ?: inviterProfile?.name?.takeIf { it.isNotBlank() }
    val inviterNip05 = inviterProfile?.nip05
    val accountRef = controller.boundAccountRef ?: appState.activeAccountRef
    val brandTrustHandled =
        isOfficialOrBrandImpersonator(inviterAccount, inviterPublishedName ?: inviterName, inviterNip05)
    val lookalikeMatch =
        if (brandTrustHandled) {
            null
        } else {
            rememberLookalikeMatch(
                LookalikeMatchRequest(
                    appState = appState,
                    accountRef = accountRef,
                    candidateHex = inviterAccount,
                    candidateLabels = listOfNotNull(inviterPublishedName, inviterName),
                    candidateNip05 = inviterNip05,
                ),
            )
        }
    InviteDeclineGate(appState, controller, onDeclined = onBack) { onDecline ->
        InvitationActions(
            inviterName = inviterName,
            receivingAccount = inviteReceivingAccount(appState, controller),
            mutationInFlight = controller.mutationInFlight,
            keyCheck = rememberInviteKeyCheck(appState, controller),
            retryKeys = appState.peerKeyChanges::invalidate,
            inviterAccountId = inviterAccount,
            inviterPublishedName = inviterPublishedName,
            inviterNip05 = inviterNip05,
            warningBanner =
                lookalikeMatch?.let { match ->
                    {
                        LookalikeWarningBanner(
                            match = match,
                            onDismiss = {
                                appState.dismissLookalikeWarning(accountRef, inviterAccount, match.matchedAccountIdHex)
                            },
                        )
                    }
                },
            onAccept = onAccept,
            onDecline = onDecline,
        )
    }
}

/** Shows the inviter, trust status, receiving account when needed, and the consent actions. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun InvitationActions(
    inviterName: String?,
    mutationInFlight: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    receivingAccount: InviteReceivingAccount? = null,
    inviterAccountId: String? = null,
    inviterPublishedName: String? = null,
    inviterNip05: String? = null,
    warningBanner: (@Composable () -> Unit)? = null,
    keyCheck: InviteKeyCheck = InviteKeyCheck.CLEAR,
    retryKeys: () -> Unit = {},
) {
    Surface(modifier = modifier, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(WhiteNoiseSpacing.CompactScreenMargin),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().widthIn(max = InvitationActionsMaximumWidth),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                InvitationInviterHeader(
                    inviterName = inviterName,
                    inviterAccountId = inviterAccountId,
                    inviterPublishedName = inviterPublishedName,
                    inviterNip05 = inviterNip05,
                )
                warningBanner?.invoke()
                if (receivingAccount != null) {
                    InvitationReceivingAccountRow(receivingAccount)
                }
                InviteKeyExplanation(keyCheck, retryKeys)
                InvitationActionButtons(
                    canAccept = keyCheck == InviteKeyCheck.CLEAR,
                    mutationInFlight = mutationInFlight,
                    onAccept = onAccept,
                    onDecline = onDecline,
                )
            }
        }
    }
}

/** Decline and Accept consent buttons for pending conversation invitations. */
@Suppress("FunctionNaming")
@Composable
private fun InvitationActionButtons(
    canAccept: Boolean,
    mutationInFlight: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val acceptLabel = stringResource(R.string.accept)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        WhiteNoiseOutlinedButton(
            onClick = onDecline,
            modifier = Modifier.weight(1f),
            enabled = !mutationInFlight,
        ) {
            Text(stringResource(R.string.decline), color = MaterialTheme.colorScheme.error)
        }
        WhiteNoiseButton(
            onClick = onAccept,
            enabled = canAccept,
            modifier = Modifier.weight(1f).performanceTestTag(PerformanceTestTags.JOIN_INVITE),
            loading = mutationInFlight,
            loadingLabel = acceptLabel,
        ) {
            Text(acceptLabel)
        }
    }
}

/** Shows the inviter heading, official/impersonation trust status, and AI agent badge when applicable. */
@Suppress("FunctionNaming")
@Composable
private fun InvitationInviterHeader(
    inviterName: String?,
    inviterAccountId: String?,
    inviterPublishedName: String?,
    inviterNip05: String?,
) {
    Text(
        stringResource(
            R.string.invited_to_chat_by,
            inviterName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.someone),
        ),
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
    )
    OfficialAccountTrustStatus(
        accountIdHexOrNpub = inviterAccountId,
        displayName = inviterPublishedName ?: inviterName,
        nip05 = inviterNip05,
    )
    if (isKnownAgentAccount(inviterAccountId)) {
        AgentAccountBadge()
    }
}

/** The label and decorative avatar read as one row in accessibility navigation. */
@Suppress("FunctionNaming")
@Composable
private fun InvitationReceivingAccountRow(account: InviteReceivingAccount) {
    Row(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.clearAndSetSemantics {}) {
            Avatar(
                title = account.name,
                seed = account.accountIdHex,
                size = 24.dp,
                pictureUrl = account.pictureUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
            )
        }
        Text(
            stringResource(R.string.invited_as_account, account.name),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val InvitationActionsMaximumWidth = 520.dp

/**
 * Asks an admin invitee before declining: MDK lets an admin leave only after stepping down, which the group's
 * members see, so Decline steps down first only when the user agrees here. While another conversation change is
 * [busy] the confirm action waits, visibly disabled, instead of dropping the answer.
 */
@Suppress("FunctionNaming")
@Composable
internal fun InviteDeclineStepDownDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("invite.decline.stepDown.dialog"),
        title = { Text(stringResource(R.string.invite_decline_step_down_title)) },
        text = { Text(stringResource(R.string.invite_decline_step_down_message)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !busy,
                modifier = Modifier.testTag("invite.decline.stepDown.confirm"),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.invite_decline_step_down_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("invite.decline.stepDown.cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * Shows progress or the existing localized roster retry when a stale Join was
 * refused and only authoritative membership can choose member vs terminal UI.
 */
@Composable
@Suppress("FunctionNaming")
internal fun InviteAcceptanceResolutionStatus(
    state: GroupRosterLoadState,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val checking = state == GroupRosterLoadState.LOADING
            val label = if (checking) R.string.checking_invitation else R.string.couldnt_check_invitation
            if (checking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
                    strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
                )
            }
            Text(
                stringResource(label),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state != GroupRosterLoadState.LOADING) {
                TextButton(
                    onClick = onRetry,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                ) { Text(stringResource(R.string.retry)) }
            }
        }
    }
}
