package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.StringRes
import dev.ipf.marmotkit.AccountDevicesActivationFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesFfi
import dev.ipf.marmotkit.ChatClosedToLinkedDevicesReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.accountDevicesActivationReason

/** Uses the activation detail only when chat support is off. Relay and slot issues have their own copy. */
@StringRes
internal fun ChatClosedToLinkedDevicesFfi.reasonText(): Int =
    when (reason) {
        ChatClosedToLinkedDevicesReasonFfi.CHAT_RELAYS -> R.string.group_relays_empty
        ChatClosedToLinkedDevicesReasonFfi.DEVICE_LIMIT_REACHED -> R.string.group_account_devices_limit
        ChatClosedToLinkedDevicesReasonFfi.ACCOUNT_DEVICES_OFF ->
            when (activation) {
                AccountDevicesActivationFfi.ELIGIBLE,
                AccountDevicesActivationFfi.NOT_ADMIN,
                -> R.string.linked_chat_sync_automatic_detail
                else -> accountDevicesActivationReason(activation) ?: R.string.linked_chat_sync_admin_needed
            }
    }
