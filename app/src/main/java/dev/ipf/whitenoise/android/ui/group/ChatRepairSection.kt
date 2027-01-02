@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatRepairDecision
import dev.ipf.whitenoise.android.state.ChatRepairNotice
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isActive
import dev.ipf.whitenoise.android.state.linkedDeviceRoster
import dev.ipf.whitenoise.android.state.offersChatRepair
import dev.ipf.whitenoise.android.state.recheckChatRepair
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.conversation.GroupRejoinInvitations
import dev.ipf.whitenoise.android.ui.conversation.ownDeliveryAtRisk
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val CHAT_REPAIR_ACTION_TAG = "chat_info.repair"
internal const val CHAT_REPAIR_NOTICE_TAG = "chat_info.repair_notice"

/**
 * Offers to repair this chat from another linked device, for a chat the account is still in while it has one. A
 * copy MDK froze is offered it even when its member list cannot be read, since that copy needs the repair most. Device
 * groups need no check: MDK never lists them as chats and refuses to repair them.
 */
@Composable
internal fun ChatRepairSection(inputs: GroupDetailsOverviewInputs) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    if (!controller.offersChatRepair || !rememberHasOtherDevices(appState, controller)) return
    val recovery = controller.groupRecovery
    ChatRepairCard(
        notice = recovery.chatRepairNotice,
        status = controller.groupRecoveryStatus,
        busy = controller.groupRecoveryMutationInFlight,
        ownerKey = Triple(controller, controller.conversationAccountRef, appState.runtimeGeneration),
        onRepair = { appState.launchMutation { recovery.requestChatRepair { controller.offersChatRepair } } },
        onDecision = { decision ->
            appState.launchMutation { recovery.requestChatRepair(decision) { controller.offersChatRepair } }
        },
        onCheckAgain = { appState.launchMutation { recovery.recheckChatRepair() } },
        inviterName = appState::displayName,
        inviterIdentity = appState::npubForDisplay,
        onConfirmRejoin = { appState.launchMutation { controller.confirmGroupRejoin(it) } },
        onDeclineRejoin = { appState.launchMutation { controller.declineGroupRejoin(it) } },
    )
}

/**
 * Whether MDK lists another device for this chat's account, read each time the page starts. The repair status is
 * read again then too, since an event can be missed while the app is stopped. Until a read succeeds nothing is
 * offered, and a later failed read keeps the last answer, so it cannot hide a repair in progress.
 */
@Composable
private fun rememberHasOtherDevices(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): Boolean {
    val account = controller.conversationAccountRef
    val runtime = appState.runtimeGeneration
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var hasOtherDevices by remember(controller, account, runtime) { mutableStateOf(false) }
    LaunchedEffect(controller, account, runtime, lifecycle) {
        if (account == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runCatchingCancellable { appState.marmotIo { linkedDevices(account) } }
                .onSuccess { hasOtherDevices = linkedDeviceRoster(it).hasOtherDevices }
            if (hasOtherDevices) controller.groupRecovery.refreshGroupRecoveryStatus()
        }
    }
    return hasOtherDevices
}

/** The repair action, its confirmation, and beside it the progress or result of the latest attempt. */
@Composable
@Suppress("LongParameterList")
internal fun ChatRepairCard(
    notice: ChatRepairNotice?,
    status: GroupRecoveryStatusFfi?,
    busy: Boolean,
    ownerKey: Any,
    onRepair: () -> Unit,
    onDecision: (ChatRepairDecision) -> Unit,
    onCheckAgain: () -> Unit,
    inviterName: (String) -> String,
    inviterIdentity: (String) -> String,
    onConfirmRejoin: (GroupRejoinInvitationFfi) -> Unit,
    onDeclineRejoin: (GroupRejoinInvitationFfi) -> Unit,
) {
    var confirming by remember(ownerKey) { mutableStateOf(false) }
    val inProgress = notice?.inProgress == true
    val needsCheck = notice?.needsCheck == true
    val active = inProgress || needsCheck || status?.siblingRecovery?.isActive == true
    SettingsGroup(modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField)) {
        row("repair") { rowContext ->
            SettingsAction(
                context = rowContext,
                title = stringResource(R.string.chat_repair_action),
                onClick = { confirming = true },
                modifier = Modifier.testTag(CHAT_REPAIR_ACTION_TAG),
                enabled = !busy && !active,
                leading = { DangerLeading(R.drawable.ic_devices, inProgress = busy || (inProgress && !needsCheck)) },
            )
        }
    }
    if (notice != null) {
        ChatRepairResult(notice, ownDeliveryAtRisk = !needsCheck && status.ownDeliveryAtRisk) {
            if (needsCheck) ChatRepairCheckButton(checking = inProgress, busy, onCheckAgain)
            if (notice.needsGrant) RepairOfferActions(status, busy, onDecision)
            if (notice.needsConfirmation) {
                GroupRejoinInvitations(status, busy, inviterName, inviterIdentity, onConfirmRejoin, onDeclineRejoin)
            }
        }
    }
    if (confirming) {
        ConfirmDialog(
            ownerKey = ownerKey,
            title = stringResource(R.string.chat_repair_confirm_title),
            message = stringResource(R.string.chat_repair_confirm_message),
            confirmLabel = stringResource(R.string.chat_repair_confirm),
            onConfirm = {
                if (confirming) {
                    confirming = false
                    onRepair()
                }
            },
            onDismiss = { confirming = false },
            confirmEnabled = !busy && !active,
        )
    }
}

/** Reads the repair's status again. It shows progress and takes no second tap while it runs. */
@Composable
private fun ChatRepairCheckButton(
    checking: Boolean,
    busy: Boolean,
    onCheckAgain: () -> Unit,
) {
    WhiteNoiseButton(
        onClick = onCheckAgain,
        enabled = !busy,
        loading = checking,
        loadingLabel = stringResource(R.string.group_convergence_retrying),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.retry))
    }
}

/** Announces [notice] politely, since it changes while the user waits without moving focus. */
@Composable
private fun ChatRepairResult(
    notice: ChatRepairNotice,
    ownDeliveryAtRisk: Boolean,
    review: @Composable () -> Unit,
) {
    WhiteNoiseCallout(
        modifier =
            Modifier
                .padding(horizontal = Dimens.spaceLg)
                .padding(top = WhiteNoiseSpacing.Related)
                .testTag(CHAT_REPAIR_NOTICE_TAG),
        isError = notice.isError,
    ) {
        Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(stringResource(notice.message), style = MaterialTheme.typography.bodyMedium)
            if (ownDeliveryAtRisk) {
                Text(
                    stringResource(R.string.chat_repair_messages_missing),
                    modifier = Modifier.padding(top = WhiteNoiseSpacing.Related),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        review()
    }
}

/** Both choices act on the offer only. The restore invitation has its own review. */
@Composable
private fun RepairOfferActions(
    status: GroupRecoveryStatusFfi?,
    busy: Boolean,
    decide: (ChatRepairDecision) -> Unit,
) {
    val offer = status?.siblingRecovery?.copy() ?: return
    WhiteNoiseButton(
        onClick = { decide(ChatRepairDecision(offer, confirm = true)) },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().testTag("chat_info.confirm_offer"),
    ) {
        Text(stringResource(R.string.chat_repair_confirm_offer))
    }
    WhiteNoiseOutlinedButton(
        onClick = { decide(ChatRepairDecision(offer, confirm = false)) },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().testTag("chat_info.cancel_offer"),
    ) {
        Text(stringResource(R.string.cancel))
    }
}
