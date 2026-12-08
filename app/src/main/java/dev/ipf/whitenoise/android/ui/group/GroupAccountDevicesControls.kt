@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.AccountDevicesBlockFfi
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.accountDevicesActivationReason
import dev.ipf.whitenoise.android.state.accountDevicesRevision
import dev.ipf.whitenoise.android.state.ownsAccountDevicesRead
import dev.ipf.whitenoise.android.state.readAccountDevicesReadiness
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsValue

internal const val GROUP_ACCOUNT_DEVICES_ENABLE_TAG = "group.account_devices.enable"
internal const val GROUP_ACCOUNT_DEVICES_STATUS_TAG = "group.account_devices.status"

/** Retires an open confirmation when its account, runtime, or admin role changes. */
@Composable
internal fun rememberGroupAccountDevicesConfirmation(controller: ConversationController): MutableState<Boolean> {
    val appState = controller.appState
    val owner = appState.activeAccountRef to appState.runtimeGeneration
    return remember(controller, owner, controller.isSelfAdmin) { mutableStateOf(false) }
}

/** Refreshes Group Info readiness after a group or role change and invalidates an obsolete confirmation. */
@Composable
internal fun observeGroupAccountDevicesReadiness(
    controller: ConversationController,
    onEligibilityLost: () -> Unit,
): AccountDevicesReadinessFfi? {
    val canRead = linkedDevicesAvailable() && controller.isSelfMember && controller.ownsAccountDevicesRead()
    val revision = controller.accountDevicesRevision() to controller.isSelfAdmin
    val readiness =
        rememberAccountDevicesRead(
            owner = controller,
            enabled = canRead,
            revision = revision,
            read = controller::readAccountDevicesReadiness,
        )
    val activation = readiness?.activation
    val eligibilityLost = activation != null && activation != AccountDevicesActivationFfi.ELIGIBLE
    LaunchedEffect(eligibilityLost, controller.isSelfMember, controller.isSelfAdmin) {
        if (eligibilityLost || !controller.isSelfMember || !controller.isSelfAdmin) onEligibilityLost()
    }
    return readiness
}

/**
 * MDK's answer to whether this group can take linked devices, read when the details open and again whenever
 * [revision] changes, which the caller advances after any group change or refusal. Null until read, and null when
 * linked devices are not part of this build.
 */
@Composable
internal fun <T> rememberAccountDevicesRead(
    owner: Any,
    enabled: Boolean,
    revision: Any,
    read: suspend () -> T?,
): T? {
    var readiness by remember(owner, enabled, revision) { mutableStateOf<T?>(null) }
    LaunchedEffect(owner, enabled, revision) {
        readiness = if (enabled) read() else null
    }
    return readiness
}

/**
 * The linked-devices row of a group's details. An eligible group offers the action behind
 * [onEnableRequested]'s confirmation. A group that already has it, or cannot take it, says so on a row with no
 * action, and an admin given [waitingNames] also sees whom it waits on. The waiting-for-admin answer needs no action
 * row. The own-account reason is visible to any member.
 */
internal fun SettingsGroupScope.groupAccountDevicesRows(
    readiness: AccountDevicesReadinessFfi?,
    waitingNames: AccountDevicesWaitingNames? = null,
    enabled: Boolean,
    onEnableRequested: () -> Unit,
) {
    when (val activation = readiness?.activation) {
        null, AccountDevicesActivationFfi.NOT_ADMIN -> Unit
        AccountDevicesActivationFfi.ELIGIBLE ->
            row("enable_account_devices") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.group_account_devices_enable),
                    explanation = stringResource(R.string.group_account_devices_enable_detail),
                    onClick = onEnableRequested,
                    enabled = enabled,
                    modifier = Modifier.testTag(GROUP_ACCOUNT_DEVICES_ENABLE_TAG),
                    leading = { SettingsLeadingIcon(R.drawable.ic_device) },
                )
            }
        else ->
            row("account_devices_status") { context ->
                val reason = accountDevicesActivationReason(activation)
                val status = stringResource(reason ?: R.string.group_account_devices_enabled)
                val waiting = readiness?.let { read -> waitingNames?.let { accountDevicesWaitingSentence(read, it) } }
                SettingsValue(
                    context = context,
                    title = stringResource(R.string.group_account_devices_title),
                    value = listOfNotNull(status, waiting).joinToString(" "),
                    modifier = Modifier.testTag(GROUP_ACCOUNT_DEVICES_STATUS_TAG),
                    explanation = stringResource(R.string.group_account_devices_enable_detail),
                    leading = { SettingsLeadingIcon(R.drawable.ic_device) },
                )
            }
    }
    readiness?.ownAccount?.let { ownBlock ->
        row("own_account_devices_blocker") { context ->
            SettingsValue(
                context = context,
                title = stringResource(R.string.group_linked_devices_own_blocker),
                value = stringResource(accountDevicesBlockReason(ownBlock)),
                leading = { SettingsLeadingIcon(R.drawable.ic_device) },
            )
        }
    }
}

/** Keeps the blocker index stable across unrelated Group Info recompositions. */
@Composable
internal fun rememberGroupAccountDeviceBlockers(
    readiness: AccountDevicesReadinessFfi?,
    isAdmin: Boolean,
): Map<String, AccountDevicesBlockFfi> =
    remember(readiness, isAdmin) {
        groupAccountDeviceBlockers(readiness, isAdmin)
    }

/**
 * Indexes the blockers MDK disclosed to this admin. The blocker account ID and the roster's
 * `memberIdHex` come from the same credential identity in MDK.
 */
internal fun groupAccountDeviceBlockers(
    readiness: AccountDevicesReadinessFfi?,
    isAdmin: Boolean,
): Map<String, AccountDevicesBlockFfi> =
    if (isAdmin) {
        readiness?.blockingAccounts.orEmpty().associate { it.accountIdHex.lowercase() to it.block }
    } else {
        emptyMap()
    }

/** Renders the reason on the affected member's existing row. */
@Composable
internal fun AccountDeviceBlockerLine(block: AccountDevicesBlockFfi) {
    Text(
        text = stringResource(accountDevicesBlockReason(block)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The explanation for a single account's readiness blocker. */
@StringRes
private fun accountDevicesBlockReason(block: AccountDevicesBlockFfi): Int =
    when (block) {
        AccountDevicesBlockFfi.NEEDS_UPDATE -> R.string.group_linked_devices_block_update
        AccountDevicesBlockFfi.NEEDS_REPLACEMENT -> R.string.group_linked_devices_block_rejoin
        AccountDevicesBlockFfi.DEVICE_LIMIT_EXCEEDED -> R.string.group_linked_devices_block_limit
    }

/** Says that the change cannot be undone by anyone before the admin commits to it. */
@Composable
internal fun GroupAccountDevicesConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    identity: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
) {
    ConfirmDialog(
        title = stringResource(R.string.group_account_devices_confirm_title),
        message = stringResource(R.string.group_account_devices_confirm_message),
        confirmLabel = stringResource(R.string.group_account_devices_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        identity = identity,
        confirmEnabled = enabled,
    )
}
