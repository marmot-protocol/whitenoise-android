@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Box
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
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatRepairNotice
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isActive
import dev.ipf.whitenoise.android.state.linkedDeviceRoster
import dev.ipf.whitenoise.android.state.offersChatRepair
import dev.ipf.whitenoise.android.state.pendingSiblingRepairOffer
import dev.ipf.whitenoise.android.state.recheckChatRepair
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.conversation.GroupRejoinInvitations
import dev.ipf.whitenoise.android.ui.conversation.SiblingRepairOfferMenu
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
        onCheckAgain = { appState.launchMutation { recovery.recheckChatRepair() } },
        onAnswerOffer = { offer, confirm ->
            appState.launchMutation { recovery.answerChatRepairOffer(offer, confirm) }
        },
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
    onCheckAgain: () -> Unit,
    inviterName: (String) -> String,
    inviterIdentity: (String) -> String,
    onConfirmRejoin: (GroupRejoinInvitationFfi) -> Unit,
    onDeclineRejoin: (GroupRejoinInvitationFfi) -> Unit,
    onAnswerOffer: (SiblingChatRecoveryStatusFfi, Boolean) -> Unit = { _, _ -> },
) {
    val inProgress = notice?.inProgress == true
    val needsCheck = notice?.needsCheck == true
    val active = inProgress || needsCheck || status?.siblingRecovery?.isActive == true
    val offer = status.pendingSiblingRepairOffer?.takeUnless { needsCheck }
    var reviewing by remember(ownerKey, offer, offer != null && busy) { mutableStateOf(false) }
    val actionEnabled = !busy && (offer != null || !active)
    val actionTitle = if (offer == null) R.string.chat_repair_action else R.string.chat_repair_review
    val showProgress = busy || (inProgress && !needsCheck)
    SettingsGroup(modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField)) {
        row("repair") { rowContext ->
            Box {
                SettingsAction(
                    context = rowContext,
                    title = stringResource(actionTitle),
                    onClick = { reviewing = true },
                    modifier = Modifier.testTag(CHAT_REPAIR_ACTION_TAG),
                    enabled = actionEnabled,
                    leading = { DangerLeading(R.drawable.ic_devices, inProgress = showProgress) },
                )
                if (offer != null) {
                    SiblingRepairOfferMenu(
                        offer = offer,
                        expanded = reviewing && !busy,
                        onDismiss = { reviewing = false },
                        onAnswer = onAnswerOffer,
                    )
                }
            }
        }
    }
    ChatRepairProgress(
        notice,
        status,
        busy,
        onCheckAgain,
        inviterName,
        inviterIdentity,
        onConfirmRejoin,
        onDeclineRejoin,
    )
    if (reviewing && offer == null) {
        ConfirmDialog(
            ownerKey = ownerKey,
            title = stringResource(R.string.chat_repair_confirm_title),
            message = stringResource(R.string.chat_repair_confirm_message),
            confirmLabel = stringResource(R.string.chat_repair_confirm),
            onConfirm = {
                reviewing = false
                onRepair()
            },
            onDismiss = { reviewing = false },
            confirmEnabled = actionEnabled,
        )
    }
}

/** Shows the last repair result and any retry or separate restore decision it needs. */
@Composable
@Suppress("LongParameterList")
private fun ChatRepairProgress(
    notice: ChatRepairNotice?,
    status: GroupRecoveryStatusFfi?,
    busy: Boolean,
    onCheckAgain: () -> Unit,
    inviterName: (String) -> String,
    inviterIdentity: (String) -> String,
    onConfirmRejoin: (GroupRejoinInvitationFfi) -> Unit,
    onDeclineRejoin: (GroupRejoinInvitationFfi) -> Unit,
) {
    if (notice == null) return
    ChatRepairResult(notice, ownDeliveryAtRisk = !notice.needsCheck && status.ownDeliveryAtRisk) {
        if (notice.needsCheck) ChatRepairCheckButton(checking = notice.inProgress, busy, onCheckAgain)
        if (notice.needsConfirmation) {
            GroupRejoinInvitations(status, busy, inviterName, inviterIdentity, onConfirmRejoin, onDeclineRejoin)
        }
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
