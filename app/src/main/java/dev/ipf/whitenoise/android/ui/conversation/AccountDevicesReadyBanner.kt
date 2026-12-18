@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.LinkedDeviceNotices
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountDevicesRevision
import dev.ipf.whitenoise.android.state.enableAccountDevices
import dev.ipf.whitenoise.android.state.isRetired
import dev.ipf.whitenoise.android.state.ownsAccountDevicesRead
import dev.ipf.whitenoise.android.state.readAccountDevicesActivation
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkNoticeBanner
import dev.ipf.whitenoise.android.ui.group.GroupAccountDevicesConfirmDialog
import dev.ipf.whitenoise.android.ui.group.isCurrentGroupMutationOwner
import dev.ipf.whitenoise.android.ui.group.rememberAccountDevicesRead

internal const val ACCOUNT_DEVICES_READY_TAG = "conversation.account_devices_ready"
internal const val ACCOUNT_DEVICES_READY_TURN_ON_TAG = "conversation.account_devices_ready.turn_on"
internal const val ACCOUNT_DEVICES_READY_DISMISS_TAG = "conversation.account_devices_ready.dismiss"

/**
 * Whether a chat shows its admin the "Ready for linked devices" banner: MDK says the chat is [eligible], the user is
 * still an active member with no invite waiting, the chat is not ending or beyond repair, no search or recovery card
 * holds the top of the chat, and the admin has not put the banner away within its cooldown.
 */
internal fun showsAccountDevicesReady(
    eligible: Boolean,
    activeMember: Boolean,
    invitePending: Boolean,
    ending: Boolean,
    searchOpen: Boolean,
    recoveryShown: Boolean,
    coolingDown: Boolean,
): Boolean = eligible && activeMember && !invitePending && !ending && !searchOpen && !recoveryShown && !coolingDown

/**
 * Tells a chat's admin, at the top of the chat, that every member's app now supports linked devices, with Turn on
 * behind the same confirmation as Chat details, which keeps the action after Dismiss hides the banner for a while.
 */
@Composable
internal fun AccountDevicesReadyNotice(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    searchOpen: Boolean,
    syncNoticeShown: Boolean = false,
) {
    val account = controller.conversationAccountRef ?: return
    val groupId = controller.group.groupIdHex
    val canRead =
        linkedDevicesAvailable() &&
            controller.isSelfMember &&
            controller.isSelfAdmin &&
            controller.ownsAccountDevicesRead()
    val activation =
        rememberAccountDevicesRead(
            owner = controller,
            enabled = canRead,
            revision = controller.accountDevicesRevision(),
            read = controller::readAccountDevicesActivation,
        )
    val store = remember { LinkedDeviceNotices.shared(appState.appContext) }
    val reviewedRuntime = remember(controller) { appState.runtimeGeneration }
    val group = controller.group
    val shows =
        showsAccountDevicesReady(
            eligible = activation == AccountDevicesActivationFfi.ELIGIBLE,
            activeMember = controller.isSelfMember,
            invitePending = controller.inviteBlocksHistory,
            ending = group.disbanding || group.isRetired || group.unrecoverable,
            searchOpen = searchOpen,
            recoveryShown = syncNoticeShown || controller.conversationGroupRecoveryRowVisible(),
            coolingDown = store.readyBannerCoolingDown(account, groupId),
        )
    var confirmOpen by rememberSaveable(account, groupId) { mutableStateOf(false) }
    // A confirmation left open when the banner stopped applying never reopens by itself.
    LaunchedEffect(shows) { if (!shows) confirmOpen = false }
    if (!shows) return
    AccountDevicesReadyBanner(
        direct = controller.isDm,
        busy = controller.mutationInFlight,
        onTurnOn = { confirmOpen = true },
        onDismiss = { store.dismissReadyBanner(account, groupId) },
    )
    if (confirmOpen) {
        GroupAccountDevicesConfirmDialog(
            enabled = !controller.mutationInFlight,
            onConfirm = {
                confirmOpen = false
                // Starting the change hides the banner, so it runs on the app's scope, as in Chat details.
                if (!controller.mutationInFlight && controller.isCurrentGroupMutationOwner(appState, reviewedRuntime)) {
                    appState.launchMutation { controller.enableAccountDevices() }
                }
            },
            onDismiss = { confirmOpen = false },
        )
    }
}

/** The banner: what changed, worded for a [direct] chat or a group, above Dismiss and Turn on, held while [busy]. */
@Composable
internal fun AccountDevicesReadyBanner(
    direct: Boolean,
    busy: Boolean,
    onTurnOn: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DeviceLinkNoticeBanner(
        text = stringResource(R.string.account_devices_ready_title),
        detail =
            stringResource(
                if (direct) R.string.account_devices_ready_direct else R.string.account_devices_ready_group,
            ),
        modifier = modifier.testTag(ACCOUNT_DEVICES_READY_TAG),
    ) {
        TextButton(
            onClick = onDismiss,
            enabled = !busy,
            modifier = Modifier.testTag(ACCOUNT_DEVICES_READY_DISMISS_TAG),
        ) { Text(stringResource(R.string.dismiss)) }
        TextButton(
            onClick = onTurnOn,
            enabled = !busy,
            modifier = Modifier.testTag(ACCOUNT_DEVICES_READY_TURN_ON_TAG),
        ) { Text(stringResource(R.string.account_devices_ready_turn_on)) }
    }
}
