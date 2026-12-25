@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

// An unfinished link becomes eligible for MDK cleanup one hour after it starts.
private const val LINK_CLEANUP_ELIGIBILITY_SECONDS = 3_600L

/** Resolve guidance using the roster and its linked-at timestamp as observed when removal was refused. */
internal fun pendingDeviceRemovalAdvice(
    roster: LinkedDeviceRoster?,
    slotIdHex: String?,
    nowSeconds: Long,
): List<AppText> {
    val device = slotIdHex?.let { roster?.device(it) }
    val approver = device?.linkedBySlotIdHex?.let { roster?.device(it) }
    if (device == null || approver == null || approver.removalPending) {
        return listOf(AppText.Resource(R.string.device_link_pending_approver_unknown))
    }
    val approvalAdvice =
        if (approver.isThisDevice) {
            AppText.Resource(R.string.device_link_pending_approver_here)
        } else {
            val name =
                approver.label.takeIf(String::isNotBlank)?.let(AppText::Plain)
                    ?: AppText.Resource(R.string.linked_devices_unnamed)
            AppText.Resource(R.string.device_link_pending_approver_named, listOf(name))
        }
    val linkStartedRecently =
        device.linkedAtSeconds in 1..nowSeconds &&
            nowSeconds - device.linkedAtSeconds < LINK_CLEANUP_ELIGIBILITY_SECONDS
    return buildList {
        add(approvalAdvice)
        if (linkStartedRecently) add(AppText.Resource(R.string.device_link_pending_cleanup_window))
        add(AppText.Resource(R.string.device_link_pending_next_step))
    }
}

/** Keep the guidance available while a user reads it or needs to scroll at a larger font size. */
@Composable
internal fun PendingDeviceRemovalDialog(
    advice: List<AppText>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.device_action_link_pending)) },
        text = {
            Text(
                text = advice.joinToString("\n\n") { it.resolve(context) },
                modifier =
                    Modifier
                        .fadingVerticalScroll()
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
        },
        confirmButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.ok)) }
        },
    )
}
