package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ExpiredInviteDismissal
import dev.ipf.whitenoise.android.state.ExpiredInvitePlacement
import dev.ipf.whitenoise.android.state.ExpiredInviteRow
import dev.ipf.whitenoise.android.state.ExpiredInviteRowKind
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.GroupInviteNotice
import dev.ipf.whitenoise.android.state.GroupInviteNotices
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.allowExpiredInviteAvatarFetch
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.changesPendingWelcomes
import dev.ipf.whitenoise.android.state.expiredInvitePlacement
import dev.ipf.whitenoise.android.state.openRuntimeEventStream
import dev.ipf.whitenoise.android.state.recipientKey
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.toRecord
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.rememberTransientNoticeOf
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val INVITE_NOTICE_SUBSCRIPTION_RETRY_MS = 2_000L
private const val INVITE_NOTICE_RECONCILE_MS = 30_000L
private const val DISABLED_DISMISS_ALPHA = 0.38f

/** The roster a notice holder last read beside, so entering the screen does not read twice. */
private class LastRoster {
    var ids: Set<String>? = null
}

/**
 * Binds this account's pending Welcomes and expired invitations for the open group: read on each start and every
 * 30 seconds while started, pending Welcomes again on this group's Welcome and delivery events, and both again when
 * the roster changes. A new holder replaces it on account, group or runtime change. Direct messages never call it.
 */
@Composable
internal fun rememberGroupInviteNotices(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): GroupInviteNotices? {
    val accountRef = controller.conversationAccountRef
    val groupIdHex = controller.group.groupIdHex
    val runtimeGeneration = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val holder =
        remember(appState, controller, accountRef, groupIdHex, runtimeGeneration) {
            accountRef?.let { account ->
                GroupInviteNotices(
                    accountRef = account,
                    groupIdHex = groupIdHex,
                    readPending = { appState.marmotIo { pendingWelcomeDeliveries(account) }.map { it.toRecord() } },
                    // Group-scoped, so MDK answers it without waiting on the account's sign-in check.
                    readExpired = {
                        appState.marmotIo { expiredInvitations(account, groupIdHex) }.map { it.toRecord() }
                    },
                    dismissCustody = { id -> appState.marmotIo { dismissExpiredInvitation(account, id) } },
                    rosterIds = { controller.members.map { it.memberIdHex } },
                    owns = {
                        appState.activeAccountRef == account &&
                            controller.groupRecovery.ownsGroupRecoveryRead(account, groupIdHex, runtimeGeneration)
                    },
                )
            }
        }
    val owned = holder?.takeIf { it.owns() }
    LaunchedEffect(owned, lifecycle) {
        val owner = owned ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { owner.reconcile(INVITE_NOTICE_RECONCILE_MS) }
            observeInviteNoticeEvents(appState, owner)
        }
    }
    val rosterIds =
        remember(controller.members) { controller.members.mapTo(HashSet()) { recipientKey(it.memberIdHex) } }
    val lastRoster = remember(owned) { LastRoster() }
    LaunchedEffect(owned, lifecycle, rosterIds) {
        val owner = owned ?: return@LaunchedEffect
        val previous = lastRoster.ids
        lastRoster.ids = rosterIds
        // The started reconcile already reads on entry and resume; only a live roster change while started re-reads.
        if (previous != null && previous != rosterIds && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            var refreshed = false
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (!refreshed) {
                    refreshed = true
                    owner.requestAll()
                }
            }
        }
    }
    return owned
}

/** Holds one event subscription at a time while [owner] owns the screen, reopening it after a short pause. */
private suspend fun observeInviteNoticeEvents(
    appState: WhiteNoiseAppState,
    owner: GroupInviteNotices,
) = coroutineScope {
    val pendingTriggers = Channel<Unit>(Channel.CONFLATED)
    launch {
        for (signal in pendingTriggers) {
            if (owner.owns()) owner.requestPending()
        }
    }
    while (owner.owns()) {
        val stream = runCatchingCancellable { appState.openRuntimeEventStream() }.getOrNull()
        if (stream != null) {
            withContext(Dispatchers.IO) {
                try {
                    owner.observe(
                        nextEvent = { stream.next() },
                        isChange = { event -> event.changesPendingWelcomes(owner.accountRef, owner.groupIdHex) },
                        onPendingChange = { pendingTriggers.trySend(Unit) },
                    )
                } finally {
                    withContext(NonCancellable) { runCatching { stream.destroy() } }
                }
            }
        }
        if (owner.owns()) delay(INVITE_NOTICE_SUBSCRIPTION_RETRY_MS)
    }
    pendingTriggers.close()
}

/**
 * Starts a dismissal in the scope of the composition that calls this, which sits above the Members list so scrolling
 * a row away never cancels it. A dismissal MDK did not confirm shows a short notice while the holder still owns.
 */
@Composable
internal fun rememberExpiredInviteDismisser(notices: GroupInviteNotices?): (String) -> Unit {
    val scope = rememberCoroutineScope()
    val reportFailed = rememberTransientNoticeOf(R.string.group_invite_dismiss_failed, TransientNoticeKind.Information)
    return remember(notices, scope, reportFailed) {
        { inviteeKey ->
            notices?.let { owner ->
                scope.launch {
                    if (owner.dismiss(inviteeKey) == ExpiredInviteDismissal.FAILED && owner.owns()) reportFailed()
                }
            }
        }
    }
}

/**
 * Where each expired invitation's Dismiss shows, gated on [rosterReady] and [ConversationController.presentedMembers]
 * so Overview never advertises Dismiss actions that Members hides while the roster is loading or failed.
 */
@Composable
internal fun rememberExpiredInvitePlacement(
    rosterReady: Boolean,
    controller: ConversationController,
    deliveries: GroupInviteDeliveries?,
    notices: GroupInviteNotices?,
    selfIdHex: String?,
): ExpiredInvitePlacement =
    remember(
        rosterReady,
        controller.presentedMembers,
        controller.pendingInviteMemberRefs,
        deliveries?.deliveries,
        notices,
        notices?.expired,
        notices?.rosterAtExpiredRead,
        selfIdHex,
    ) {
        expiredInvitePlacement(
            notices = notices,
            deliveries = deliveries?.deliveries.orEmpty(),
            rosterIds = if (rosterReady) controller.presentedMembers.map { it.memberIdHex } else null,
            selfIdHex = selfIdHex,
            queuedInviteRefs = controller.pendingInviteMemberRefs,
        )
    }

/**
 * The member row's wrapping status line for [notice], tagged by the member's [memberIdHex]. Reserves the
 * remove-and-reinvite prompt for viewers who can remove the member; others see the neutral expired label.
 */
internal fun inviteNoticeStatusLine(
    notice: GroupInviteNotice,
    memberIdHex: String,
    canRemoveMember: Boolean = true,
): @Composable () -> Unit =
    {
        val label =
            when (notice) {
                is GroupInviteNotice.WelcomePending ->
                    if (notice.sizeRefused) {
                        R.string.group_member_invitation_delayed_too_large
                    } else {
                        R.string.group_member_invitation_delayed
                    }
                is GroupInviteNotice.Expired ->
                    if (canRemoveMember) {
                        R.string.group_member_invitation_expired
                    } else {
                        R.string.group_member_invitation_expired_off_roster
                    }
            }
        InviteNoticeText(label, Modifier.testTag("group-member-invite-notice.$memberIdHex"))
    }

/** Secondary text in the style of the delivery status line, wrapping at large font sizes. */
@Suppress("FunctionNaming")
@Composable
private fun InviteNoticeText(
    @StringRes label: Int,
    modifier: Modifier = Modifier,
) {
    Text(
        stringResource(label),
        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * Compact trailing Dismiss control placed beside an expired-invitation row, outside the row's own tap target.
 * It names whose invitation it dismisses through [description] and stays visible but disabled while [dismissing].
 */
@Suppress("FunctionNaming")
@Composable
internal fun ExpiredInviteDismissAction(
    description: String,
    dismissing: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onDismiss,
        enabled = !dismissing,
        modifier =
            modifier
                .size(48.dp)
                .semantics { contentDescription = description },
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_close),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint =
                MaterialTheme.colorScheme.onSurfaceVariant.copy(
                    alpha = if (dismissing) DISABLED_DISMISS_ALPHA else 1f,
                ),
        )
    }
}

/** Trailing Dismiss for an expired invitation on a member row, keyed by [memberIdHex] and [memberTitle]. */
@Suppress("FunctionNaming")
@Composable
internal fun MemberExpiredInviteDismissAction(
    memberIdHex: String,
    memberTitle: String,
    notices: GroupInviteNotices?,
    onDismissExpired: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    ExpiredInviteDismissAction(
        description = stringResource(R.string.group_invite_dismiss_expired_description, memberTitle),
        dismissing = notices?.dismissing.orEmpty().contains(recipientKey(memberIdHex)),
        onDismiss = { onDismissExpired(memberIdHex) },
        modifier = modifier.testTag("group-member-dismiss-expired.$memberIdHex"),
    )
}

/** One expired invitation below the roster, titled from [appState]'s profiles, or You for another own device. */
@Suppress("FunctionNaming")
@Composable
internal fun GroupExpiredInviteRow(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    row: ExpiredInviteRow,
    notices: GroupInviteNotices?,
    onDismissExpired: (String) -> Unit,
) {
    val ownDevice = row.kind == ExpiredInviteRowKind.OWN_DEVICE
    ExpiredInviteRowContent(
        row = row,
        title = if (ownDevice) stringResource(R.string.you) else appState.displayName(row.inviteeHex),
        avatarUrl = appState.contactAvatarSource(row.inviteeHex),
        dismissing = notices?.dismissing.orEmpty().contains(row.key),
        onDismiss = { onDismissExpired(row.key) },
        allowRemoteAvatarFetch =
            allowExpiredInviteAvatarFetch(ownDevice, controller.automaticMediaBlockedFor(row.inviteeHex)),
    )
}

/**
 * A passive person row naming why the invitation is listed here, with a compact trailing Dismiss control beside it.
 * Unlike a pending invite row it has no progress indicator: nothing is in flight.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun ExpiredInviteRowContent(
    row: ExpiredInviteRow,
    title: String,
    avatarUrl: String?,
    dismissing: Boolean,
    onDismiss: () -> Unit,
    allowRemoteAvatarFetch: Boolean = true,
) {
    val status =
        when (row.kind) {
            ExpiredInviteRowKind.OWN_DEVICE -> R.string.group_member_invitation_expired_own_device
            ExpiredInviteRowKind.OFF_ROSTER -> R.string.group_member_invitation_expired_off_roster
        }
    val description =
        if (row.kind == ExpiredInviteRowKind.OWN_DEVICE) {
            stringResource(R.string.group_invite_dismiss_expired_own_device_description)
        } else {
            stringResource(R.string.group_invite_dismiss_expired_description, title)
        }
    Row(
        modifier = Modifier.fillMaxWidth().testTag("chat_info.expired_invite.${row.key}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            PersonRow(
                segmented = false,
                title = title,
                subtitle = null,
                secondaryContent = { InviteNoticeText(status) },
                avatarSeed = row.inviteeHex,
                avatarUrl = avatarUrl,
                officialAccount = row.inviteeHex.takeIf { row.kind != ExpiredInviteRowKind.OWN_DEVICE },
                onClick = null,
                titleMaxLines = Int.MAX_VALUE,
                avatarDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteAvatarFetch = allowRemoteAvatarFetch,
            )
        }
        ExpiredInviteDismissAction(
            description = description,
            dismissing = dismissing,
            onDismiss = onDismiss,
            modifier = Modifier.padding(end = Dimens.spaceXs).testTag("chat_info.expired_invite.dismiss.${row.key}"),
        )
    }
}

/**
 * Group details notice counting the expired invitations Members lists with a Dismiss action. The whole callout opens
 * Members; it is absent when [count] is zero.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupExpiredInvitesNotice(
    count: Int,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (count <= 0) return
    WhiteNoiseCallout(
        modifier =
            modifier
                .padding(horizontal = Dimens.spaceLg)
                .padding(top = 8.dp)
                .clip(MaterialTheme.shapes.large)
                .clickable(role = Role.Button, onClick = onOpen)
                .testTag("chat_info.expired_invites_notice"),
        trailing = { Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null) },
    ) {
        Text(
            pluralStringResource(R.plurals.group_expired_invitations_notice, count, count),
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
        )
    }
}
