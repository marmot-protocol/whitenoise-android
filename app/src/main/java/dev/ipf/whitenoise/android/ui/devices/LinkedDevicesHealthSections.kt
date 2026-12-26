@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import dev.ipf.whitenoise.android.ui.theme.statusColors

internal const val LINKED_DEVICES_STALLED_TAG = "linked_devices.stalled"
internal const val LINKED_DEVICES_REPAIR_TAG = "linked_devices.repair"
internal const val LINKED_DEVICES_REPAIR_CONFIRM_TAG = "linked_devices.repair.confirm"
internal const val LINKED_DEVICES_OVERDUE_TAG = "linked_devices.key_refresh_overdue"
internal const val LINKED_DEVICES_CLOSED_CHATS_TAG = "linked_devices.closed_chats"
internal const val LINKED_DEVICES_LEFTOVER_CHATS_TAG = "linked_devices.leftover_chats"

private val AlertStripIconSize = 20.dp
private const val NON_AMOLED_BORDER_ALPHA = 0.45f

/**
 * Compact top-of-hub alert strips for urgent security and sync issues:
 * compromise warning (red), stalled sync / repair confirmation (red), removed device still in chats (amber),
 * and overdue KeyPackage refresh (amber, informational).
 */
internal fun LazyListScope.linkedDevicesAlertStrips(
    health: LinkedDevicesHealth,
    onOpenCompromise: () -> Unit,
    onRepair: () -> Unit,
    onOpenLeftoverChats: () -> Unit,
) {
    if (health.review.warning.isNotEmpty()) {
        item(key = "alert.compromise") {
            LinkedDevicesAlertStrip(
                icon = R.drawable.ic_warning,
                message = stringResource(R.string.compromise_strip_title),
                actionLabel = stringResource(R.string.compromise_strip_action),
                isError = true,
                modifier = Modifier.testTag(COMPROMISE_WARNING_TAG).semantics { liveRegion = LiveRegionMode.Polite },
                onClick = onOpenCompromise,
            )
        }
    }
    if (health.needsRepairNotice) {
        val messageRes = repairStripMessage(health.repairNeedsConfirmation)
        item(key = "alert.stalled") {
            LinkedDevicesAlertStrip(
                icon = R.drawable.ic_warning,
                message = stringResource(messageRes),
                actionLabel = stringResource(R.string.devices_stalled_action),
                isError = true,
                enabled = !health.busy,
                modifier = Modifier.testTag(LINKED_DEVICES_STALLED_TAG),
                onClick = onRepair,
            )
        }
    }
    health.counts.holdingRemovedDevice?.takeIf { it > 0 }?.let { leftover ->
        item(key = "alert.leftover") {
            LinkedDevicesAlertStrip(
                icon = R.drawable.ic_person_remove,
                message = pluralStringResource(R.plurals.devices_leftover_chats_strip, leftover, leftover),
                actionLabel = stringResource(R.string.linked_chats_why),
                isError = false,
                modifier = Modifier.testTag(LINKED_DEVICES_LEFTOVER_CHATS_TAG),
                onClick = onOpenLeftoverChats,
            )
        }
    }
    if (health.keyPackageRefreshOverdue) {
        item(key = "alert.overdue") {
            LinkedDevicesAlertStrip(
                icon = R.drawable.ic_warning,
                message = stringResource(R.string.devices_key_refresh_overdue),
                actionLabel = null,
                isError = false,
                modifier = Modifier.testTag(LINKED_DEVICES_OVERDUE_TAG),
            )
        }
    }
    linkedDevicesMissedLinks(health)
}

private fun LazyListScope.linkedDevicesMissedLinks(health: LinkedDevicesHealth) {
    health.missedLinks.forEach { attempt ->
        item(key = "missed-link:${attempt.id}") {
            val time = deviceDate(attempt.requestedAtSeconds, withTime = true)
            if (time != null) {
                LinkedDevicesAlertStrip(
                    icon = R.drawable.ic_info,
                    message = stringResource(R.string.link_request_expired_attempt, time),
                    actionLabel = null,
                    isError = false,
                )
            }
        }
    }
}

/**
 * A compact alert strip for the Linked Devices hub. On AMOLED it sits on pure black with a crisp red or amber
 * hairline border; in light and dark themes it uses the tonal container with a matching hairline border.
 */
@Composable
internal fun LinkedDevicesAlertStrip(
    @DrawableRes icon: Int,
    message: String,
    actionLabel: String?,
    isError: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val amoled = isAmoledSurfaceTheme()
    val accent = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.statusColors.warning
    val containerColor =
        when {
            amoled -> MaterialTheme.colorScheme.surface
            isError -> MaterialTheme.colorScheme.errorContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
    val contentColor =
        when {
            amoled -> MaterialTheme.colorScheme.onSurface
            isError -> MaterialTheme.colorScheme.onErrorContainer
            else -> MaterialTheme.colorScheme.onSurface
        }
    val border = BorderStroke(1.dp, if (amoled) accent else accent.copy(alpha = NON_AMOLED_BORDER_ALPHA))
    val outerModifier = modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
    val body: @Composable () -> Unit = {
        LinkedDevicesAlertStripBody(icon, message, actionLabel, accent, contentColor)
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            enabled = enabled,
            modifier = outerModifier,
            color = containerColor,
            contentColor = contentColor,
            shape = MaterialTheme.shapes.large,
            border = border,
            content = body,
        )
    } else {
        Surface(
            modifier = outerModifier,
            color = containerColor,
            contentColor = contentColor,
            shape = MaterialTheme.shapes.large,
            border = border,
            content = body,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinkedDevicesAlertStripBody(
    @DrawableRes icon: Int,
    message: String,
    actionLabel: String?,
    accent: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = Dimens.spaceMd),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(AlertStripIconSize),
        )
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.titleSmall,
                color = contentColor,
                modifier = Modifier.padding(end = if (actionLabel != null) Dimens.spaceSm else 0.dp),
            )
            if (actionLabel != null) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = accent,
                )
            }
        }
    }
}

/** A stalled or uncertain link needs the repair action in the top strip, never a duplicate in Advanced. */
internal val LinkedDevicesHealth.needsRepairNotice: Boolean
    get() = stalled || repairNeedsConfirmation

private fun repairStripMessage(needsConfirmation: Boolean): Int =
    if (needsConfirmation) R.string.device_repair_confirm_in_screen else R.string.devices_stalled_strip

/**
 * Full compromise recovery guidance opened from the compact top strip. States the reasons, the three recovery steps,
 * and the explicit disclaimer that hiding the warning does not secure the key.
 */
@Composable
internal fun ProtectYourAccountDialog(
    warning: List<CompromiseWarningItemFfi>,
    busy: Boolean,
    onHideWarning: () -> Unit,
    onDismiss: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.compromise_dialog_title)) },
        text = {
            Column(
                modifier = Modifier.fadingVerticalScroll(),
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            ) {
                Text(compromiseWarningReasons(warning), style = MaterialTheme.typography.bodyMedium)
                Text(compromiseWarningSteps(), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.compromise_dialog_hide_disclaimer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { closeNow(onHideWarning) },
                enabled = !busy && acceptsInput,
                modifier = Modifier.testTag(COMPROMISE_WARNING_DISMISS_TAG),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.compromise_dialog_hide)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = acceptsInput) {
                Text(stringResource(R.string.compromise_dialog_keep))
            }
        },
    )
}

/** Explains how chats still holding a removed device are cleaned up by a chat admin. */
@Composable
internal fun RemovedDeviceChatsDialog(
    count: Int,
    onDismiss: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.devices_leftover_chats_strip, count, count)) },
        text = { Text(stringResource(R.string.devices_leftover_chats_detail)) },
        confirmButton = {
            TextButton(onClick = dismiss, enabled = acceptsInput) {
                Text(stringResource(R.string.ok))
            }
        },
    )
}

/**
 * Explains the repair before it happens: ordinary data stays, the old link is given up for good, and cancelling
 * the new link afterwards does not bring it back.
 */
@Composable
internal fun RepairDeviceLinkDialog(
    onRepair: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        destructive = true,
        title = stringResource(R.string.devices_repair),
        message = stringResource(R.string.devices_repair_confirm),
        confirmLabel = stringResource(R.string.devices_repair),
        onConfirm = onRepair,
        onDismiss = onDismiss,
        confirmTag = LINKED_DEVICES_REPAIR_CONFIRM_TAG,
        protectInput = true,
    )
}
