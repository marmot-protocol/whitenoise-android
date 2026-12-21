package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.state.ExternalTreeInviteAction
import dev.ipf.whitenoise.android.state.PendingExternalTreeInvites
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.externalTreeInviteHostLabel
import dev.ipf.whitenoise.android.state.externalTreeInviteOwners
import dev.ipf.whitenoise.android.state.externalTreeInviteRuntimeSignal
import dev.ipf.whitenoise.android.state.isPendingExternalTreeInvitesChange
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.requireExternalTreeInviteOwner
import dev.ipf.whitenoise.android.ui.devices.followEventsWhileStarted
import kotlinx.coroutines.delay

private const val EXTERNAL_TREE_INVITE_TRANSITION_MS = 500L
private const val EXTERNAL_TREE_INVITE_SUBSCRIPTION_RETRY_MS = 2_000L
internal const val EXTERNAL_TREE_INVITE_TAG = "chats.external_tree_invite"
internal const val EXTERNAL_TREE_INVITE_DECLINE_TAG = "chats.external_tree_invite.decline"
internal const val EXTERNAL_TREE_INVITE_LOAD_TAG = "chats.external_tree_invite.load"

/**
 * Binds the active account's invites that wait for consent to contact an outside host: read on entry, re-read on
 * each change event, released on account or runtime change.
 */
@Composable
internal fun rememberPendingExternalTreeInvites(appState: WhiteNoiseAppState): PendingExternalTreeInvites? {
    val accountRef = appState.activeAccountRef
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val runtimeGeneration = appState.runtimeGeneration
    val runtimeSignal by appState.externalTreeInviteRuntimeSignal()
    val runtime = appState.marmotOrNull()
    val invites =
        remember(appState, accountRef, runtimeGeneration, runtime, runtimeSignal) {
            if (runtime == null) return@remember null
            accountRef?.let { account ->
                val ownsAccount = {
                    appState.activeAccountRef == account &&
                        appState.runtimeGeneration == runtimeGeneration &&
                        appState.marmotOrNull() === runtime
                }
                appState.externalTreeInviteOwners().get(account, runtimeGeneration, runtime) {
                    PendingExternalTreeInvites(
                        accountRef = account,
                        readInvites = { ref ->
                            appState.externalTreeInviteCall(runtime, ownsAccount) { pendingExternalTreeInvites(ref) }
                        },
                        acceptInvite = { ref, id ->
                            appState.externalTreeInviteCall(runtime, ownsAccount) { acceptExternalTreeInvite(ref, id) }
                        },
                        declineInvite = { ref, id ->
                            appState.externalTreeInviteCall(runtime, ownsAccount) { declineExternalTreeInvite(ref, id) }
                        },
                        accountSelection = appState.accountSwitchHandoff::capture,
                        ownsAccount = ownsAccount,
                        reportFailure = { action, failure ->
                            if (ownsAccount()) {
                                val (title, code) =
                                    when (action) {
                                        ExternalTreeInviteAction.LOAD ->
                                            R.string.toast_couldnt_accept_invite to "EXTERNAL_TREE_INVITE_LOAD"
                                        ExternalTreeInviteAction.DECLINE ->
                                            R.string.toast_couldnt_decline_invite to "EXTERNAL_TREE_INVITE_DECLINE"
                                    }
                                appState.presentFailure(title, code, failure)
                            }
                        },
                    )
                }
            }
        }
    LaunchedEffect(invites, lifecycle) {
        val owner = invites ?: return@LaunchedEffect
        appState.followEventsWhileStarted(
            lifecycle,
            retryMs = EXTERNAL_TREE_INVITE_SUBSCRIPTION_RETRY_MS,
            matches = { event -> isPendingExternalTreeInvitesChange(event, accountRef) },
        ) { nextEvent ->
            if (nextEvent == null) owner.refresh() else owner.observe(nextEvent)
        }
    }
    return invites
}

/** Rechecks ownership after dispatch so queued work never uses a replacement runtime or account. */
private suspend fun <T> WhiteNoiseAppState.externalTreeInviteCall(
    runtime: MarmotInterface,
    ownsAccount: () -> Boolean,
    call: suspend MarmotInterface.() -> T,
): T {
    val selection = accountSwitchHandoff.capture()
    return marmotIo {
        requireExternalTreeInviteOwner(this === runtime && ownsAccount() && accountSwitchHandoff.isCurrent(selection))
        call()
    }
}

/** A reminder card for the oldest pending invite; answering it brings up the next. */
@Composable
@Suppress("FunctionNaming")
internal fun ExternalTreeInviteNotices(
    appState: WhiteNoiseAppState,
    owner: PendingExternalTreeInvites,
) {
    val invite = owner.oldestInvite ?: return
    val accountRef = appState.activeAccountRef
    ExternalTreeInviteCard(
        invite = invite,
        senderName = invite.transportSenderHex?.let { appState.displayNameForAccount(accountRef, it) },
        enabled = owner.busyDeliveryId == null,
        onDecline = { appState.launchMutation { owner.decline(invite.deliveryIdHex) } },
        onLoad = { appState.launchMutation { owner.load(invite.deliveryIdHex) } },
    )
}

/**
 * Names the unverified group, its sender when known, and every outside host before the user agrees to contact it.
 * The group name cannot be checked until the group data is fetched, which the body says. A blank sender omits the
 * sender line, and a host list with no printable name falls back to a generic server sentence. A replacement
 * card keeps both actions disabled for [EXTERNAL_TREE_INVITE_TRANSITION_MS], measured from the latest change, so
 * a quick return to an earlier invite cannot skip the cooldown.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ExternalTreeInviteCard(
    invite: PendingExternalTreeInviteFfi,
    senderName: String?,
    enabled: Boolean,
    onDecline: () -> Unit,
    onLoad: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var readyDeliveryId by remember { mutableStateOf<String?>(invite.deliveryIdHex) }
    LaunchedEffect(invite.deliveryIdHex) {
        if (readyDeliveryId != invite.deliveryIdHex) {
            readyDeliveryId = null
            delay(EXTERNAL_TREE_INVITE_TRANSITION_MS)
            readyDeliveryId = invite.deliveryIdHex
        }
    }
    val title =
        ProfileSanitizer.displayName(invite.unverifiedGroupName)
            ?: stringResource(R.string.notification_group_invite)
    val from = ProfileSanitizer.displayName(senderName)?.let { stringResource(R.string.invited_to_chat_by, it) }
    val hosts = externalTreeInviteHostLabel(invite.externalHosts)
    val note =
        if (hosts.isEmpty()) {
            stringResource(R.string.external_tree_invite_body_unknown_host)
        } else {
            stringResource(R.string.external_tree_invite_body, hosts)
        }
    key(invite.deliveryIdHex) {
        ChatListReminderCard(
            title = title,
            body = listOfNotNull(from, note).joinToString("\n"),
            dismissLabel = stringResource(R.string.decline),
            actionLabel = stringResource(R.string.external_tree_invite_load),
            onDismiss = onDecline,
            onAction = onLoad,
            tag = EXTERNAL_TREE_INVITE_TAG,
            dismissTag = EXTERNAL_TREE_INVITE_DECLINE_TAG,
            actionTag = EXTERNAL_TREE_INVITE_LOAD_TAG,
            modifier = modifier,
            enabled = enabled && readyDeliveryId == invite.deliveryIdHex,
        )
    }
}
